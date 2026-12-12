package app.twitchdockdrops

import com.nathan.twitchdropsminer.android.data.model.nextDisplayBoundary

import com.nathan.twitchdropsminer.android.data.local.GamePriorityLimitException
import com.nathan.twitchdropsminer.android.data.local.LogRepository
import com.nathan.twitchdropsminer.android.data.local.SettingsRepository
import com.nathan.twitchdropsminer.android.data.model.AppSettings
import com.nathan.twitchdropsminer.android.data.model.AutoModePriority
import com.nathan.twitchdropsminer.android.data.model.LocalLogEntry
import com.nathan.twitchdropsminer.android.data.model.RuntimeSnapshot
import com.nathan.twitchdropsminer.android.data.model.BrowserSessionContext
import com.nathan.twitchdropsminer.android.data.twitch.CategorySearch
import com.nathan.twitchdropsminer.android.data.twitch.CategorySearchException
import com.nathan.twitchdropsminer.android.data.twitch.CategorySearchRequest
import com.nathan.twitchdropsminer.android.runtime.LocalMinerRuntime
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class WebServer(
    port: Int,
    private val runtime: LocalMinerRuntime,
    private val settingsRepository: SettingsRepository,
    private val logRepository: LogRepository,
    listenHost: String = "127.0.0.1",
    allowLanAccess: Boolean = false,
    trustedHosts: Set<String> = setOf("localhost", "127.0.0.1", "[::1]"),
    trustedOrigins: Set<String> = setOf(
        "http://localhost:$port",
        "http://127.0.0.1:$port",
        "http://[::1]:$port",
    ),
    private val maxSseClients: Int = DefaultMaxSseClients,
    private val categorySearch: CategorySearch? = null,
    private val dashboardLogin: DashboardLogin? = null,
    private val discord: DiscordNotifications? = null,
) : AutoCloseable {
    private val stateJson = StateJson()
    private val requestTrust = TrustedRequestPolicy(trustedHosts, trustedOrigins, allowLanAccess)
    private val mutationMutex = Mutex()
    private val eventClients = Semaphore(maxSseClients.coerceAtLeast(1), true)
    private val executor: ExecutorService = Executors.newVirtualThreadPerTaskExecutor()
    private val server = HttpServer.create(InetSocketAddress(listenHost, port), 0).apply {
        this.executor = this@WebServer.executor
        createContext("/", ::handle)
    }

    val boundPort: Int
        get() = server.address.port

    fun start() {
        server.start()
    }

    override fun close() {
        server.stop(1)
        executor.shutdownNow()
    }

    private fun handle(exchange: HttpExchange) {
        addSecurityHeaders(exchange)
        try {
            requestTrust.verifyHost(exchange.requestHeaders["Host"])
            when (exchange.requestURI.path) {
                "/api/health" -> exchange.requireGetAndRespond("{\"status\":\"ok\"}")
                "/api/claims" -> {
                    exchange.requireMethod("GET")
                    try { exchange.requireGetAndRespond(runtime.claimHistoryJson()) }
                    catch (_: IllegalStateException) { exchange.respondError(503, "Claim history is unavailable. Connect Twitch or recover the preserved history file.") }
                }
                "/api/state" -> exchange.requireGetAndRespond(currentState())
                "/api/categories/search" -> searchCategories(exchange)
                "/api/events" -> {
                    exchange.requireMethod("GET")
                    streamEvents(exchange)
                }
                "/api/auth/options" -> exchange.requireGetAndRespond("{\"dashboard\":${dashboardLogin != null}}")
                "/api/auth/dashboard/status", "/api/auth/dashboard/frame", "/api/auth/dashboard/start", "/api/auth/dashboard/activate",
                "/api/auth/dashboard/finish", "/api/auth/dashboard/input", "/api/auth/dashboard/cancel" -> handleDashboardLogin(exchange)
                "/api/auth/browser/claim", "/api/auth/browser/submit", "/api/auth/browser/status" ->
                    handleBrowserHelper(exchange)

                in MutationRoutes -> handleApiMutation(exchange)
                "/", "/index.html", "/app.css", "/app.js", "/theme-init.js", "/favicon.svg", "/login-helper.mjs",
                "/browser-login.html", "/browser-login.js", "/browser-login.css" ->
                    serveStatic(exchange)

                else -> throw RequestException(404, "Route not found.")
            }
        } catch (_: IOException) {
            exchange.close()
        } catch (error: RequestException) {
            exchange.respondError(error.status, error.message ?: "Invalid request.")
        } catch (_: Throwable) {
            System.err.println("HTTP request failed without exposing internal details.")
            exchange.respondError(500, "The request could not be completed.")
        }
    }

    private fun handleDashboardLogin(exchange: HttpExchange) {
        val action = exchange.requestURI.path.substringAfterLast('/')
        exchange.responseHeaders.set("Cache-Control", "no-store")
        if (action in setOf("status", "frame")) exchange.requireMethod("GET") else {
            exchange.requireMethod("POST")
            verifyMutationRequest(exchange)
        }
        val body = if (action in setOf("status", "frame")) null else exchange.readJsonBody()
        if (action == "status") {
            exchange.respondJson(200, dashboardLogin?.view()?.toString() ?: "{\"id\":\"\",\"state\":\"unavailable\",\"error\":\"Enable the optional Docker browser service to use dashboard login.\"}")
            return
        }
        if (action == "start" || action == "activate") body!!.noFields()
        if (action == "finish" || action == "cancel") { body!!.onlyFields("id"); body.requiredString("id", 36) }
        if (action == "input") validateBrowserInput(body!!)
        val login = dashboardLogin ?: throw RequestException(503, "Dashboard login requires the optional Docker browser service.")
        try {
            when (action) {
                "frame" -> {
                    val query = exchange.requestURI.rawQuery.orEmpty()
                    if (!query.matches(Regex("id=[0-9a-f-]{36}"))) throw RequestException(400, "Invalid login view.")
                    exchange.respondJson(200, buildJsonObject { put("image", login.frame(query.removePrefix("id="))) }.toString())
                    return
                }
                "start" -> runBlocking { mutationMutex.withLock { login.start(runtime.startManagedBrowserAuthentication()) } }
                "activate" -> runBlocking { mutationMutex.withLock { login.startActivation() } }
                "cancel" -> runBlocking { mutationMutex.withLock {
                    login.cancelView(body!!.requiredString("id", 36))
                } }
                else -> login.command(action, body!!)
            }
            exchange.respondJson(202, "{\"ok\":true}")
        } catch (_: IllegalArgumentException) {
            throw RequestException(409, "Login view expired or is not ready. Open it again.")
        } catch (_: IllegalStateException) {
            throw RequestException(503, "Browser service is unavailable. Retry or use the desktop helper.")
        } catch (_: IOException) {
            throw RequestException(503, "Browser service is unavailable. Retry or use the desktop helper.")
        }
    }

    private fun validateBrowserInput(body: JsonObject) {
        body.requiredString("id", 36)
        when (body.requiredString("kind", 10)) {
            "click" -> { body.onlyFields("id", "kind", "x", "y"); body.requiredLong("x", 0L..1099L); body.requiredLong("y", 0L..759L) }
            "wheel" -> { body.onlyFields("id", "kind", "delta"); body.requiredLong("delta", -760L..760L) }
            "text" -> {
                body.onlyFields("id", "kind", "text")
                val value = body["text"] as? JsonPrimitive
                if (value == null || !value.isString || value.content.length !in 1..256 || value.content.any { it.code < 32 || it.code == 127 }) throw RequestException(400, "Invalid browser input.")
            }
            "key" -> {
                body.onlyFields("id", "kind", "key", "shift")
                if (body.requiredString("key", 12) !in setOf("Tab", "Enter", "Backspace", "Delete", "Escape", "ArrowLeft", "ArrowRight", "ArrowUp", "ArrowDown", "Home", "End")) throw RequestException(400, "Invalid browser key.")
                if (body["shift"] !is JsonPrimitive || body["shift"]!!.jsonPrimitive.isString || body["shift"]!!.jsonPrimitive.booleanOrNull == null) throw RequestException(400, "Invalid browser modifier.")
            }
            else -> throw RequestException(400, "Invalid browser input.")
        }
    }

    private fun searchCategories(exchange: HttpExchange) {
        exchange.requireMethod("GET")
        val raw = exchange.requestURI.rawQuery.orEmpty()
        if (raw.length > 3000) {
            throw RequestException(400, "Category search parameters are too long.")
        }
        val parameters = try {
            val pairs = raw.split('&').map { part ->
                val pair = part.split('=', limit = 2)
                if (pair.size != 2 || pair[0] !in setOf("q", "after")) {
                    throw RequestException(400, "Provide q and optionally after for category search.")
                }
                pair[0] to URLDecoder.decode(pair[1], StandardCharsets.UTF_8)
            }
            if (pairs.map { it.first }.distinct().size != pairs.size) {
                throw RequestException(400, "Duplicate category search parameters.")
            }
            pairs.toMap()
        } catch (_: IllegalArgumentException) {
            throw RequestException(400, "Invalid category search encoding.")
        }
        val request = try {
            CategorySearchRequest(parameters["q"].orEmpty(), parameters["after"])
        } catch (error: IllegalArgumentException) {
            throw RequestException(400, error.message ?: "Invalid category search parameters.")
        }
        val search = categorySearch ?: throw RequestException(503, "Category search is unavailable.")
        val results = try {
            runBlocking { search.search(request) }
        } catch (error: CategorySearchException) {
            throw RequestException(if (error.busy) 429 else 502, error.message ?: "Category search failed.")
        }
        exchange.respondJson(200, stateJson.encodeCategories(request, results))
    }

    private fun handleBrowserHelper(exchange: HttpExchange) {
        exchange.requireMethod("POST")
        verifyMutationRequest(exchange)
        val body = exchange.readJsonBody()
        exchange.responseHeaders.set("Cache-Control", "no-store")
        try {
            val result = runBlocking {
                mutationMutex.withLock {
                    when (exchange.requestURI.path) {
                        "/api/auth/browser/claim" -> {
                            body.onlyFields("code")
                            val ticket = runtime.claimBrowserLogin(body.requiredString("code", 32))
                            buildJsonObject {
                                put("ticket", ticket)
                                put("expiresAt", runtime.browserLoginDeadline(ticket).toString())
                                put("interactiveSeconds", 900)
                            }
                        }
                        "/api/auth/browser/status" -> {
                            body.onlyFields("ticket")
                            val (state, revision) = runtime.helperLoginReceipt(body.requiredString("ticket", 64))
                            buildJsonObject { put("state", state); put("revision", revision) }
                        }
                        else -> {
                            body.onlyFields("ticket", "context")
                            val context = body["context"] as? JsonObject
                                ?: throw RequestException(400, "Browser context is required.")
                            runtime.submitBrowserSession(body.requiredString("ticket", 64), BrowserSessionContext.parse(context).also { it.requireFresh() })
                            buildJsonObject { put("ok", true) }
                        }
                    }
                }
            }
            exchange.respondJson(if (exchange.requestURI.path.endsWith("/submit")) 202 else 200, result.toString())
        } catch (_: IllegalArgumentException) {
            throw RequestException(400, "Browser helper request rejected. Check the pairing code or reconnect Twitch.")
        }
    }

    private fun handleApiMutation(exchange: HttpExchange) {
        exchange.requireMethod("POST", "PUT")
        verifyMutationRequest(exchange)
        val body = exchange.readJsonBody()
        val accepted = try {
            runBlocking {
                mutationMutex.withLock {
                    dispatchMutation(exchange.requestURI.path, exchange.requestMethod, body)
                }
            }
        } catch (error: RequestException) {
            throw error
        } catch (error: com.nathan.twitchdropsminer.android.data.local.SettingsLimitException) {
            throw RequestException(409, error.message ?: "Settings exceed the saved limits.")
        } catch (error: GamePriorityLimitException) {
            throw RequestException(409, error.message ?: "The saved game list is full.")
        } catch (_: IOException) {
            throw RequestException(
                500,
                "Local data could not be saved; check data-directory permissions and available space.",
            )
        } catch (_: SecurityException) {
            throw RequestException(
                500,
                "Local data could not be saved; check data-directory permissions.",
            )
        }
        exchange.respondJson(if (accepted) 202 else 200, "{\"ok\":true}")
    }

    private suspend fun dispatchMutation(path: String, method: String, body: JsonObject): Boolean {
        val expectedMethod = if (path == "/api/settings") "PUT" else "POST"
        if (method != expectedMethod) {
            throw RequestException(405, "Method not allowed.")
        }
        fun admitted(accepted: Boolean): Boolean {
            if (!accepted) throw RequestException(503, "The miner command queue is full. Try again shortly.")
            return true
        }
        return when (path) {
            "/api/notifications/discord/save", "/api/notifications/discord/remove", "/api/notifications/discord/test" -> {
                val notifications = discord ?: throw RequestException(503, "Discord notifications are unavailable.")
                when (path.substringAfterLast('/')) {
                    "save" -> {
                        body.onlyFields("url")
                        val url = body.requiredString("url", 300)
                        if (!DiscordNotifications.validUrl(url)) throw RequestException(400, "Enter a Discord channel webhook URL.")
                        if (notifications.status.delivery == DiscordDelivery.UNREADABLE) throw RequestException(409, "Remove the unreadable webhook before saving another.")
                        notifications.configure(url)
                        false
                    }
                    "remove" -> { body.noFields(); notifications.configure(null); false }
                    else -> {
                        body.noFields()
                        if (!notifications.status.configured) throw RequestException(409, "Save a Discord webhook first.")
                        if (!notifications.test()) throw RequestException(429, "Wait before sending another test message.")
                        true
                    }
                }
            }
            "/api/auth/cancel" -> {
                body.onlyFields("attempt")
                admitted(runtime.cancelLogin(body.requiredLong("attempt", 1L..Long.MAX_VALUE)))
            }
            "/api/auth/check" -> body.noFields().let {
                if (!runtime.checkSession()) throw RequestException(429, "Connect Twitch or wait a minute before checking again.")
                true
            }
            "/api/auth/tv/start" -> body.noFields().let { dashboardLogin?.cancel(); admitted(runtime.startTvAuthentication()) }
            "/api/auth/start" -> body.noFields().let { dashboardLogin?.cancel(); admitted(runtime.startAuthentication()) }
            "/api/auth/browser/start" -> body.noFields().let { dashboardLogin?.cancel(); admitted(runtime.startBrowserAuthentication()) }
            "/api/auth/replace" -> body.noFields().let { dashboardLogin?.cancel(); admitted(runtime.replaceAuthentication()) }
            "/api/miner/start" -> body.noFields().let { admitted(runtime.startMining()) }
            "/api/miner/stop" -> body.noFields().let { admitted(runtime.stopMining()) }
            "/api/inventory/refresh" -> body.noFields().let { admitted(runtime.refreshInventory()) }
            "/api/session/reset" -> body.noFields().let { dashboardLogin?.cancel(); runtime.resetSessionAndJoin(); false }
            "/api/logs/clear" -> body.noFields().let { logRepository.clear(); false }
            "/api/channels/find" -> body.noFields().let { runtime.findNewChannel(); true }
            "/api/channels/select" -> {
                body.onlyFields("channelId")
                runtime.selectChannel(body.requiredLong("channelId", 1L..Long.MAX_VALUE))
                true
            }

            "/api/priorities/toggle" -> {
                body.onlyFields("gameName")
                runtime.toggleGamePriority(body.requiredString("gameName", MaxNameLength))
                false
            }

            "/api/priorities/move" -> {
                body.onlyFields("gameName", "offset")
                runtime.moveGamePriority(
                    body.requiredString("gameName", MaxNameLength),
                    body.requiredInt("offset", -1..1).takeUnless { it == 0 }
                        ?: throw RequestException(400, "offset must be -1 or 1."),
                )
                false
            }

            "/api/priorities/set" -> {
                body.onlyFields("gameName", "priority")
                runtime.setGamePriority(
                    body.requiredString("gameName", MaxNameLength),
                    body.requiredInt("priority", 1..MaxPriorityNumber),
                )
                false
            }

            "/api/priorities/clear" -> body.noFields().let {
                runtime.clearGamePriority()
                false
            }

            "/api/campaigns/exclusion" -> {
                body.onlyFields("campaignIds", "excluded")
                settingsRepository.setCampaignExclusion(
                    body.requiredStringList("campaignIds", MaxCampaignIds, MaxIdentifierLength),
                    body.requiredBoolean("excluded"),
                )
                false
            }

            "/api/settings" -> {
                body.onlyFields(
                    "watchIntervalSeconds",
                    "inventoryRefreshMinutes",
                    "fallbackToOtherGames",
                    "deadlineAware",
                    "operationalAlerts",
                    "upgradeRetainedBrowser",
                    "preferFollowedChannels",
                    "debugLogging",
                    "allowedRewardTypes",
                    "excludedRewardNames",
                )
                if (body.isEmpty()) throw RequestException(400, "At least one setting is required.")
                settingsRepository.update { current ->
                    current.copy(
                        watchIntervalSeconds = body.optionalInt("watchIntervalSeconds", 20..300)
                            ?: current.watchIntervalSeconds,
                        inventoryRefreshMinutes = body.optionalInt("inventoryRefreshMinutes", 15..180)
                            ?: current.inventoryRefreshMinutes,
                        fallbackToOtherGames = body.optionalBoolean("fallbackToOtherGames")
                            ?: current.fallbackToOtherGames,
                        deadlineAware = body.optionalBoolean("deadlineAware") ?: current.deadlineAware,
                        operationalAlerts = body.optionalBoolean("operationalAlerts") ?: current.operationalAlerts,
                        upgradeRetainedBrowser = body.optionalBoolean("upgradeRetainedBrowser") ?: current.upgradeRetainedBrowser,
                        preferFollowedChannels = body.optionalBoolean("preferFollowedChannels")
                            ?: current.preferFollowedChannels,
                        allowedRewardTypes = body.optionalFilterList("allowedRewardTypes", 80)?.toSet() ?: current.allowedRewardTypes,
                        excludedRewardNames = body.optionalFilterList("excludedRewardNames", 200) ?: current.excludedRewardNames,
                        debugLogging = body.optionalBoolean("debugLogging") ?: current.debugLogging,
                    )
                }
                false
            }

            "/api/settings/auto-priority/move" -> {
                body.onlyFields("key", "offset")
                val option = AutoModePriority.fromStorageKey(body.requiredString("key", 80))
                    ?: throw RequestException(400, "Unknown Auto Mode priority key.")
                val offset = body.requiredInt("offset", -1..1).takeUnless { it == 0 }
                    ?: throw RequestException(400, "offset must be -1 or 1.")
                settingsRepository.moveAutoModePriority(option, offset)
                false
            }

            "/api/settings/reset" -> body.noFields().let {
                settingsRepository.resetSettings()
                false
            }

            else -> throw RequestException(404, "API route not found.")
        }
    }

    private fun verifyMutationRequest(exchange: HttpExchange) {
        val contentType = exchange.requestHeaders.getFirst("Content-Type")
            ?.substringBefore(';')
            ?.trim()
        if (!contentType.equals("application/json", ignoreCase = true)) {
            throw RequestException(415, "Mutations require application/json.")
        }
        requestTrust.verifyOrigin(
            exchange.requestHeaders["Origin"],
            exchange.requestHeaders["Host"],
        )
    }

    private fun streamEvents(exchange: HttpExchange) {
        if (!eventClients.tryAcquire()) {
            throw RequestException(503, "Too many event streams are already open; use state polling.")
        }
        try {
            exchange.responseHeaders.apply {
                set("Content-Type", "text/event-stream; charset=utf-8")
                set("Cache-Control", "no-cache, no-transform")
                set("Connection", "keep-alive")
            }
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.bufferedWriter(StandardCharsets.UTF_8).use { writer ->
                var lastSource: StateSource? = null
                var boundary: java.time.Instant? = null
                var previousTime = java.time.Instant.MIN
                var nextKeepAliveAt = 0L
                while (!Thread.currentThread().isInterrupted) {
                    val source = currentStateSource()
                    val now = System.nanoTime()
                    val time = java.time.Instant.now()
                    val due = time < previousTime || boundary?.let { time >= it } == true
                    previousTime = time
                    val wroteEvent = if (source != lastSource || due) {
                        boundary = source.snapshot.nextDisplayBoundary(time)
                        writer.write("event: state\n")
                        writer.write("data: ")
                        writer.write(currentState(source))
                        writer.write("\n\n")
                        lastSource = source
                        true
                    } else if (now >= nextKeepAliveAt) {
                        writer.write(": keep-alive\n\n")
                        true
                    } else {
                        false
                    }
                    if (wroteEvent) {
                        writer.flush()
                        nextKeepAliveAt = now + EventKeepAliveNanos
                    }
                    try {
                        Thread.sleep(EventStateCheckMillis)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }
            }
        } finally {
            eventClients.release()
        }
    }

    private fun currentStateSource() = StateSource(
        discord = discord?.status ?: DiscordStatus(),
        snapshot = runtime.snapshot.value,
        settings = settingsRepository.settings.value,
        logs = logRepository.entries.value,
    )

    private fun currentState(source: StateSource = currentStateSource()): String = stateJson.encode(
        discord = source.discord,
        snapshot = source.snapshot,
        settings = source.settings,
        logs = source.logs,
    )

    private fun serveStatic(exchange: HttpExchange) {
        exchange.requireMethod("GET")
        val resource = when (exchange.requestURI.path) {
            "/", "/index.html" -> "/web/index.html"
            "/app.css" -> "/web/app.css"
            "/app.js" -> "/web/app.js"
            "/theme-init.js" -> "/web/theme-init.js"
            "/favicon.svg" -> "/web/favicon.svg"
            "/login-helper.mjs" -> "/web/login-helper.mjs"
            "/browser-login.html" -> "/web/browser-login.html"
            "/browser-login.js" -> "/web/browser-login.js"
            "/browser-login.css" -> "/web/browser-login.css"
            else -> throw RequestException(404, "Static resource not found.")
        }
        val bytes = javaClass.getResourceAsStream(resource)?.use { it.readBytes() }
            ?: throw RequestException(404, "Static resource not found.")
        if (resource.endsWith("login-helper.mjs")) {
            exchange.responseHeaders.set("Content-Disposition", "attachment; filename=login-helper.mjs")
        }
        val contentType = when {
            resource.endsWith(".mjs") -> "application/octet-stream"
            resource.endsWith(".html") -> "text/html; charset=utf-8"
            resource.endsWith(".css") -> "text/css; charset=utf-8"
            resource.endsWith(".js") -> "text/javascript; charset=utf-8"
            resource.endsWith(".svg") -> "image/svg+xml; charset=utf-8"
            else -> "application/octet-stream"
        }
        exchange.responseHeaders.set("Content-Type", contentType)
        exchange.responseHeaders.set(
            "Cache-Control",
            if (resource.endsWith("favicon.svg")) "public, max-age=86400" else "no-cache",
        )
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun addSecurityHeaders(exchange: HttpExchange) {
        exchange.responseHeaders.apply {
            set("Content-Security-Policy", "default-src 'self'; img-src 'self' https: data:; style-src 'self'; script-src 'self'; connect-src 'self'; object-src 'none'; base-uri 'none'; frame-ancestors 'none'; form-action 'self'")
            set("X-Content-Type-Options", "nosniff")
            set("X-Frame-Options", "DENY")
            set("Referrer-Policy", "no-referrer")
            set("Permissions-Policy", "camera=(), microphone=(), geolocation=(), payment=()")
        }
    }
}

internal class TrustedRequestPolicy(
    trustedHosts: Set<String>,
    trustedOrigins: Set<String>,
    private val allowLanAccess: Boolean = false,
) {
    private val hosts = trustedHosts.map { value ->
        parseAuthority(value) ?: throw IllegalArgumentException("Invalid trusted Host entry.")
    }
    private val origins = trustedOrigins.map { value ->
        parseOriginPattern(value) ?: throw IllegalArgumentException("Invalid trusted origin entry.")
    }

    init {
        require(hosts.isNotEmpty()) { "At least one trusted Host is required." }
        require(origins.isNotEmpty()) { "At least one trusted origin is required." }
    }

    fun verifyHost(values: List<String>?) {
        val value = values?.singleOrNull()
            ?: throw RequestException(400, "Exactly one Host header is required.")
        val authority = parseAuthority(value)
            ?: throw RequestException(400, "Host header is invalid.")
        val trustedLanAddress = allowLanAccess && authority.host.isLanAddressLiteral()
        if (hosts.none { allowed -> allowed.matches(authority) } && !trustedLanAddress) {
            throw RequestException(403, "Host is not trusted.")
        }
    }

    fun verifyOrigin(values: List<String>?, hostValues: List<String>?) {
        val value = values?.singleOrNull()
            ?: throw RequestException(403, "A trusted Origin header is required.")
        val origin = parseOrigin(value)
            ?: throw RequestException(403, "Request origin could not be verified.")
        val requestHost = hostValues?.singleOrNull()?.let(::parseAuthority)
        val trustedLanOrigin = allowLanAccess &&
            origin.scheme == "http" &&
            origin.authority.host.isLanAddressLiteral() &&
            requestHost != null &&
            requestHost.host == origin.authority.host &&
            (requestHost.port ?: 80) == origin.authority.port
        if (origins.none { allowed -> allowed.matches(origin) } && !trustedLanOrigin) {
            throw RequestException(403, "Request origin is not trusted.")
        }
    }
}

private const val MaxJsonBodyBytes = 64 * 1024
private const val MaxNameLength = 200
private const val MaxIdentifierLength = 256
private const val MaxCampaignIds = 500
private const val MaxPriorityNumber = 500
private const val DefaultMaxSseClients = 32
private const val EventStateCheckMillis = 2_000L
private const val EventKeepAliveNanos = 15_000_000_000L

private val MutationRoutes = setOf(
    "/api/notifications/discord/save",
    "/api/notifications/discord/remove",
    "/api/notifications/discord/test",
    "/api/auth/browser/start",
    "/api/auth/cancel",
    "/api/auth/check",
    "/api/auth/tv/start",
    "/api/auth/start",
    "/api/auth/replace",
    "/api/miner/start",
    "/api/miner/stop",
    "/api/inventory/refresh",
    "/api/session/reset",
    "/api/logs/clear",
    "/api/channels/find",
    "/api/channels/select",
    "/api/priorities/toggle",
    "/api/priorities/move",
    "/api/priorities/set",
    "/api/priorities/clear",
    "/api/campaigns/exclusion",
    "/api/settings",
    "/api/settings/auto-priority/move",
    "/api/settings/reset",
)

private data class StateSource(
    val discord: DiscordStatus,
    val snapshot: RuntimeSnapshot,
    val settings: AppSettings,
    val logs: List<LocalLogEntry>,
)

private data class Authority(val host: String, val port: Int?) {
    fun matches(candidate: Authority): Boolean =
        host == candidate.host && (port == null || port == candidate.port)
}

private data class OriginPattern(
    val scheme: String,
    val authority: Authority,
    val anyPort: Boolean,
) {
    fun matches(candidate: OriginPattern): Boolean =
        scheme == candidate.scheme &&
            authority.host == candidate.authority.host &&
            (anyPort || authority.port == candidate.authority.port)
}

private fun parseAuthority(raw: String): Authority? {
    val value = raw.trim()
    if (value.isEmpty() || value.any(Char::isWhitespace) || value.any { it in "/?#@,\\" }) return null
    val uri = runCatching { URI("http://$value") }.getOrNull() ?: return null
    val host = uri.host?.lowercase(Locale.ROOT)?.trim('[', ']') ?: return null
    if (host.isEmpty() || uri.rawUserInfo != null || uri.rawPath.orEmpty().isNotEmpty()) return null
    return Authority(host, uri.port.takeIf { it >= 0 })
}

private fun String.isLanAddressLiteral(): Boolean {
    val ipv4 = split('.').takeIf { segments ->
        segments.size == 4 && segments.all { segment ->
            segment.isNotEmpty() && segment.all(Char::isDigit)
        }
    }?.map { segment -> segment.toIntOrNull() ?: return false }
    if (ipv4 != null && ipv4.all { it in 0..255 }) {
        return ipv4[0] == 10 ||
            (ipv4[0] == 172 && ipv4[1] in 16..31) ||
            (ipv4[0] == 192 && ipv4[1] == 168) ||
            (ipv4[0] == 169 && ipv4[1] == 254)
    }
    if (':' !in this) return false
    val address = runCatching { InetAddress.getByName(this) }.getOrNull()
    if (address !is Inet6Address) return false
    val bytes = address.address
    val first = bytes[0].toInt() and 0xff
    val second = bytes[1].toInt() and 0xff
    return (first and 0xfe) == 0xfc || (first == 0xfe && (second and 0xc0) == 0x80)
}

private fun parseOriginPattern(raw: String): OriginPattern? {
    val trimmed = raw.trim()
    val wildcard = trimmed.endsWith(":*")
    val parseable = if (wildcard) trimmed.dropLast(1) + "1" else trimmed
    val parsed = parseOrigin(parseable) ?: return null
    return parsed.copy(anyPort = wildcard)
}

private fun parseOrigin(raw: String): OriginPattern? {
    val uri = runCatching { URI(raw.trim()) }.getOrNull() ?: return null
    val scheme = uri.scheme?.lowercase(Locale.ROOT)?.takeIf { it == "http" || it == "https" }
        ?: return null
    if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) return null
    if (uri.rawPath.orEmpty() !in setOf("", "/")) return null
    val host = uri.host?.lowercase(Locale.ROOT)?.trim('[', ']') ?: return null
    val port = uri.port.takeIf { it >= 0 } ?: if (scheme == "https") 443 else 80
    return OriginPattern(scheme, Authority(host, port), anyPort = false)
}

private fun HttpExchange.requireGetAndRespond(body: String) {
    requireMethod("GET")
    respondJson(200, body)
}

private fun HttpExchange.requireMethod(vararg allowed: String) {
    if (requestMethod !in allowed) throw RequestException(405, "Method not allowed.")
}

private fun HttpExchange.readJsonBody(): JsonObject {
    requestHeaders.getFirst("Content-Length")?.toLongOrNull()?.let { declared ->
        if (declared > MaxJsonBodyBytes) throw RequestException(413, "Request body is too large.")
    }
    val bytes = requestBody.readNBytes(MaxJsonBodyBytes + 1)
    if (bytes.size > MaxJsonBodyBytes) throw RequestException(413, "Request body is too large.")
    if (bytes.isEmpty()) throw RequestException(400, "Request body must be a JSON object.")
    return runCatching {
        Json.parseToJsonElement(bytes.toString(StandardCharsets.UTF_8)) as JsonObject
    }.getOrElse { throw RequestException(400, "Request body must be a JSON object.") }
}

private fun HttpExchange.respondJson(status: Int, body: String) {
    val bytes = body.toByteArray(StandardCharsets.UTF_8)
    responseHeaders.set("Content-Type", "application/json; charset=utf-8")
    responseHeaders.set("Cache-Control", "no-store")
    sendResponseHeaders(status, bytes.size.toLong())
    responseBody.use { it.write(bytes) }
}

private fun HttpExchange.respondError(status: Int, message: String) {
    // Rejected requests can still have unread bodies; do not reuse that connection.
    responseHeaders.set("Connection", "close")
    val body = buildJsonObject { put("error", message) }.toString()
    runCatching { respondJson(status, body) }.onFailure { close() }
}

private fun JsonObject.noFields() = onlyFields()

private fun JsonObject.onlyFields(vararg allowed: String) {
    if (keys.any { it !in allowed }) throw RequestException(400, "Unknown request field.")
}

private fun JsonObject.requiredString(key: String, maxLength: Int): String {
    val primitive = this[key] as? JsonPrimitive
        ?: throw RequestException(400, "$key must be a JSON string.")
    if (!primitive.isString) throw RequestException(400, "$key must be a JSON string.")
    val value = primitive.content.trim()
    if (value.isEmpty()) throw RequestException(400, "$key must not be blank.")
    if (value.length > maxLength) throw RequestException(400, "$key is too long.")
    return value
}

private fun JsonObject.requiredInt(key: String, range: IntRange): Int =
    optionalInt(key, range) ?: throw RequestException(400, "$key must be an integer.")

private fun JsonObject.requiredLong(key: String, range: LongRange): Long {
    val primitive = this[key] as? JsonPrimitive
        ?: throw RequestException(400, "$key must be an integer.")
    if (primitive.isString) throw RequestException(400, "$key must be an integer.")
    val value = primitive.contentOrNull?.toLongOrNull()
        ?: throw RequestException(400, "$key must be an integer.")
    if (value !in range) throw RequestException(400, "$key is outside the allowed range.")
    return value
}

private fun JsonObject.requiredBoolean(key: String): Boolean =
    optionalBoolean(key) ?: throw RequestException(400, "$key must be a boolean.")

private fun JsonObject.requiredStringList(
    key: String,
    maxItems: Int,
    maxItemLength: Int,
): List<String> {
    val array = this[key] as? JsonArray
        ?: throw RequestException(400, "$key must be an array of strings.")
    if (array.isEmpty()) throw RequestException(400, "$key must contain at least one value.")
    if (array.size > maxItems) throw RequestException(400, "$key contains too many values.")
    return array.mapIndexed { index, element ->
        val primitive = element as? JsonPrimitive
            ?: throw RequestException(400, "$key[$index] must be a JSON string.")
        if (!primitive.isString) throw RequestException(400, "$key[$index] must be a JSON string.")
        primitive.content.trim().also { value ->
            if (value.isEmpty()) throw RequestException(400, "$key[$index] must not be blank.")
            if (value.length > maxItemLength) throw RequestException(400, "$key[$index] is too long.")
        }
    }.distinctBy(String::lowercase)
}

private fun JsonObject.optionalFilterList(key: String, length: Int): List<String>? {
    if (!containsKey(key)) return null
    if (this[key] is JsonArray && (this[key] as JsonArray).isEmpty()) return emptyList()
    return requiredStringList(key, 100, length)
}

private fun JsonObject.optionalInt(key: String, range: IntRange): Int? {
    val element = this[key] ?: return null
    val primitive = element as? JsonPrimitive
        ?: throw RequestException(400, "$key must be an integer.")
    if (primitive.isString) throw RequestException(400, "$key must be an integer.")
    val value = primitive.intOrNull ?: throw RequestException(400, "$key must be an integer.")
    if (value !in range) throw RequestException(400, "$key is outside the allowed range.")
    return value
}

private fun JsonObject.optionalBoolean(key: String): Boolean? {
    val element = this[key] ?: return null
    val primitive = element as? JsonPrimitive
        ?: throw RequestException(400, "$key must be a boolean.")
    if (primitive.isString) throw RequestException(400, "$key must be a boolean.")
    return primitive.booleanOrNull ?: throw RequestException(400, "$key must be a boolean.")
}

private class RequestException(val status: Int, message: String) : IllegalArgumentException(message)
