package com.nathan.twitchdropsminer.android.runtime

import com.nathan.twitchdropsminer.android.data.local.*
import com.nathan.twitchdropsminer.android.data.model.*
import com.nathan.twitchdropsminer.android.data.network.NetworkStatusProvider
import com.nathan.twitchdropsminer.android.data.twitch.*
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.io.TempDir

/** Each runtime test owns disposable stores and explicit synthetic network responses. */
abstract class RuntimeFixture {
    @TempDir lateinit var directory: Path

    protected fun client(server: MockWebServer) = TwitchApiClient(OkHttpClient(),
        gqlEndpoint = server.url("/gql").toString(), twitchWebBaseUrl = server.url("/").toString(),
        oauthBaseUrl = server.url("/").toString())

    protected fun MockWebServer.reply(body: String) = enqueue(MockResponse().setBody(body))
    protected fun MockWebServer.inventory(campaigns: String) {
        reply("""{"data":{"currentUser":{"inventory":{"dropCampaignsInProgress":[$campaigns],"gameEventDrops":[]}}}}""")
        reply("""{"data":{"currentUser":{"dropCampaigns":[]}}}""")
    }
    protected fun item(link: String, drops: String) = """{"id":"game","name":"Game","status":"ACTIVE","game":{"name":"Game"},"self":{"isAccountConnected":$link},"timeBasedDrops":[$drops]}"""
    protected fun reward(id: String, claimed: Boolean, instance: String, extra: String = "") =
        """{"id":"$id","name":"Reward","requiredMinutesWatched":60,"self":{"isClaimed":$claimed,"currentMinutesWatched":60,"dropInstanceID":$instance}$extra}"""

    protected fun readyCampaign(): Campaign {
        val base = watchCampaign("game", "Game")
        val d = base.drops.single().copy(currentMinutes = 60, canClaim = true, claimId = "instance", claimEvidenceKnown = true,
            rewards = listOf(DropReward("Skin", "DIRECT_ENTITLEMENT")))
        return base.copy(drops = listOf(d))
    }

    protected fun retainedContext(renewed: Boolean = false): BrowserSessionContext = BrowserSessionContext.parse(
        kotlinx.serialization.json.JsonObject(renewableContext(renewed).toJson() - "sdk_cookie" +
            ("browser_lease" to kotlinx.serialization.json.JsonPrimitive("12345678-1234-1234-1234-123456789abc"))))
    protected fun renewableContext(renewed: Boolean = false): BrowserSessionContext {
        val time = Instant.now().epochSecond
        return BrowserSessionContext.parse(kotlinx.serialization.json.Json.parseToJsonElement("""{
          "version":1,"captured_at":${if (renewed) time else time-3600},"expires_at":${if (renewed) time+3600 else time-1},
          "user_agent":"Chrome/Test","headers":{"client-id":"kimne78kx3ncx6brgo4mv6wki5h1ko",
          "authorization":"OAuth test-token","client-integrity":"${if (renewed) "new-proof" else "old-proof"}","x-device-id":"device"},
          "sdk_cookie":{"value":"${if (renewed) "rotated-sdk" else "initial-sdk"}","expires_at":${if (renewed) time+86400 else time+3600}}}
        """) as kotlinx.serialization.json.JsonObject)
    }
    protected fun runtime(
        store: SecureSessionStore,
        api: TwitchApi,
        settings: SettingsRepository = SettingsRepository(directory),
        claimFailureCooldown: Duration = DefaultClaimFailureCooldown,
        higherPriorityCheckInterval: Duration = Duration.ofMinutes(2),
        channelStatusCheckInterval: Duration = Duration.ofMinutes(3),
        clock: () -> Instant = Instant::now,
        browserRenewal: (suspend (BrowserSessionContext, String) -> BrowserSessionContext)? = null,
        browserLeaseRevoke: (suspend (String) -> Unit)? = null,
        tvAuthenticationApi: TwitchApi? = null,
        twitchEvents: TwitchEvents? = null,
        retryDelay: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
        onClaimed: (Campaign, CampaignDrop) -> Unit = { _, _ -> },
    ) = LocalMinerRuntime(
        settingsRepository = settings,
        secureSessionStore = store,
        logRepository = LogRepository(directory),
        twitchApiClient = api,
        networkStatusProvider = ReviewOnline,
        claimFailureCooldown = claimFailureCooldown,
        higherPriorityCheckInterval = higherPriorityCheckInterval,
        channelStatusCheckInterval = channelStatusCheckInterval,
        clock = clock,
        browserRenewal = browserRenewal,
        browserRenewalMinimumDelay = Duration.ofMillis(10),
        browserLeaseRevoke = browserLeaseRevoke,
        tvAuthenticationApi = tvAuthenticationApi,
        twitchEvents = twitchEvents,
        retryDelay = retryDelay,
        onDropClaimed = onClaimed,
    )

    protected fun sessionStore(): SecureSessionStore {
        val key = Base64.getEncoder().encodeToString(ByteArray(32) { index -> index.toByte() })
        return SecureSessionStore(directory, key)
    }

    protected fun storedSession() = StoredTwitchSession(
        accessToken = "test-token",
        userId = "12345",
        deviceId = "device-1",
        savedAt = Instant.parse("2026-08-12T00:00:00Z"),
    )

    protected fun watchCampaign(id: String, gameName: String) = Campaign(
        id = id,
        name = id,
        gameName = gameName,
        linked = true,
        active = true,
        drops = listOf(
            CampaignDrop(
                id = "$id-drop",
                name = "$id drop",
                currentMinutes = 0,
                requiredMinutes = 60,
                progress = 0f,
                isClaimed = false,
                canClaim = false,
                rewards = emptyList(),
            ),
        ),
        totalDrops = 1,
    )

    protected fun testChannel(
        id: Long,
        login: String,
        broadcastId: String,
        viewers: Int,
    ) = Channel(
        id = id,
        name = login,
        login = login,
        game = "Status Game",
        viewers = viewers,
        online = true,
        dropsEnabled = true,
        broadcastId = broadcastId,
        gameId = "game-id",
        title = "Live stream",
    )
}

private object ReviewOnline : NetworkStatusProvider {
    override val isOnline: StateFlow<Boolean> = MutableStateFlow(true)
}

internal class ReviewFixtureApi : TwitchApi {
    override suspend fun requestDeviceCode(deviceId: String): DeviceAuthorization = unused()
    override suspend fun pollDeviceToken(deviceCode: String, deviceId: String): DeviceTokenPollResult = unused()
    override suspend fun validateAccessToken(accessToken: String): ValidatedToken =
        ValidatedToken("stale-user", "client")

    override suspend fun validateSession(session: StoredTwitchSession) =
        ValidatedToken(session.userId, session.capabilities.oauthClientId)

    override suspend fun fetchCampaigns(session: StoredTwitchSession): List<Campaign> = unused()
    override suspend fun fetchEligibleChannels(session: StoredTwitchSession, campaign: Campaign, limit: Int, followedChannels: List<Channel>): List<Channel> = unused()
    override suspend fun fetchChannel(session: StoredTwitchSession, login: String, expectedGame: String?): Channel = unused()
    override suspend fun sendWatchMinute(session: StoredTwitchSession, channel: Channel): Boolean = unused()
    override suspend fun currentDrop(session: StoredTwitchSession, channelId: Long): CurrentDropProgress? = unused()
    override suspend fun claimDrop(session: StoredTwitchSession, dropInstanceId: String): DropClaimResult = unused()
    override fun newDeviceId(): String = "new-device"

    private fun <T> unused(): T = error("Unexpected Twitch API call")
}
