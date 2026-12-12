package com.nathan.twitchdropsminer.android.runtime

import com.nathan.twitchdropsminer.android.data.model.Campaign
import com.nathan.twitchdropsminer.android.data.model.CampaignDrop
import com.nathan.twitchdropsminer.android.data.model.StoredTwitchSession
import com.nathan.twitchdropsminer.android.data.model.capabilities
import com.nathan.twitchdropsminer.android.data.twitch.DropClaimOutcome
import com.nathan.twitchdropsminer.android.data.twitch.DropClaimResult
import com.nathan.twitchdropsminer.android.data.twitch.TwitchApi
import com.nathan.twitchdropsminer.android.data.twitch.TwitchApiErrorType
import com.nathan.twitchdropsminer.android.data.twitch.TwitchApiException
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.CancellationException

internal val DefaultClaimFailureCooldown: Duration = Duration.ofMinutes(5)

internal data class ResolvedDropClaim(
    val campaignId: String,
    val dropId: String,
    val claimId: String,
    val generatedClaimId: Boolean,
) {
    val attemptKey: String
        get() = claimId
}

internal sealed class DropClaimPreparation {
    data class Ready(val resolved: ResolvedDropClaim) : DropClaimPreparation()
    data class NotClaimable(val reason: String) : DropClaimPreparation()
    data class MissingIdentifier(val reason: String) : DropClaimPreparation()
}

internal object DropClaimResolver {
    fun prepare(
        session: StoredTwitchSession,
        campaign: Campaign,
        drop: CampaignDrop,
    ): DropClaimPreparation {
        if (campaign.stale || drop.stale || !campaign.accountStateUsable ||
            !drop.eligibleByFilter || !campaign.isDropUnlocked(drop)) {
            return DropClaimPreparation.NotClaimable("Waiting for fresh inventory and prerequisite claims.")
        }
        if (drop.isClaimed) {
            return DropClaimPreparation.NotClaimable("Drop is already claimed.")
        }
        if (campaign.awaitsAccountLink(drop)) {
            return DropClaimPreparation.NotClaimable("Waiting for Twitch to confirm the game account link.")
        }
        if (session.capabilities.requiresClaimEvidence &&
            (!drop.claimEvidenceKnown || drop.claimId.isNullOrBlank())) {
            return DropClaimPreparation.NotClaimable("Awaiting Twitch inventory claim eligibility and identifier.")
        }
        if (!drop.hasCompletedProgress && !drop.canClaim) {
            return DropClaimPreparation.NotClaimable("Drop progress is not complete.")
        }
        val existingClaimId = drop.claimId?.trim().orEmpty()
        if (existingClaimId.isNotBlank()) {
            return DropClaimPreparation.Ready(
                ResolvedDropClaim(
                    campaignId = campaign.id,
                    dropId = drop.id,
                    claimId = existingClaimId,
                    generatedClaimId = false,
                ),
            )
        }
        val userId = session.userId.trim()
        val campaignId = campaign.id.trim()
        val dropId = drop.id.trim()
        val missing = listOf(
            "user ID".takeIf { userId.isBlank() },
            "campaign ID".takeIf { campaignId.isBlank() },
            "drop ID".takeIf { dropId.isBlank() },
        ).filterNotNull()
        if (missing.isNotEmpty()) {
            return DropClaimPreparation.MissingIdentifier(
                "Cannot generate drop instance ID; missing ${missing.joinToString()}.",
            )
        }
        return DropClaimPreparation.Ready(
            ResolvedDropClaim(
                campaignId = campaignId,
                dropId = dropId,
                claimId = "$userId#$campaignId#$dropId",
                generatedClaimId = true,
            ),
        )
    }
}

internal data class ClaimAttemptSuppression(
    val message: String,
    val retryAt: Instant?,
)

internal class ClaimAttemptTracker(
    private val failureCooldown: Duration = DefaultClaimFailureCooldown,
    private val now: () -> Instant = Instant::now,
) {
    private val attempts = object : LinkedHashMap<String, ClaimAttemptRecord>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ClaimAttemptRecord>?) = size > 4000
    }

    @Synchronized fun suppressionFor(attemptKey: String): ClaimAttemptSuppression? {
        val record = attempts[attemptKey] ?: return null
        if (record.terminal) {
            return ClaimAttemptSuppression(
                message = record.message ?: "Drop claim already reached a terminal result this run.",
                retryAt = null,
            )
        }
        val retryAt = record.retryAt ?: return null
        return if (now().isBefore(retryAt)) {
            ClaimAttemptSuppression(
                message = "Drop claim recently failed; retry after $retryAt.",
                retryAt = retryAt,
            )
        } else {
            null
        }
    }

    @Synchronized fun recordTerminal(attemptKey: String, message: String? = null) {
        attempts[attemptKey] = ClaimAttemptRecord(
            terminal = true,
            retryAt = null,
            message = message,
        )
    }

    @Synchronized fun recordFailure(attemptKey: String): Instant {
        val retryAt = now().plus(failureCooldown)
        attempts[attemptKey] = ClaimAttemptRecord(terminal = false, retryAt = retryAt)
        return retryAt
    }

    @Synchronized fun nextRetryAt(): Instant? {
        val current = now()
        return attempts.values
            .asSequence()
            .filterNot(ClaimAttemptRecord::terminal)
            .mapNotNull(ClaimAttemptRecord::retryAt)
            .filter { retryAt -> current.isBefore(retryAt) }
            .minOrNull()
    }

    @Synchronized fun clear() {
        attempts.clear()
    }

    private data class ClaimAttemptRecord(
        val terminal: Boolean,
        val retryAt: Instant?,
        val message: String? = null,
    )
}

internal enum class RuntimeClaimOutcome {
    Claimed,
    AlreadyClaimed,
    Failed,
    Suppressed,
    MissingIdentifier,
    NotClaimable,
    InvalidToken,
    NetworkFailure,
    UnexpectedResponse,
    TerminalRejection,
    WaitingForLink,
}

internal data class RuntimeClaimResult(
    val outcome: RuntimeClaimOutcome,
    val campaign: Campaign,
    val drop: CampaignDrop,
    val resolved: ResolvedDropClaim? = null,
    val twitchStatus: String? = null,
    val message: String? = null,
    val retryAt: Instant? = null,
) {
    val shouldCountAsNewClaim: Boolean
        get() = outcome == RuntimeClaimOutcome.Claimed

    val isTerminalSuccess: Boolean
        get() = outcome == RuntimeClaimOutcome.Claimed ||
            outcome == RuntimeClaimOutcome.AlreadyClaimed
}

internal class DropClaimHandler(
    private val twitchApi: TwitchApi,
    private val attemptTracker: ClaimAttemptTracker = ClaimAttemptTracker(),
    private val history: com.nathan.twitchdropsminer.android.data.local.ClaimHistoryStore? = null,
) {
    private val waiting = java.util.Collections.synchronizedSet(linkedSetOf<Pair<String, String>>())
    @Volatile var paused = false
        private set

    fun reconcile(session: StoredTwitchSession, campaigns: List<Campaign>) {
        try {
            history?.reconcile(session.userId, campaigns)
            paused = false
        } catch (_: Exception) { paused = true }
        if (waiting.isEmpty()) return
        for (campaign in campaigns) {
            if (campaign.stale || !campaign.accountStateUsable) continue
            for (drop in campaign.drops) {
                val key = campaign.id to drop.id
                if (drop.stale || key !in waiting) continue
                if (drop.isClaimed || (campaign.linkStatusKnown && campaign.linked &&
                    DropClaimResolver.prepare(session, campaign, drop) is DropClaimPreparation.Ready)) {
                    waiting.remove(key)
                }
            }
        }
    }

    fun suppressionFor(
        session: StoredTwitchSession,
        campaign: Campaign,
        drop: CampaignDrop,
    ): ClaimAttemptSuppression? {
        if (campaign.id to drop.id in waiting) return ClaimAttemptSuppression("Waiting for a confirmed account link.", null)
        if (!paused) try {
            if (history?.suppressed(session.userId, campaign.id, drop.id) == true)
                return ClaimAttemptSuppression("Claim recorded. Awaiting authoritative inventory reconciliation.", null)
        } catch (_: Exception) { paused = true }
        if (paused) return ClaimAttemptSuppression("Claims paused until history is readable.", null)
        val preparation = DropClaimResolver.prepare(session, campaign, drop)
        return when (preparation) {
            is DropClaimPreparation.Ready ->
                attemptTracker.suppressionFor(preparation.resolved.attemptKey)
            is DropClaimPreparation.MissingIdentifier ->
                attemptTracker.suppressionFor(missingIdentifierKey(campaign, drop))
            is DropClaimPreparation.NotClaimable -> null
        }
    }

    suspend fun claim(
        session: StoredTwitchSession,
        campaign: Campaign,
        drop: CampaignDrop,
        ensureCurrent: () -> Unit = {},
    ): RuntimeClaimResult {
        val preparation = DropClaimResolver.prepare(session, campaign, drop)
        if (preparation is DropClaimPreparation.NotClaimable) {
            return RuntimeClaimResult(
                outcome = RuntimeClaimOutcome.NotClaimable,
                campaign = campaign,
                drop = drop,
                message = preparation.reason,
            )
        }
        if (preparation is DropClaimPreparation.MissingIdentifier) {
            ensureCurrent()
            attemptTracker.recordTerminal(
                missingIdentifierKey(campaign, drop),
                preparation.reason,
            )
            return RuntimeClaimResult(
                outcome = RuntimeClaimOutcome.MissingIdentifier,
                campaign = campaign,
                drop = drop,
                message = preparation.reason,
            )
        }

        val resolved = (preparation as DropClaimPreparation.Ready).resolved
        suppressionFor(session, campaign, drop)?.let { suppression ->
            return RuntimeClaimResult(
                outcome = RuntimeClaimOutcome.Suppressed,
                campaign = campaign,
                drop = drop,
                resolved = resolved,
                message = suppression.message,
                retryAt = suppression.retryAt,
            )
        }

        ensureCurrent()
        try { history?.begin(session.userId, campaign, drop) }
        catch (_: Exception) {
            paused = true
            return RuntimeClaimResult(RuntimeClaimOutcome.Suppressed, campaign, drop, message = "Cannot save claim history. Claims paused.")
        }
        return try {
            ensureCurrent()
            val twitchResult = twitchApi.claimDrop(session, resolved.claimId)
            ensureCurrent()
            twitchResult.toRuntimeResult(campaign, drop, resolved).also { result ->
                if (result.outcome == RuntimeClaimOutcome.WaitingForLink) synchronized(waiting) {
                    waiting.add(campaign.id to drop.id)
                    if (waiting.size > 2000) waiting.remove(waiting.first())
                }
                if (result.outcome in setOf(RuntimeClaimOutcome.WaitingForLink, RuntimeClaimOutcome.TerminalRejection, RuntimeClaimOutcome.MissingIdentifier)) {
                    ensureCurrent()
                    try { history?.rejected(session.userId, campaign.id, drop.id) }
                    catch (_: Exception) { paused = true }
                }
                if (result.isTerminalSuccess) {
                    ensureCurrent()
                    try { history?.confirm(session.userId, campaign, drop, newlyClaimed = result.shouldCountAsNewClaim) }
                    catch (_: Exception) { paused = true; throw IllegalStateException("Claim history needs recovery.") }
                }
            }
        } catch (error: TwitchApiException) {
            ensureCurrent()
            val outcome = error.type.toRuntimeOutcome()
            val retryAt = if (outcome == RuntimeClaimOutcome.InvalidToken) {
                null
            } else {
                attemptTracker.recordFailure(resolved.attemptKey)
            }
            RuntimeClaimResult(
                outcome = outcome,
                campaign = campaign,
                drop = drop,
                resolved = resolved,
                message = error.message,
                retryAt = retryAt,
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            ensureCurrent()
            val retryAt = attemptTracker.recordFailure(resolved.attemptKey)
            RuntimeClaimResult(
                outcome = RuntimeClaimOutcome.UnexpectedResponse,
                campaign = campaign,
                drop = drop,
                resolved = resolved,
                message = "Unexpected claim failure. Awaiting inventory confirmation.",
                retryAt = retryAt,
            )
        }
    }

    fun clearAttempts() {
        attemptTracker.clear()
        waiting.clear()
        paused = false
    }

    fun nextRetryAt(): Instant? = attemptTracker.nextRetryAt()

    private fun DropClaimResult.toRuntimeResult(
        campaign: Campaign,
        drop: CampaignDrop,
        resolved: ResolvedDropClaim,
    ): RuntimeClaimResult {
        val outcome = when (this.outcome) {
            DropClaimOutcome.Claimed -> RuntimeClaimOutcome.Claimed
            DropClaimOutcome.AlreadyClaimed -> RuntimeClaimOutcome.AlreadyClaimed
            DropClaimOutcome.WaitingForLink -> RuntimeClaimOutcome.WaitingForLink
            DropClaimOutcome.Ineligible -> RuntimeClaimOutcome.TerminalRejection
            DropClaimOutcome.MissingDropInstanceId -> RuntimeClaimOutcome.MissingIdentifier
            DropClaimOutcome.UnexpectedResponse -> RuntimeClaimOutcome.UnexpectedResponse
            DropClaimOutcome.Failed -> RuntimeClaimOutcome.Failed
        }
        val retryAt = when (outcome) {
            RuntimeClaimOutcome.Claimed,
            RuntimeClaimOutcome.AlreadyClaimed -> {
                attemptTracker.recordTerminal(resolved.attemptKey)
                null
            }

            RuntimeClaimOutcome.MissingIdentifier -> {
                attemptTracker.recordTerminal(resolved.attemptKey, message)
                null
            }

            RuntimeClaimOutcome.TerminalRejection -> {
                attemptTracker.recordTerminal(resolved.attemptKey, message)
                null
            }

            RuntimeClaimOutcome.WaitingForLink -> null
            else -> attemptTracker.recordFailure(resolved.attemptKey)
        }
        return RuntimeClaimResult(
            outcome = outcome,
            campaign = campaign,
            drop = drop,
            resolved = resolved,
            twitchStatus = twitchStatus,
            message = message,
            retryAt = retryAt,
        )
    }

    private fun TwitchApiErrorType.toRuntimeOutcome(): RuntimeClaimOutcome =
        when (this) {
            TwitchApiErrorType.InvalidToken -> RuntimeClaimOutcome.InvalidToken
            TwitchApiErrorType.Network -> RuntimeClaimOutcome.NetworkFailure
            TwitchApiErrorType.Http,
            TwitchApiErrorType.GraphQl -> RuntimeClaimOutcome.Failed
            TwitchApiErrorType.UnexpectedResponse -> RuntimeClaimOutcome.UnexpectedResponse
        }
}

private fun missingIdentifierKey(campaign: Campaign, drop: CampaignDrop): String =
    "missing:${campaign.id.trim()}:${drop.id.trim()}"

internal fun Campaign.claimableDropsFor(session: StoredTwitchSession): List<CampaignDrop> =
    if (upcoming) {
        emptyList()
    } else {
        drops.filter { drop ->
            DropClaimResolver.prepare(session, this, drop) is DropClaimPreparation.Ready
        }
    }
