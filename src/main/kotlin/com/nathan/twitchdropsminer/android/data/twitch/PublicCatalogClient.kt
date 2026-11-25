package com.nathan.twitchdropsminer.android.data.twitch

import com.nathan.twitchdropsminer.android.data.model.Campaign
import com.nathan.twitchdropsminer.android.data.model.RewardCampaign
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

private const val PublicCatalogOrigin = "https://drops.sunkwi.com/"
private const val AnonymousIntervalSeconds = 300L
private const val MaxCatalogBytes = 8L * 1024 * 1024

/** Both routes are anonymous. Neither accepts a Twitch session or shares its HTTP client. */
class PublicCatalogClient(baseUrl: String = PublicCatalogOrigin, now: () -> Instant = Instant::now) {
    private val origin = baseUrl.toHttpUrl().also {
        require(it.toString() == PublicCatalogOrigin || (it.scheme == "http" && it.host in setOf("localhost", "127.0.0.1", "::1")))
        require(it.encodedPath == "/" && it.username.isEmpty() && it.password.isEmpty() && it.query == null && it.fragment == null)
    }
    private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS).callTimeout(30, TimeUnit.SECONDS)
        .addNetworkInterceptor { chain ->
            val response = chain.proceed(chain.request())
            // OkHttp can immediately repeat a 503 with Retry-After: 0 even with connection retries off.
            if (response.code == 503) response.newBuilder().header("Retry-After", response.catalogCooldown().toString()).build()
            else response
        }.build()
    private val timed = CatalogFeed(client, origin.resolve("/api/twitch/drops")!!, now, ::parsePublicCatalog,
        Campaign::id, Campaign::endsAt, 2000)
    private val rewards = CatalogFeed(client, origin.resolve("/api/twitch/rewards")!!, now, ::parsePublicRewards,
        RewardCampaign::id, RewardCampaign::endsAt, 500)

    internal suspend fun fetch() = timed.fetch()
    internal suspend fun fetchRewards() = rewards.fetch()
}

private data class CatalogRead<T>(val result: PublicFeedResult<T>, val etag: String?, val cooldown: Long)

/** The provider gives each route its own anonymous allowance and representation tag. */
private class CatalogFeed<T>(
    private val client: OkHttpClient,
    private val url: HttpUrl,
    private val now: () -> Instant,
    private val parse: (String, Instant) -> PublicFeedResult<T>,
    private val id: (T) -> String,
    private val endsAt: (T) -> Instant?,
    private val limit: Int,
) {
    private val mutex = Mutex()
    private var cached = PublicFeedResult<T>(problem = "Public catalog has not been checked.")
    private var etag: String? = null
    private var nextAttempt = Instant.MIN

    suspend fun fetch(): PublicFeedResult<T> = mutex.withLock {
        val time = now()
        val prior = cached.copy(campaigns = cached.campaigns.filter { endsAt(it)?.isAfter(time) == true })
        if (time < nextAttempt) {
            return@withLock if (prior.problem == null && !freshCatalogScan(prior.updatedAt, time))
                prior.copy(problem = "Public catalog scan is out of date.") else prior
        }
        // A 304 identifies unchanged content. Only a new body can establish a newer Twitch scan time.
        val tag = etag?.takeIf { prior.problem == null && freshCatalogScan(prior.updatedAt, time) }
        val request = Request.Builder().url(url).header("Accept", "application/json").apply {
            if (tag != null) header("If-None-Match", tag)
        }.build()
        nextAttempt = time.plusSeconds(AnonymousIntervalSeconds)
        val read = try {
            client.newCall(request).readCancellable { response ->
                val receivedAt = now()
                val result = when {
                    response.code == 304 && tag != null && freshCatalogScan(prior.updatedAt, receivedAt) -> prior
                    response.code == 429 -> PublicFeedResult(problem = "Public catalog rate limit reached. The server will retry after the cooldown.")
                    response.code != 200 -> PublicFeedResult(problem = "Public catalog unavailable (HTTP ${response.code}).")
                    else -> try {
                        val body = requireNotNull(response.body)
                        require(body.contentLength() <= MaxCatalogBytes)
                        val source = body.source()
                        require(!source.request(MaxCatalogBytes + 1))
                        parse(source.readUtf8(), receivedAt)
                    } catch (_: Exception) {
                        PublicFeedResult(problem = "Public catalog response is incomplete or malformed.")
                    }
                }
                val nextTag = if (response.code == 304) tag else response.header("ETag")?.takeIf {
                    it.length <= 256 && EntityTag.matches(it)
                }
                CatalogRead(result, nextTag.takeIf { result.problem == null }, response.catalogCooldown())
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: java.io.IOException) {
            CatalogRead(PublicFeedResult(problem = "Public catalog is unreachable."), null, AnonymousIntervalSeconds)
        }
        val finished = now()
        nextAttempt = finished.plusSeconds(read.cooldown)
        etag = read.etag
        val received = read.result
        cached = received.copy(
            campaigns = if (received.problem == null) received.campaigns else
                (received.campaigns + prior.campaigns).distinctBy(id).filter { endsAt(it)?.isAfter(finished) == true }.take(limit),
            updatedAt = received.updatedAt ?: prior.updatedAt,
        )
        cached
    }
}

private val EntityTag = Regex("(?:W/)?\"[!#-~]*\"")

private fun Response.catalogCooldown(): Long =
    listOfNotNull(header("RateLimit-Reset")?.toLongOrNull(), retryAfterSeconds())
        .fold(AnonymousIntervalSeconds, ::maxOf).coerceAtMost(7 * 24 * 3600L)
