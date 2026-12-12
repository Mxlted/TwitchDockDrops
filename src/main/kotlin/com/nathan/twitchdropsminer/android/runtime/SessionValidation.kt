package com.nathan.twitchdropsminer.android.runtime

import com.nathan.twitchdropsminer.android.data.model.BrowserSessionContext
import com.nathan.twitchdropsminer.android.data.model.StoredTwitchSession
import com.nathan.twitchdropsminer.android.data.model.capabilities
import com.nathan.twitchdropsminer.android.data.twitch.TwitchApi
import com.nathan.twitchdropsminer.android.data.twitch.TwitchApiErrorType
import com.nathan.twitchdropsminer.android.data.twitch.TwitchApiException
import com.nathan.twitchdropsminer.android.data.twitch.ValidatedToken
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

// Two bounded attempts (15 + 180 + 180 s), a retry, local save and hard freshness margin.
// For short-lived proofs leave at least a quarter of the lifetime between successful issues.
internal fun BrowserSessionContext.renewAt(): Instant {
    val lifetime = Duration.between(capturedAt, usableUntil).seconds.coerceAtLeast(0)
    return usableUntil.minusSeconds(minOf(810, lifetime * 3 / 4))
}

/** Re-read wall time after sleep or clock correction, without suspending indefinitely on rollback. */
internal suspend fun waitUntil(deadline: Instant, clock: () -> Instant, wake: Channel<Unit>? = null) {
    while (true) {
        val remaining = Duration.between(clock(), deadline)
        if (remaining.isNegative || remaining.isZero) return
        val millis = minOf(remaining, Duration.ofSeconds(15)).toMillis().coerceAtLeast(1)
        if (wake == null) delay(millis)
        else if (withTimeoutOrNull(millis) { wake.receive() } != null) return
    }
}

/** One owner per accepted session. Startup, watch admission, rejection and browser preflight share the lock. */
internal class SessionValidation(
    val session: StoredTwitchSession,
    private val api: TwitchApi,
    private val clock: () -> Instant,
    verified: Boolean,
    private val report: (ValidatedToken?, Instant, Instant) -> Unit,
    private val invalid: suspend () -> Unit,
    private val ownershipChanged: suspend (Boolean) -> Unit = {},
    verifiedAt: Instant = clock(),
) {
    private val mutex = Mutex()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    @Volatile private var identity = if (verified) ValidatedToken(session.userId, session.capabilities.oauthClientId,
        session.username, session.tokenExpiresAt) else null
    private var lastAttempt = if (verified) verifiedAt else Instant.MIN
    @Volatile private var next = if (verified) due(lastAttempt, session.tokenExpiresAt) else Instant.MIN
    val nextDeadline: Instant get() = next
    private var failures = 0
    private var rejectionAt = Instant.MIN
    @Volatile private var rejected = false
    @Volatile var mismatched = false
        private set
    val blocked: Boolean get() = rejected || mismatched
    val usable: Boolean get() = !blocked && identity != null
    private var lastManual = Instant.MIN

    private fun mismatch(retry: Long? = null) = TwitchApiException(TwitchApiErrorType.UnexpectedResponse,
        "Twitch account or client does not match the saved login. Account work is paused.",
        retryAfterSeconds = retry, identityMismatch = true)

    private fun due(time: Instant, expiry: Instant?): Instant =
        minOf(time.plusSeconds(3600), expiry?.takeIf { it > time }?.coerceAtLeast(time.plusSeconds(30)) ?: Instant.MAX)

    @Synchronized fun request(): Boolean {
        val now = clock()
        if (now >= lastManual && now < lastManual.plusSeconds(60)) return false
        lastManual = now
        return wake.trySend(Unit).isSuccess
    }

    suspend fun rejectOwnership() = mutex.withLock {
        if (mismatched || rejected) return@withLock
        mismatched = true
        identity = null
        lastAttempt = clock()
        next = lastAttempt.plus(RuntimeRetryBackoff.delayFor(++failures))
        report(null, lastAttempt, next)
        ownershipChanged(false)
    }

    /** Wait out initial uncertainty or a mismatch before spending a TV refresh grant.
     * A proven 401 on the old access token is itself a reason to rotate. */
    suspend fun awaitRotationPermission() {
        while (!rejected && !usable) {
            try { check() }
            catch (error: CancellationException) { throw error }
            catch (_: Exception) {
                if (!rejected) waitUntil(next, clock)
            }
        }
    }

    fun retryIfDue() {
        if (clock() >= next) wake.trySend(Unit)
    }

    suspend fun monitor() {
        var manual = false
        while (currentCoroutineContext().isActive) {
            try { check(force = manual) }
            catch (error: CancellationException) { throw error }
            catch (_: Exception) { if (rejected) return }
            val remaining = Duration.between(clock(), next)
            val pause = minOf(remaining, Duration.ofSeconds(15)).toMillis().coerceAtLeast(100)
            manual = withTimeoutOrNull(pause) { wake.receive() } != null
        }
    }

    suspend fun check(force: Boolean = false, rejection: Boolean = false, preflight: Boolean = false): ValidatedToken =
        mutex.withLock {
            val time = clock()
            if (rejected) throw TwitchApiException(TwitchApiErrorType.InvalidToken, "Twitch session expired.")
            if (time >= lastAttempt && time < next) {
                if (mismatched) throw mismatch(Duration.between(time, next).seconds + 1)
                if (failures > 0) throw TwitchApiException(TwitchApiErrorType.Network, "OAuth validation is waiting to retry.",
                    retryAfterSeconds = Duration.between(time, next).seconds + 1)
                val needed = when {
                    rejection -> time >= rejectionAt.plusSeconds(10)
                    force || preflight -> time >= lastAttempt.plusSeconds(60)
                    else -> false
                }
                if (!needed) identity?.let { return@withLock it }
            }
            if (rejection) rejectionAt = time
            try {
                val result = withTimeoutOrNull(15_000) { api.validateSession(session) }
                    ?: throw TwitchApiException(TwitchApiErrorType.Network, "OAuth validation timed out.")
                currentCoroutineContext().ensureActive()
                if (result.userId != session.userId || result.clientId != session.capabilities.oauthClientId) throw mismatch()
                val recovered = failures > 0 && !usable
                identity = result
                mismatched = false
                failures = 0
                lastAttempt = clock()
                next = due(lastAttempt, listOfNotNull(session.tokenExpiresAt?.takeIf { it > lastAttempt }, result.expiresAt).minOrNull())
                report(result, lastAttempt, next)
                if (recovered) ownershipChanged(true)
                result
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                if (error is TwitchApiException && error.type == TwitchApiErrorType.InvalidToken) {
                    rejected = true
                    invalid()
                } else {
                    val lost = !mismatched && (error as? TwitchApiException)?.identityMismatch == true
                    if (lost) {
                        mismatched = true
                        identity = null
                    }
                    lastAttempt = clock()
                    val backoff = RuntimeRetryBackoff.delayFor(++failures)
                    val limit = Duration.ofSeconds((error as? TwitchApiException)?.retryAfterSeconds ?: 0)
                    next = lastAttempt.plus(maxOf(backoff, limit))
                    report(null, lastAttempt, next)
                    if (lost) ownershipChanged(false)
                    if (mismatched) throw mismatch(Duration.between(lastAttempt, next).seconds)
                }
                throw error
            }
        }
}
