package app.twitchdockdrops

import com.nathan.twitchdropsminer.android.data.model.BrowserSessionContext
import com.nathan.twitchdropsminer.android.data.model.LoginState
import com.nathan.twitchdropsminer.android.runtime.LocalMinerRuntime
import java.io.IOException
import java.time.Duration
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

/** Optional, loopback-only browser companion. Owns authentication transport, never mining. */
class DashboardLogin(private val runtime: LocalMinerRuntime, private val port: Int = 8091) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lifecycle = Mutex()
    private val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .callTimeout(Duration.ofSeconds(5)).build()
    private var job: Job? = null
    private var managedTicket: String? = null
    @Volatile private var closing = false
    @Volatile private var status = View("", "idle", "")
    private data class View(val id: String, val state: String, val error: String, val approval: Long? = null, val deadline: Long? = null)

    fun view(): JsonObject = status.let { view -> buildJsonObject {
        put("id", view.id); put("state", view.state); put("error", view.error)
        if (view.approval == null && view.state in setOf("starting", "interactive", "capturing")) view.deadline?.let {
            put("remainingSeconds", ((it - System.currentTimeMillis()) / 1000).coerceIn(0, 960))
        }
        view.approval?.let { generation ->
            put("mode", "activation")
            val account = runtime.tvApprovalAccount(generation)
            if (view.state in setOf("interactive", "starting") && account?.oauthCode != null) {
                put("userCode", account.oauthCode)
                account.expiresAt?.let { put("codeExpiresAt", it.toString()) }
                view.deadline?.let { put("remainingSeconds", ((it - System.currentTimeMillis()) / 1000).coerceIn(0, 480)) }
            } else if (view.state == "capturing") {
                account?.verificationExpiresAt?.let { put("verificationExpiresAt", it.toString()) }
            }
        }
    } }

    @Synchronized fun start(ticket: String) {
        job?.cancel()
        val id = UUID.randomUUID().toString()
        managedTicket = ticket
        status = View(id, "starting", "")
        job = scope.launch {
            lifecycle.withLock {
                var accepted = false
                try {
                    runtime.browserLoginStatus(ticket) // A superseded start must not open a browser.
                    request("start", buildJsonObject { put("id", id) })
                    var submitted = 0
                    var acknowledgmentFailures = 0
                    while (isActive) {
                        val admission = runtime.browserLoginStatus(ticket)
                        if (admission == "failed") throw LoginFailure("Twitch rejected account or Drops verification. Retry dashboard sign-in, or use the desktop helper. Saved credentials were preserved.")
                        val response = workerStatus()
                        check(response["id"]?.jsonPrimitive?.content == id) { "Browser login was replaced." }
                        val state = response["state"]?.jsonPrimitive?.content
                        when (state) {
                            "interactive", "starting", "capturing", "ready" -> publish(id, state, deadline =
                                minOf(response["deadline"]?.jsonPrimitive?.longOrNull ?: Long.MAX_VALUE,
                                    runtime.browserLoginDeadline(ticket).toEpochMilli()))
                            "failed" -> throw LoginFailure(browserFailureMessage(response["error"]?.jsonPrimitive?.content))
                            else -> error("Unexpected browser state")
                        }
                        val sequence = response["sequence"]?.jsonPrimitive?.intOrNull ?: 0
                        if (sequence > submitted) {
                            val context = BrowserSessionContext.parse(response["context"] as? JsonObject ?: error("Missing context"))
                            context.requireFresh()
                            runtime.submitBrowserSession(ticket, context)
                            submitted = sequence
                        }
                        if (submitted > 0 && sequence == submitted && runtime.browserLoginStatus(ticket) == "ready") {
                            // Release preserves a retained browser if its acknowledgment reply was lost.
                            accepted = true
                            if (state == "capturing") {
                                try { request("accepted", buildJsonObject { put("id", id); put("sequence", submitted) }) }
                                catch (error: IOException) {
                                    if (++acknowledgmentFailures >= 3) throw error
                                    delay(750)
                                    continue
                                }
                            } else check(state == "ready")
                            publish(id, "ready")
                            // Runtime owns both seed and retained-browser renewal, independently of the viewer.
                            return@withLock
                        }
                        delay(if (state == "ready") 5_000 else 750)
                    }
                } catch (error: CancellationException) { throw error }
                catch (error: LoginFailure) { publish(id, "failed", error.message.orEmpty()) }
                catch (_: Throwable) {
                    publish(id, "failed", "Dashboard browser or Twitch verification failed. Retry sign-in, or use the desktop helper. Check that the browser service is running.")
                } finally {
                    withContext(NonCancellable) {
                        runCatching { request(if (accepted) "release" else "cancel", buildJsonObject { put("id", id) }) }
                        if (!accepted && !closing) runtime.endManagedBrowserLogin(ticket)
                    }
                }
            }
        }
    }

    @Synchronized fun startActivation() {
        val generation = runtime.pendingTvApproval()
        if (status.approval == generation && status.state in setOf("starting", "interactive")) return
        job?.cancel()
        managedTicket = null
        val id = UUID.randomUUID().toString()
        status = View(id, "starting", "", generation)
        job = scope.launch {
            lifecycle.withLock {
                val owner = buildJsonObject { put("id", id) }
                try {
                    check(runtime.pendingTvApproval() == generation)
                    request("activate", owner)
                    while (isActive) {
                        val account = runtime.tvApprovalAccount(generation)
                        when {
                            account?.state == LoginState.Verifying -> publish(id, "capturing")
                            account?.isAuthenticated == true -> { publish(id, "ready"); break }
                            account?.oauthCode == null -> throw LoginFailure("This sign-in code has closed. Return to the dashboard for a new code.")
                            else -> {
                                val response = workerStatus()
                                check(response["id"]?.jsonPrimitive?.content == id)
                                when (response["state"]?.jsonPrimitive?.content) {
                                    "starting", "interactive" -> {
                                        val deadline = (response["deadline"] as? JsonPrimitive)?.takeUnless { it.isString }
                                            ?.longOrNull?.takeIf { it in 1..(System.currentTimeMillis() + 480_000) }
                                        publish(id, response.getValue("state").jsonPrimitive.content, deadline = deadline)
                                    }
                                    else -> throw LoginFailure("The approval browser closed. You can still enter a valid code on twitch.tv/activate.")
                                }
                            }
                        }
                        delay(500)
                    }
                } catch (error: CancellationException) { throw error }
                catch (error: LoginFailure) { publish(id, "failed", error.message.orEmpty()) }
                catch (_: Exception) { publish(id, "failed", "The approval browser is unavailable. Open twitch.tv/activate on another device.") }
                finally { withContext(NonCancellable) { runCatching { request("cancel", owner) } } }
            }
        }
    }

    private class LoginFailure(message: String) : RuntimeException(message)

    companion object {
        internal fun browserFailureMessage(code: String?): String = when (code) {
            "login_timeout" -> "Twitch sign-in timed out. Start again and finish Twitch verification within eight minutes."
            "capture_failed" -> "The signed-in browser did not return verified Drops access. Complete Twitch verification before Finish sign-in, or try the desktop helper."
            "seed_failed" -> "Drops access was captured, but the browser could not prepare a renewal seed. Retry sign-in or use the desktop helper. Saved credentials were preserved."
            "issuance_failed" -> "Drops access was captured, but the separate renewal browser could not obtain fresh Twitch proof. Retry sign-in or use the desktop helper. Saved credentials were preserved."
            "sdk_timeout" -> "Twitch's renewal SDK did not become ready in time. Check the browser container's access to k.twitchcdn.net, then retry or use the desktop helper. Saved credentials were preserved."
            "sdk_script" -> "Twitch's renewal SDK could not load or initialize. Check browser-container DNS or filtering for k.twitchcdn.net, then retry or use the desktop helper. Saved credentials were preserved."
            "sdk_fetch" -> "The renewal browser could not complete Twitch's integrity request. Check its connection to gql.twitch.tv, then retry or use the desktop helper. Saved credentials were preserved."
            "sdk_rejected" -> "Twitch did not return a successful integrity response to the renewal browser. Retry or use the desktop helper. Saved credentials were preserved."
            "sdk_cookie" -> "Twitch's renewal SDK did not leave a usable renewal cookie. Retry or use the desktop helper. Saved credentials were preserved."
            "sdk_proof" -> "Twitch's renewal proof was stale or could not be verified. Retry or use the desktop helper. Saved credentials were preserved."
            "acceptance_timeout" -> "Browser proof was captured, but server verification did not finish in time. Check the dashboard connection status before restarting sign-in."
            else -> "The login browser stopped. Check the browser container and retry sign-in."
        }
    }

    @Synchronized private fun publish(id: String, state: String, error: String = "", deadline: Long? = null) {
        if (status.id == id) status = status.copy(state = state, error = error, deadline = deadline)
    }

    @Synchronized fun cancel() {
        managedTicket = null
        status = View("", "idle", "")
        job?.cancel(); job = null
    }

    suspend fun cancelView(id: String) {
        val ticket = synchronized(this) {
            require(id.isNotEmpty() && status.id == id) { "Login view expired." }
            managedTicket.also { cancel() }
        }
        ticket?.let { runtime.endManagedBrowserLogin(it) }
    }

    private fun interactive(view: View): Boolean = view.state == "interactive" &&
        (view.deadline == null || view.deadline > System.currentTimeMillis()) &&
        (view.approval == null || runtime.tvApprovalAccount(view.approval)?.oauthCode != null)

    fun command(action: String, body: JsonObject) {
        val current = status
        require(body["id"]?.jsonPrimitive?.content == current.id && current.id.isNotEmpty()) { "Login view expired. Open it again." }
        require(interactive(current) && (action != "finish" || current.approval == null)) { "The login browser is not accepting input." }
        request(action, body)
    }

    fun frame(id: String): String {
        val current = status
        require(id == current.id && interactive(current)) { "Login view expired." }
        val response = request("frame")
        require(response["id"]?.jsonPrimitive?.content == id && status.id == id && interactive(status)) { "Login view expired." }
        val data = response["image"]?.jsonPrimitive?.content ?: error("Missing frame")
        require(data.length <= 2_000_000 && data.matches(Regex("[A-Za-z0-9+/=]+")))
        return data
    }

    private suspend fun workerStatus(): JsonObject {
        var failures = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            try { return request("status") }
            catch (error: IOException) {
                if (++failures >= 4) throw error
                delay(250L * failures)
            }
        }
    }

    private fun request(action: String, body: JsonObject? = null): JsonObject {
        val request = Request.Builder().url("http://127.0.0.1:$port/$action")
            .header("X-DockDrops-Internal", "1")
        if (body != null) request.post(body.toString().toRequestBody("application/json".toMediaType()))
        return http.newCall(request.build()).execute().use { response ->
            if (response.code == 429 || response.code >= 500) throw IOException("Browser service temporarily unavailable.")
            check(response.isSuccessful) { "Browser service unavailable" }
            val bytes = response.body?.byteStream()?.use { it.readNBytes(2_100_001) } ?: error("Missing browser response")
            require(bytes.size <= 2_100_000)
            Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)) as? JsonObject ?: error("Invalid browser response")
        }
    }

    override fun close() {
        closing = true
        cancel()
        runBlocking { withTimeoutOrNull(6_000) { scope.coroutineContext[Job]?.cancelAndJoin() } }
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }
}
