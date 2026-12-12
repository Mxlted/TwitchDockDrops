package app.twitchdockdrops

import com.nathan.twitchdropsminer.android.data.local.SecureSessionStore
import com.nathan.twitchdropsminer.android.data.model.Campaign
import com.nathan.twitchdropsminer.android.data.model.CampaignDrop
import java.io.IOException
import java.time.Duration
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.*
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink

enum class DiscordDelivery { IDLE, TESTING, TEST_SENT, SENT, FAILED, LIMITED, BUSY, UNREADABLE }
data class DiscordStatus(val configured: Boolean = false, val delivery: DiscordDelivery = DiscordDelivery.IDLE)

class DiscordNotifications(
    private val store: SecureSessionStore,
    client: OkHttpClient = OkHttpClient(),
) : AutoCloseable {
    private val http = client.newBuilder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).callTimeout(Duration.ofSeconds(8)).build()
    private val sender = ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, ArrayBlockingQueue(32),
        { task -> Thread(task, "discord-notifications").apply { isDaemon = true } })
    private var destination: String? = null
    private var generation = 0L
    private var activeCall: Call? = null
    private var cooldownUntil = 0L
    private var incidents = OperationalAlerts()
    private var lastTest: Long? = null
    @Volatile var status = DiscordStatus()
        private set

    init {
        try {
            destination = store.readDiscordWebhook()?.also { require(validUrl(it)) }
            status = DiscordStatus(destination != null)
        } catch (_: Exception) {
            status = DiscordStatus(delivery = DiscordDelivery.UNREADABLE)
        }
    }

    @Synchronized fun configure(url: String?) {
        require(url == null || validUrl(url))
        check(url == null || status.delivery != DiscordDelivery.UNREADABLE) { "Remove the unreadable webhook before replacing it." }
        if (status.delivery != DiscordDelivery.UNREADABLE && destination == url) return
        store.saveDiscordWebhook(url)
        generation++
        activeCall?.cancel()
        sender.queue.clear()
        incidents = OperationalAlerts()
        cooldownUntil = 0L
        lastTest = null
        destination = url
        status = DiscordStatus(url != null)
    }

    @Synchronized fun test(): Boolean {
        check(destination != null) { "Save a Discord webhook first." }
        val now = System.nanoTime()
        if (lastTest?.let { now - it < TimeUnit.SECONDS.toNanos(10) } == true) return false
        val queued = enqueue(buildJsonObject {
            put("title", "Twitch Dock Drops")
            put("description", "Your Discord webhook is connected.")
        }, test = true)
        if (queued) lastTest = now
        return queued
    }

    @Synchronized fun claimed(campaign: Campaign, drop: CampaignDrop) {
        if (destination == null) return
        val rewards = (listOf(drop.name) + drop.rewards.take(12).map { it.name }).filter(String::isNotBlank).distinct()
        val embed = buildJsonObject {
            put("title", "Drop claimed")
            put("color", 0x9146ff)
            putJsonArray("fields") {
                for ((name, value) in listOf("Game" to campaign.gameName, "Campaign" to campaign.name,
                    "Rewards" to rewards.joinToString(", "))) {
                    addJsonObject { put("name", name); put("value", fieldText(value)) }
                }
            }
            drop.rewards.firstNotNullOfOrNull { it.imageUrl?.takeIf(publicArtwork::matches) }?.let {
                putJsonObject("thumbnail") { put("url", it) }
            }
        }
        enqueue(embed, test = false)
    }

    @Synchronized internal fun observe(snapshot: com.nathan.twitchdropsminer.android.data.model.RuntimeSnapshot, enabled: Boolean) {
        if (!enabled || destination == null) {
            incidents = OperationalAlerts()
            return
        }
        incidents.observe(snapshot, java.time.Instant.now()) { event ->
            enqueue(buildJsonObject {
                put("title", event.title)
                put("description", event.text)
                put("color", 0x9146ff)
            }, test = false)
        }
    }

    private fun enqueue(embed: JsonObject, test: Boolean): Boolean {
        val owner = generation
        if (test && cooldownUntil != 0L && System.nanoTime() < cooldownUntil) return false
        return try {
            sender.execute { deliver(owner, embed, test) }
            if (test) status = status.copy(delivery = DiscordDelivery.TESTING)
            true
        } catch (_: RejectedExecutionException) {
            status = status.copy(delivery = DiscordDelivery.BUSY)
            false
        }
    }

    private fun deliver(owner: Long, embed: JsonObject, test: Boolean) {
        // Only a definite rate-limit rejection is safe to retry. A lost reply may mean delivery.
        repeat(3) {
            while (true) {
                val remaining = synchronized(this) {
                    if (owner != generation) return
                    if (cooldownUntil == 0L) 0L else cooldownUntil - System.nanoTime()
                }
                if (remaining <= 0L) break
                try { TimeUnit.NANOSECONDS.sleep(remaining.coerceAtMost(TimeUnit.SECONDS.toNanos(1))) }
                catch (_: InterruptedException) { return }
            }
            if (!attempt(owner, embed, test)) return
        }
        synchronized(this) { if (owner == generation) status = status.copy(delivery = DiscordDelivery.FAILED) }
    }

    private fun attempt(owner: Long, embed: JsonObject, test: Boolean): Boolean {
        val call = synchronized(this) {
            val target = destination ?: return false
            if (owner != generation) return false
            val json = buildJsonObject {
                putJsonArray("embeds") { add(embed) }
                putJsonObject("allowed_mentions") { putJsonArray("parse") {} }
            }.toString()
            val body = object : RequestBody() {
                override fun contentType() = "application/json".toMediaType()
                override fun isOneShot() = true
                override fun writeTo(sink: BufferedSink) { sink.writeUtf8(json) }
            }
            http.newCall(Request.Builder().url("$target?wait=true").post(body).build()).also { activeCall = it }
        }
        var retryAfter = 0L
        val outcome = try {
            call.execute().use { response ->
                when {
                    response.isSuccessful -> if (test) DiscordDelivery.TEST_SENT else DiscordDelivery.SENT
                    response.code == 429 -> {
                        val seconds = response.header("Retry-After")?.toDoubleOrNull()?.takeIf(Double::isFinite)
                            ?: runCatching {
                                val text = response.body?.byteStream()?.readNBytes(4097) ?: return@runCatching null
                                require(text.size <= 4096)
                                Json.parseToJsonElement(text.decodeToString()).jsonObject["retry_after"]
                                    ?.jsonPrimitive?.doubleOrNull?.takeIf(Double::isFinite)
                            }.getOrNull()
                        retryAfter = seconds?.let { kotlin.math.ceil(it).toLong().coerceIn(1, 86400) } ?: 60
                        DiscordDelivery.LIMITED
                    }
                    else -> DiscordDelivery.FAILED
                }
            }
        } catch (_: IOException) { DiscordDelivery.FAILED }
        synchronized(this) {
            if (activeCall === call) activeCall = null
            if (owner == generation) {
                if (retryAfter > 0) cooldownUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(retryAfter)
                status = status.copy(delivery = outcome)
            }
        }
        return retryAfter > 0
    }

    @Synchronized override fun close() {
        generation++
        destination = null
        activeCall?.cancel()
        sender.shutdownNow()
        http.connectionPool.evictAll()
    }

    companion object {
        private val webhook = Regex("https://discord\\.com/api/webhooks/[1-9][0-9]{0,19}/[A-Za-z0-9_-]{1,200}")
        private val publicArtwork = Regex("https://static-cdn\\.jtvnw\\.net/[A-Za-z0-9_./~-]{1,450}")
        internal fun validUrl(value: String) = webhook.matches(value)
        private fun fieldText(value: String): String = buildString {
            for (character in value) {
                if (length >= 1022) break
                if (character in "\\`*_~|<>[]()") append('\\')
                append(if (character.isISOControl()) ' ' else character)
            }
        }.trim().ifBlank { "Unknown" }
    }
}
