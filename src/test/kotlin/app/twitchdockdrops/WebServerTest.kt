package app.twitchdockdrops

import com.nathan.twitchdropsminer.android.data.local.LogRepository
import com.nathan.twitchdropsminer.android.data.local.SecureSessionStore
import com.nathan.twitchdropsminer.android.data.local.SettingsRepository
import com.nathan.twitchdropsminer.android.data.model.Campaign
import com.nathan.twitchdropsminer.android.data.model.Channel
import com.nathan.twitchdropsminer.android.data.model.StoredTwitchSession
import com.nathan.twitchdropsminer.android.data.network.NetworkStatusProvider
import com.nathan.twitchdropsminer.android.data.twitch.CurrentDropProgress
import com.nathan.twitchdropsminer.android.data.twitch.DeviceAuthorization
import com.nathan.twitchdropsminer.android.data.twitch.DeviceTokenPollResult
import com.nathan.twitchdropsminer.android.data.twitch.DropClaimResult
import com.nathan.twitchdropsminer.android.data.twitch.TwitchApi
import com.nathan.twitchdropsminer.android.data.twitch.ValidatedToken
import com.nathan.twitchdropsminer.android.data.twitch.CategorySearch
import com.nathan.twitchdropsminer.android.data.twitch.CategorySearchException
import com.nathan.twitchdropsminer.android.data.twitch.TwitchCategory
import com.nathan.twitchdropsminer.android.data.twitch.TwitchCategoryPage
import com.nathan.twitchdropsminer.android.runtime.LocalMinerRuntime
import java.nio.file.Path
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.jupiter.api.io.TempDir

class WebServerTest {
    @Test fun `dashboard distinguishes seed and issuance failure without forwarding worker secrets`() = runBlocking {
        for ((code, guidance) in listOf("seed_failed" to "renewal seed", "issuance_failed" to "separate renewal browser",
            "capture_failed" to "signed-in browser", "sdk_timeout" to "did not become ready",
            "sdk_script" to "could not load or initialize", "sdk_fetch" to "integrity request",
            "sdk_rejected" to "successful integrity response", "sdk_cookie" to "usable renewal cookie",
            "sdk_proof" to "stale or could not be verified", "private-token" to "login browser stopped")) {
            MockWebServer().use { worker ->
                var id = ""
                worker.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        assertEquals("1", request.getHeader("X-DockDrops-Internal"))
                        return MockResponse().setBody(when (request.path) {
                            "/start" -> { id = Json.parseToJsonElement(request.body.readUtf8()).jsonObject.getValue("id").jsonPrimitive.content; "{}" }
                            "/status" -> """{"id":"$id","state":"failed","error":"$code","context":{"authorization":"private-token"}}"""
                            "/cancel" -> {
                                assertEquals(id, Json.parseToJsonElement(request.body.readUtf8()).jsonObject.getValue("id").jsonPrimitive.content)
                                "{}"
                            }
                            else -> error("Unexpected worker route")
                        })
                    }
                }
                worker.start()
                DashboardLogin(runtime, worker.port).use { bridge ->
                    bridge.start(runtime.startManagedBrowserAuthentication())
                    withTimeout(5000) {
                        while (bridge.view().getValue("state").jsonPrimitive.content != "failed") delay(10)
                    }
                    assertTrue(bridge.view().getValue("error").jsonPrimitive.content.contains(guidance))
                    assertFalse(bridge.view().toString().contains("private-token"))
                    assertEquals(setOf("id", "state", "error"), bridge.view().keys)
                }
                assertEquals(3, worker.requestCount)
            }
        }
    }

    @Test fun `dashboard login routes enforce origin method body and input boundaries even when disabled`() {
        execute("/api/auth/options").use { assertEquals("{\"dashboard\":false}", it.body!!.string()) }
        execute("/api/auth/dashboard/status").use {
            assertEquals(200, it.code); assertEquals("no-store", it.header("Cache-Control"))
            assertTrue(it.body!!.string().contains("unavailable"))
        }
        for (action in listOf("start", "activate", "cancel", "finish", "input")) {
            val path = "/api/auth/dashboard/$action"
            execute(path).use { assertError(it, 405) }
            execute(path, "POST", "{}", origin = "https://evil.example").use { assertError(it, 403) }
            execute(path, "POST", "{}", contentType = "text/plain").use { assertError(it, 415) }
            execute(path, "POST", "{\"padding\":\"${"x".repeat(66000)}\"}").use { assertError(it, 413) }
        }
        execute("/api/auth/dashboard/start", "POST", "{}").use { assertError(it, 503) }
        for (body in listOf(
            """{"id":"view","kind":"key","key":"F12","shift":false}""",
            """{"id":"view","kind":"click","x":1100,"y":0}""",
            """{"id":"view","kind":"click","x":1.5,"y":0}""",
            """{"id":"view","kind":"text","text":"secret\n"}""",
            """{"id":"view","kind":"text","text":42}""",
            """{"id":"view","kind":"key","key":"Tab","shift":"true"}""",
        )) execute("/api/auth/dashboard/input", "POST", body).use { assertError(it, 400) }
        // Whitespace is meaningful inside credentials and must never be trimmed.
        execute("/api/auth/dashboard/input", "POST", """{"id":"view","kind":"text","text":" "}""").use { assertError(it, 503) }
        for (path in listOf("/browser-login.html", "/browser-login.js", "/browser-login.css")) {
            execute(path).use { assertEquals(200, it.code) }
        }
    }

    @Test fun `helper routes require trusted origin bounded strict JSON and one pairing owner`() = runBlocking {
        for (path in listOf("/api/auth/browser/start","/api/auth/browser/claim","/api/auth/browser/submit","/api/auth/browser/status")) {
            execute(path,"POST","{}",origin="https://evil.example").use { assertError(it,403) }
            execute(path).use { assertError(it,405) }
            execute(path,"POST","{}",contentType="text/plain").use { assertError(it,415) }
            execute(path,"POST","{\"padding\":\"${"x".repeat(66000)}\"}").use { assertError(it,413) }
        }
        execute("/api/auth/browser/start","POST","{}").use { assertEquals(202,it.code) }
        val code = withTimeout(2000) { runtime.snapshot.first { it.account.oauthCode != null }.account.oauthCode!! }
        val ticket = execute("/api/auth/browser/claim","POST","""{"code":"$code"}""").use {
            assertEquals(200,it.code)
            assertEquals("no-store",it.header("Cache-Control"))
            val receipt = Json.parseToJsonElement(it.body!!.string()).jsonObject
            assertEquals("900", receipt.getValue("interactiveSeconds").jsonPrimitive.content)
            assertTrue(java.time.Instant.parse(receipt.getValue("expiresAt").jsonPrimitive.content) > java.time.Instant.now().plusSeconds(1100))
            receipt.getValue("ticket").jsonPrimitive.content
        }
        execute("/api/auth/browser/claim","POST","""{"code":"$code"}""").use { assertError(it,400) }
        execute("/api/state").use { assertFalse(it.body!!.string().contains(ticket)) }
        execute("/api/auth/browser/submit","POST","""{"ticket":"$ticket","context":{}}""").use { assertError(it,400) }
        execute("/api/session/reset","POST","{}").use { assertEquals(200,it.code) }
        execute("/api/auth/browser/status","POST","""{"ticket":"$ticket"}""").use { assertError(it,400) }
        execute("/login-helper.mjs").use {
            assertEquals(200,it.code); assertTrue(it.header("Content-Disposition").orEmpty().contains("attachment"))
            assertTrue(it.body!!.string().contains("MIT License"))
        }
    }

    @TempDir
    lateinit var directory: Path

    private lateinit var settings: SettingsRepository
    private lateinit var logs: LogRepository
    private lateinit var runtime: LocalMinerRuntime
    private lateinit var server: WebServer
    private lateinit var discord: DiscordNotifications
    private val client = OkHttpClient.Builder().retryOnConnectionFailure(false).build()
    private var categoryLookup: suspend (String, String?) -> TwitchCategoryPage = { _, _ -> TwitchCategoryPage(listOf(TwitchCategory("42", "Future Game"))) }

    @BeforeTest
    fun startServer() {
        settings = SettingsRepository(directory)
        logs = LogRepository(directory)
        val secure = SecureSessionStore(directory, Base64.getEncoder().encodeToString(ByteArray(32) { 7 }))
        discord = DiscordNotifications(secure, OkHttpClient.Builder().addInterceptor {
            throw java.io.IOException("Synthetic delivery failure")
        }.build())
        runtime = LocalMinerRuntime(
            settings,
            secure,
            logs,
            NoopTwitchApi,
            OnlineNetwork,
        )
        server = WebServer(
            port = 0,
            discord = discord,
            runtime = runtime,
            settingsRepository = settings,
            logRepository = logs,
            trustedOrigins = setOf("http://127.0.0.1:*"),
            maxSseClients = 1,
            categorySearch = CategorySearch { request -> categoryLookup(request.query, request.after) },
        )
        server.start()
    }

    @AfterTest
    fun stopServer() {
        server.close()
        discord.close()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    @Test fun `Discord settings enforce origin and publish only connection status`() {
        val base = "/api/notifications/discord"
        val secret = "https://discord.com/api/webhooks/42/fixture_discord_token"
        val body = """{"url":"$secret"}"""
        execute("$base/save", "POST", body, origin = "https://other.example").use { assertEquals(403, it.code) }
        execute("$base/save", "POST", """{"url":"https://example.test/private"}""").use { assertEquals(400, it.code) }
        execute("$base/save", "POST", """{"url":"$secret","extra":true}""").use { assertEquals(400, it.code) }
        execute("$base/save", "POST", """{"$secret":true}""").use {
            assertEquals(400, it.code)
            assertFalse("fixture_discord_token" in it.body!!.string())
        }
        execute("$base/save", "POST", body).use { assertEquals(200, it.code) }
        execute("/api/state").use {
            val state = it.body!!.string()
            assertTrue(Json.parseToJsonElement(state).jsonObject.getValue("server").jsonObject.getValue("discord")
                .jsonObject.getValue("configured").jsonPrimitive.content.toBoolean())
            assertFalse("fixture_discord_token" in state)
        }
        execute("$base/test", "GET").use { assertEquals(405, it.code) }
        execute("$base/test", "POST", "{}").use { assertEquals(202, it.code) }
        execute("$base/remove", "POST", "{}").use { assertEquals(200, it.code) }
        execute("$base/test", "POST", "{}").use { assertEquals(409, it.code) }
        assertEquals(DiscordStatus(), discord.status)
    }

    @Test
    fun `host is validated for health state events and static files`() {
        listOf("/api/health", "/api/state", "/api/events", "/api/categories/search?q=game", "/app.js").forEach { path ->
            execute(path, host = "evil.example").use { response ->
                assertEquals(403, response.code, path)
                assertStructuredError(response)
            }
        }
    }

    @Test
    fun `public category search returns explicit fields without a session or campaign`() {
        var received = ""
        categoryLookup = { query, _ -> received = query; TwitchCategoryPage(listOf(TwitchCategory("42", "Future Game"))) }
        execute("/api/categories/search?q=%20Future%20Game%20").use {
            assertEquals(200, it.code)
            assertEquals("""{"query":"Future Game","categories":[{"id":"42","name":"Future Game"}],"nextCursor":null}""", it.body!!.string())
        }
        assertEquals("Future Game", received)
        assertTrue(runtime.snapshot.value.campaigns.isEmpty())
        assertTrue(settings.settings.value.selectedGamePriority.isEmpty())
    }

    @Test
    fun `category search validates query and method before upstream work`() {
        categoryLookup = { _, _ -> error("Must not query Twitch") }
        listOf("", "?q=a", "?q=ab&q=cd", "?query=ab", "?q=ab%0Acd", "?q=${"a".repeat(101)}",
            "?q=abc&after=NTA%3D", "?q=%20abc%20&after=NTA%3D", "?q=star&after=", "?q=star&after=one&after=two",
            "?q=star&after=%0A", "?q=star&after=${"a".repeat(513)}", "?q=star&limit=100").forEach { suffix ->
            execute("/api/categories/search$suffix").use { assertError(it, 400) }
        }
        execute("/api/categories/search?q=game", "POST", "{}").use { assertError(it, 405) }
    }

    @Test
    fun `category errors distinguish upstream failures from capacity and stay structured`() {
        categoryLookup = { _, _ -> throw CategorySearchException() }
        execute("/api/categories/search?q=game").use { assertError(it, 502) }
        categoryLookup = { _, _ -> throw CategorySearchException(busy = true) }
        execute("/api/categories/search?q=game").use { assertError(it, 429) }
    }

    @Test
    fun `category pages retain all fifty results and pass opaque cursors`() {
        var received: String? = null
        categoryLookup = { _, after ->
            received = after
            TwitchCategoryPage((1..50).map { TwitchCategory("$it", "Game $it") }, "MTAw")
        }
        execute("/api/categories/search?after=NTA%3D&q=star").use {
            assertEquals(200, it.code)
            val body = it.body!!.string()
            assertTrue(body.contains("\"name\":\"Game 50\""))
            assertTrue(body.contains("\"nextCursor\":\"MTAw\""))
        }
        assertEquals("NTA=", received)
        execute("/api/categories/search?q=st").use {
            val body = it.body!!.string()
            assertTrue(body.contains("\"name\":\"Game 12\""))
            assertFalse(body.contains("\"name\":\"Game 13\""))
            assertTrue(body.contains("\"nextCursor\":null"))
        }
    }

    @Test
    fun `trusted host and origin accept a valid persisted mutation`() {
        execute(
            "/api/settings",
            method = "PUT",
            body = """{"watchIntervalSeconds":21,"fallbackToOtherGames":true,"preferFollowedChannels":true,
                "deadlineAware":true,"operationalAlerts":true,"upgradeRetainedBrowser":true}""",
        ).use { response ->
            assertEquals(200, response.code)
            assertEquals("{\"ok\":true}", response.body!!.string())
        }

        val restarted = SettingsRepository(directory).settings.value
        assertEquals(21, restarted.watchIntervalSeconds)
        assertTrue(restarted.fallbackToOtherGames)
        assertTrue(restarted.preferFollowedChannels)
        assertTrue(restarted.deadlineAware && restarted.operationalAlerts && restarted.upgradeRetainedBrowser)
    }

    @Test
    fun `mutation origin is required and must be explicitly trusted`() {
        execute("/api/settings", "PUT", """{"debugLogging":true}""", origin = null).use {
            assertEquals(403, it.code)
            assertStructuredError(it)
        }
        execute(
            "/api/settings",
            "PUT",
            """{"debugLogging":true}""",
            origin = "https://evil.example",
        ).use {
            assertEquals(403, it.code)
            assertStructuredError(it)
        }
    }

    @Test
    fun `lan mode accepts private same-origin addresses only`() {
        val enabled = TrustedRequestPolicy(
            trustedHosts = setOf("localhost"),
            trustedOrigins = setOf("http://localhost:*"),
            allowLanAccess = true,
        )
        listOf(
            "10.20.30.40:8080" to "http://10.20.30.40:8080",
            "172.31.5.8:9090" to "http://172.31.5.8:9090",
            "192.168.1.25:8080" to "http://192.168.1.25:8080",
            "169.254.10.4:8080" to "http://169.254.10.4:8080",
            "[fd00::25]:8080" to "http://[fd00::25]:8080",
        ).forEach { (host, origin) ->
            enabled.verifyHost(listOf(host))
            enabled.verifyOrigin(listOf(origin), listOf(host))
        }

        assertFailsWith<IllegalArgumentException> {
            enabled.verifyHost(listOf("203.0.113.10:8080"))
        }
        assertFailsWith<IllegalArgumentException> {
            enabled.verifyOrigin(
                listOf("http://192.168.1.26:8080"),
                listOf("192.168.1.25:8080"),
            )
        }

        val disabled = TrustedRequestPolicy(
            trustedHosts = setOf("localhost"),
            trustedOrigins = setOf("http://localhost:*"),
        )
        assertFailsWith<IllegalArgumentException> {
            disabled.verifyHost(listOf("192.168.1.25:8080"))
        }
    }

    @Test
    fun `request methods content type body and route errors are stable json`() {
        execute("/api/state", "POST", "{}").use { assertError(it, 405) }
        execute("/api/settings", "POST", "{}").use { assertError(it, 405) }
        execute("/api/settings", "PUT", "{}", contentType = "text/plain").use { assertError(it, 415) }
        execute("/api/settings", "PUT", "").use { assertError(it, 400) }
        execute("/api/settings", "PUT", "{").use { assertError(it, 400) }
        execute("/api/missing").use { assertError(it, 404) }
        execute("/missing").use { assertError(it, 404) }
    }

    @Test
    fun `wrong json types ranges unknown fields and body size are rejected as 400 or 413`() {
        val invalid = listOf(
            "/api/settings" to """{"watchIntervalSeconds":"59"}""",
            "/api/settings" to """{"fallbackToOtherGames":"true"}""",
            "/api/settings" to """{"preferFollowedChannels":"true"}""",
            "/api/settings" to """{"inventoryRefreshMinutes":-1}""",
            "/api/channels/select" to """{"channelId":-1}""",
            "/api/priorities/move" to """{"gameName":"Game","offset":99}""",
            "/api/priorities/set" to """{"gameName":false,"priority":1}""",
            "/api/campaigns/exclusion" to """{"campaignIds":[1],"excluded":true}""",
            "/api/miner/start" to """{"unexpected":true}""",
        )
        invalid.forEach { (path, body) ->
            execute(path, if (path == "/api/settings") "PUT" else "POST", body).use {
                assertError(it, 400)
            }
        }
        execute(
            "/api/settings",
            "PUT",
            "{\"debugLogging\":true,\"padding\":\"${"x".repeat(65 * 1024)}\"}",
        ).use { assertError(it, 413) }
    }

    @Test
    fun `concurrent settings mutations do not lose unrelated fields`() = runBlocking {
        listOf(
            """{"watchIntervalSeconds":37}""",
            """{"fallbackToOtherGames":true}""",
        ).map { body ->
            async(Dispatchers.IO) {
                execute("/api/settings", "PUT", body).use { response -> response.code }
            }
        }.awaitAll().forEach { assertEquals(200, it) }

        assertEquals(37, settings.settings.value.watchIntervalSeconds)
        assertTrue(settings.settings.value.fallbackToOtherGames)
    }

    @Test
    fun `priority response waits for persistence and survives restart`() {
        execute(
            "/api/priorities/toggle",
            "POST",
            """{"gameName":"Saved Gap Game"}""",
        ).use { assertEquals(200, it.code) }

        assertEquals(
            listOf("Saved Gap Game"),
            SettingsRepository(directory).settings.value.selectedGamePriority,
        )
    }

    @Test fun `session actions require same-origin strict input and respect stale cancellation`() = runBlocking {
        for (path in listOf("/api/auth/check", "/api/auth/cancel")) {
            execute(path, "POST", "{}", origin = null).use { assertError(it, 403) }
            execute(path, "POST", """{"unknown":true}""").use { assertError(it, 400) }
            execute(path).use { assertError(it, 405) }
        }
        execute("/api/auth/check", "POST", "{}").use { assertError(it, 429) }
        runtime.startBrowserAuthentication()
        val attempt = withTimeout(3000) { runtime.snapshot.first { it.loginAttempt != null } }.loginAttempt!!
        execute("/api/auth/cancel", "POST", """{"attempt":${attempt + 1}}""").use { assertEquals(202, it.code) }
        runtime.stopMiningAndJoin()
        assertEquals(attempt, runtime.snapshot.value.loginAttempt)
        execute("/api/auth/cancel", "POST", """{"attempt":$attempt}""").use { assertEquals(202, it.code) }
        withTimeout(3000) { runtime.snapshot.first { it.loginAttempt == null } }
        assertNull(runtime.snapshot.value.account.oauthCode)
    }

    @Test fun `exclusion overflow is explicit and preserves the old file`() = runBlocking {
        val ids = (1..500).map { "campaign-$it" }.toSet()
        settings.update { it.copy(excludedCampaignIds = ids) }
        execute("/api/campaigns/exclusion", "POST", """{"campaignIds":["new"],"excluded":true}""").use {
            assertError(it, 409)
        }
        assertEquals(ids, SettingsRepository(directory).settings.value.excludedCampaignIds)
    }

    @Test
    fun `full priority list reports conflict and preserves the saved order`() = runBlocking {
        val names = (1..500).map { "Game $it" }
        settings.update { it.copy(selectedGamePriority = names) }
        execute("/api/priorities/set", "POST", """{"gameName":"New","priority":1}""").use {
            assertError(it, 409)
        }
        assertEquals(names, SettingsRepository(directory).settings.value.selectedGamePriority)
    }

    @Test
    fun `channel selection command accepts a positive numeric identifier`() {
        execute(
            "/api/channels/select",
            "POST",
            """{"channelId":123456789}""",
        ).use { response ->
            assertEquals(202, response.code)
            assertEquals("{\"ok\":true}", response.body!!.string())
        }
    }

    @Test
    fun `sse clients are bounded and assets are revalidated`() {
        val first = execute("/api/events")
        try {
            assertEquals(200, first.code)
            execute("/api/events").use { second -> assertError(second, 503) }
        } finally {
            first.close()
        }

        listOf("/", "/app.js", "/app.css", "/theme-init.js").forEach { path ->
            execute(path).use { response ->
                assertEquals(200, response.code)
                assertEquals("no-cache", response.header("Cache-Control"))
            }
        }
    }

    private fun execute(
        path: String,
        method: String = "GET",
        body: String? = null,
        host: String? = null,
        origin: String? = if (method == "GET") null else "http://127.0.0.1:${server.boundPort}",
        contentType: String = "application/json",
    ): Response {
        val builder = Request.Builder().url("http://127.0.0.1:${server.boundPort}$path")
        if (host != null) builder.header("Host", host)
        if (origin != null) builder.header("Origin", origin)
        val requestBody = body?.toRequestBody(contentType.toMediaType())
        builder.method(method, requestBody)
        return client.newCall(builder.build()).execute()
    }

    private fun assertError(response: Response, status: Int) {
        assertEquals(status, response.code)
        assertStructuredError(response)
    }

    private fun assertStructuredError(response: Response) {
        val body = response.body!!.string()
        assertTrue(body.startsWith("{\"error\":"), body)
        assertFalse(body.contains("accessToken"))
        assertFalse(body.contains("deviceCode"))
        assertFalse(body.contains("filesystem-secret"))
    }
}

private object OnlineNetwork : NetworkStatusProvider {
    override val isOnline: StateFlow<Boolean> = MutableStateFlow(true)
}

private object NoopTwitchApi : TwitchApi {
    override suspend fun requestDeviceCode(deviceId: String): DeviceAuthorization = unused()
    override suspend fun pollDeviceToken(deviceCode: String, deviceId: String): DeviceTokenPollResult = unused()
    override suspend fun validateAccessToken(accessToken: String): ValidatedToken = unused()
    override suspend fun fetchCampaigns(session: StoredTwitchSession): List<Campaign> = emptyList()
    override suspend fun fetchEligibleChannels(session: StoredTwitchSession, campaign: Campaign, limit: Int, followedChannels: List<Channel>): List<Channel> = emptyList()
    override suspend fun fetchChannel(session: StoredTwitchSession, login: String, expectedGame: String?): Channel = unused()
    override suspend fun sendWatchMinute(session: StoredTwitchSession, channel: Channel): Boolean = false
    override suspend fun currentDrop(session: StoredTwitchSession, channelId: Long): CurrentDropProgress? = null
    override suspend fun claimDrop(session: StoredTwitchSession, dropInstanceId: String): DropClaimResult = unused()
    override fun newDeviceId(): String = "device"

    private fun unused(): Nothing = error("Not used")
}
