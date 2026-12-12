package app.twitchdockdrops

import com.nathan.twitchdropsminer.android.data.local.LogRepository
import com.nathan.twitchdropsminer.android.data.local.SecureSessionStore
import com.nathan.twitchdropsminer.android.data.local.SettingsRepository
import com.nathan.twitchdropsminer.android.data.network.JvmNetworkStatusProvider
import com.nathan.twitchdropsminer.android.data.twitch.TwitchApiClient
import com.nathan.twitchdropsminer.android.data.twitch.TwitchCategorySearch
import com.nathan.twitchdropsminer.android.runtime.LocalMinerRuntime
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import okhttp3.OkHttpClient

fun main() {
    val environment = AppEnvironment.fromEnvironment()
    Files.createDirectories(environment.dataDirectory)

    val settingsRepository = SettingsRepository(environment.dataDirectory)
    val sessionStore = SecureSessionStore(environment.dataDirectory, environment.sessionKey)
    val discord = DiscordNotifications(sessionStore)
    val logRepository = LogRepository(environment.dataDirectory)
    val httpClient = OkHttpClient.Builder()
        .callTimeout(Duration.ofMinutes(2))
        .connectTimeout(Duration.ofSeconds(15))
        .readTimeout(Duration.ofSeconds(30))
        .writeTimeout(Duration.ofSeconds(30))
        .build()
    val networkStatusProvider = JvmNetworkStatusProvider()
    val browserRenewal = if (environment.dashboardLogin) BrowserRenewalClient() else null
    val runtime = LocalMinerRuntime(
        settingsRepository = settingsRepository,
        secureSessionStore = sessionStore,
        logRepository = logRepository,
        twitchApiClient = TwitchApiClient(httpClient),
        twitchEvents = com.nathan.twitchdropsminer.android.data.twitch.TwitchEvents(httpClient),
        tvAuthenticationApi = TwitchApiClient(httpClient, deviceClientId = com.nathan.twitchdropsminer.android.data.twitch.TwitchTvClientId),
        networkStatusProvider = networkStatusProvider,
        browserRenewal = browserRenewal?.let { client -> { context, userId -> client.renew(context, userId, settingsRepository.settings.value.upgradeRetainedBrowser) } },
        browserLeaseRevoke = browserRenewal?.let { client -> { lease -> client.revoke(lease) } },
        onDropClaimed = discord::claimed,
    )

    runBlocking {
        logRepository.load()
        settingsRepository.loadStatus.diagnostic?.let { logRepository.append("WARN", it) }
        runtime.bootstrap()
        sessionStore.loadStatus.diagnostic?.let { logRepository.append("WARN", it) }
        logRepository.append("INFO", "Twitch Dock Drops host started")
    }

    val dashboardLogin = if (environment.dashboardLogin) DashboardLogin(runtime) else null
    val webServer = WebServer(
        discord = discord,
        dashboardLogin = dashboardLogin,
        categorySearch = TwitchCategorySearch(httpClient),
        port = environment.port,
        listenHost = environment.listenHost,
        allowLanAccess = environment.allowLanAccess,
        trustedHosts = environment.trustedHosts,
        trustedOrigins = environment.trustedOrigins,
        runtime = runtime,
        settingsRepository = settingsRepository,
        logRepository = logRepository,
    )
    val alerts = CoroutineScope(Dispatchers.Default).launch {
        while (isActive) {
            discord.observe(runtime.snapshot.value, settingsRepository.settings.value.operationalAlerts)
            delay(15_000)
        }
    }
    webServer.start()
    println("Twitch Dock Drops ${environment.listenHost}:${environment.port} ready")

    Runtime.getRuntime().addShutdownHook(
        Thread {
            alerts.cancel()
            dashboardLogin?.close()
            runBlocking { runtime.stopMiningAndJoin(shutdown = true) }
            browserRenewal?.close()
            webServer.close()
            discord.close()
            networkStatusProvider.close()
            httpClient.connectionPool.evictAll()
            httpClient.dispatcher.executorService.shutdown()
        },
    )

    CountDownLatch(1).await()
}
