package app.twitchdockdrops

import com.nathan.twitchdropsminer.android.data.local.SecureSessionStore
import com.nathan.twitchdropsminer.android.data.model.*
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.io.TempDir
import kotlin.test.*

class DiscordNotificationsTest {
    @TempDir lateinit var directory: Path
    private val url = "https://discord.com/api/webhooks/123456/fixture_token"
    private val drop = CampaignDrop("d", "Gift", 10, 10, 1f, true, false,
        listOf(DropReward("@everyone Ribbon", "item", "https://static-cdn.jtvnw.net/reward.png?private=value"),
            DropReward("Gift", "item", "https://static-cdn.jtvnw.net/public.png")))
    private val campaign = Campaign("c", "Winter", "Game")
    private fun store(key: Byte = 1) = SecureSessionStore(directory, Base64.getEncoder().encodeToString(ByteArray(32) { key }))
    private fun localClient(server: MockWebServer) = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        check(request.url.toString() == "$url?wait=true")
        chain.proceed(request.newBuilder().url(server.url("/channel")).build())
    }.build()
    private suspend fun awaitDelivery(service: DiscordNotifications, state: DiscordDelivery) = withTimeout(4000) {
        while (service.status.delivery != state) delay(10)
    }

    @Test fun `operational alerts require sustained interruption and verified recovery`() {
        val policy = OperationalAlerts()
        val sent = mutableListOf<OperationalAlert>()
        val normal = RuntimeSnapshot(account = LoginSession(LoginState.LoggedIn, "Connected"),
            health = SessionHealth(validatedAt = Instant.EPOCH), miningRequested = true)
        fun step(at: Long, state: RuntimeSnapshot) = policy.observe(state, Instant.ofEpochSecond(at)) { sent.add(it) }
        step(0, normal)
        step(1799, normal)
        assertTrue(sent.isEmpty())
        step(1800, normal)
        step(1801, normal)
        step(1810, normal.copy(phase = RuntimePhase.Watching, currentChannel = Channel(123L, "Fixture"),
            miningActive = true, progressStatus = "confirmed"))
        val expired = normal.copy(account = LoginSession(LoginState.Expired, "Needs login"))
        step(1900, expired)
        step(1910, expired)
        step(1920, normal.copy(health = SessionHealth()))
        step(1930, normal)
        step(1940, expired)
        assertEquals(listOf(OperationalAlert.Interrupted, OperationalAlert.Watching,
            OperationalAlert.Login, OperationalAlert.Connected), sent)
    }

    @Test fun `429 cooldown preserves queued claims but an ambiguous response is never retried`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setResponseCode(429).setBody("""{"retry_after":0.01}"""))
            server.enqueue(MockResponse().setResponseCode(204))
            server.enqueue(MockResponse().setResponseCode(503).addHeader("Retry-After", "0"))
            DiscordNotifications(store(), localClient(server)).use { service ->
                service.configure(url)
                service.claimed(campaign, drop)
                awaitDelivery(service, DiscordDelivery.LIMITED)
                service.claimed(campaign, drop.copy(name = "Second"))
                awaitDelivery(service, DiscordDelivery.FAILED)
                assertEquals(3, server.requestCount)
                assertEquals(server.takeRequest().body.readUtf8(), server.takeRequest().body.readUtf8())
                assertContains(server.takeRequest().body.readUtf8(), "Second")
            }
        }
    }

    @Test fun `only canonical Discord channel webhooks are accepted`() {
        assertTrue(DiscordNotifications.validUrl(url))
        for (bad in listOf("http://", "https://user@", "https://127.0.0.1/", "https://discord.com:444/",
            "https://discord.com.evil.example/")) {
            assertFalse(DiscordNotifications.validUrl(url.replace("https://", bad)))
        }
        for (suffix in listOf("?thread_id=1", "#token", "/messages/1", "%2f", "\n")) {
            assertFalse(DiscordNotifications.validUrl(url + suffix))
        }
    }

    @Test fun `claims and explicit tests send fixed redacted embeds and rate limits stop new messages`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setBody("{\"id\":\"synthetic\"}"))
            server.enqueue(MockResponse().setResponseCode(429).addHeader("Retry-After", "60"))
            DiscordNotifications(store(), localClient(server)).use { service ->
                service.claimed(campaign, drop)
                assertEquals(0, server.requestCount)
                service.configure(url)
                service.claimed(campaign, drop)
                awaitDelivery(service, DiscordDelivery.SENT)
                val request = assertNotNull(server.takeRequest(1, TimeUnit.SECONDS))
                assertNull(request.getHeader("Authorization"))
                assertNull(request.getHeader("Cookie"))
                val payload = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                assertEquals(emptyList(), payload.getValue("allowed_mentions").jsonObject.getValue("parse").jsonArray.toList())
                assertContains(payload.toString(), "@everyone Ribbon")
                assertContains(payload.toString(), "public.png")
                assertFalse("private=value" in payload.toString() || "fixture_token" in payload.toString())
                assertTrue(service.test())
                awaitDelivery(service, DiscordDelivery.LIMITED)
                val test = assertNotNull(server.takeRequest(1, TimeUnit.SECONDS))
                assertContains(test.body.readUtf8(), "Your Discord webhook is connected.")
                service.claimed(campaign, drop)
                assertFalse(service.test())
                assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
            }
        }
    }

    @Test fun `redirects never forward a webhook and a failure preserves the saved destination`() = runBlocking {
        MockWebServer().use { target -> MockWebServer().use { server ->
            server.start(); target.start()
            server.enqueue(MockResponse().setResponseCode(307).addHeader("Location", target.url("/unexpected")))
            DiscordNotifications(store(), localClient(server)).use { service ->
                service.configure(url)
                service.test()
                awaitDelivery(service, DiscordDelivery.FAILED)
                assertEquals(0, target.requestCount)
                assertTrue(service.status.configured)
            }
        } }
    }

    @Test fun `changing channels discards alerts queued for the old webhook`() = runBlocking {
        val entered = java.util.concurrent.CountDownLatch(1)
        val finish = java.util.concurrent.CountDownLatch(1)
        val seen = java.util.concurrent.CopyOnWriteArrayList<String>()
        val replacement = url.replace("123456", "123457")
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            seen.add(request.url.encodedPath)
            if (seen.size == 1) {
                entered.countDown()
                check(finish.await(4, TimeUnit.SECONDS))
            }
            okhttp3.Response.Builder().request(request).protocol(okhttp3.Protocol.HTTP_1_1)
                .code(204).message("No content").body(ByteArray(0).toResponseBody()).build()
        }.build()
        DiscordNotifications(store(), client).use { service ->
            try {
                service.configure(url)
                service.claimed(campaign, drop)
                assertTrue(entered.await(4, TimeUnit.SECONDS))
                service.claimed(campaign, drop)
                service.configure(replacement)
                assertTrue(service.test())
            } finally { finish.countDown() }
            awaitDelivery(service, DiscordDelivery.TEST_SENT)
            assertEquals(listOf("/api/webhooks/123456/fixture_token", "/api/webhooks/123457/fixture_token"), seen.toList())
        }
    }

    @Test fun `encrypted webhook survives restart and mismatched keys without touching Twitch login`() {
        val store = store()
        val session = StoredTwitchSession("fixture-access", "42", "device", Instant.now())
        store.saveTwitchSession(session)
        DiscordNotifications(store).use { it.configure(url) }
        val file = directory.resolve("discord-webhook.enc")
        val original = Files.readString(file)
        assertFalse(original.contains("fixture_token"))
        DiscordNotifications(store(2)).use {
            assertEquals(DiscordStatus(false, DiscordDelivery.UNREADABLE), it.status)
            assertFailsWith<IllegalStateException> { it.configure(url) }
            assertEquals(original, Files.readString(file))
        }
        DiscordNotifications(store()).use {
            assertEquals(DiscordStatus(true), it.status)
            it.configure(null)
            assertEquals(DiscordStatus(), it.status)
        }
        assertFalse(Files.exists(file))
        assertEquals(session, store.twitchSession())
    }
}
