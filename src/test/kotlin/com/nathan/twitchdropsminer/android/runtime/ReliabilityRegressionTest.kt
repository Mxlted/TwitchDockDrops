package com.nathan.twitchdropsminer.android.runtime

import com.nathan.twitchdropsminer.android.data.local.LogRepository
import com.nathan.twitchdropsminer.android.data.local.SecureSessionStore
import com.nathan.twitchdropsminer.android.data.local.SessionRecord
import com.nathan.twitchdropsminer.android.data.local.SettingsRepository
import com.nathan.twitchdropsminer.android.data.model.Campaign
import com.nathan.twitchdropsminer.android.data.model.CampaignDrop
import com.nathan.twitchdropsminer.android.data.model.Channel
import com.nathan.twitchdropsminer.android.data.model.DropReward
import com.nathan.twitchdropsminer.android.data.model.RuntimePhase
import com.nathan.twitchdropsminer.android.data.model.StoredTwitchSession
import com.nathan.twitchdropsminer.android.data.model.BrowserSessionContext
import com.nathan.twitchdropsminer.android.data.model.capabilities
import com.nathan.twitchdropsminer.android.data.network.NetworkStatusProvider
import com.nathan.twitchdropsminer.android.data.twitch.CurrentDropProgress
import com.nathan.twitchdropsminer.android.data.twitch.CampaignInventory
import com.nathan.twitchdropsminer.android.data.twitch.DeviceAuthorization
import com.nathan.twitchdropsminer.android.data.twitch.DeviceAuthorizationException
import com.nathan.twitchdropsminer.android.data.twitch.DeviceTokenPollResult
import com.nathan.twitchdropsminer.android.data.twitch.DropClaimResult
import com.nathan.twitchdropsminer.android.data.twitch.DropClaimOutcome
import com.nathan.twitchdropsminer.android.data.twitch.TwitchApi
import com.nathan.twitchdropsminer.android.data.twitch.TwitchApiException
import com.nathan.twitchdropsminer.android.data.twitch.ValidatedToken
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.io.TempDir

import com.nathan.twitchdropsminer.android.data.twitch.TwitchTvClientId
import com.nathan.twitchdropsminer.android.data.twitch.TwitchApiClient
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.MockResponse
import okhttp3.OkHttpClient
class ReliabilityRegressionTest {
    @TempDir lateinit var directory: Path

    @Test fun claimPostCountOnRetryableResponse() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0"))
            server.enqueue(MockResponse().setBody("""{"data":{"claimDropRewards":{"status":"DROP_INSTANCE_ALREADY_CLAIMED"}}}"""))
            val client = TwitchApiClient(OkHttpClient(), gqlEndpoint = server.url("/gql").toString())
            val result = runCatching { client.claimDrop(storedSession(), "synthetic-instance") }
            assertTrue(result.isFailure)
            assertEquals(1, server.requestCount)
            assertEquals("POST", server.takeRequest().method)
        }
    }

    @Test fun throttlingStopsFurtherGraphQlRequests() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "600"))
            server.enqueue(MockResponse().setResponseCode(500))
            val client = TwitchApiClient(OkHttpClient(), gqlEndpoint = server.url("/gql").toString())
            repeat(2) {
                val failure = kotlin.test.assertFailsWith<TwitchApiException> { client.fetchCampaignInventory(storedSession()) }
                assertEquals(429, failure.httpStatus)
                assertTrue(requireNotNull(failure.retryAfterSeconds) >= 599)
            }
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun temporaryVerificationFailureKeepsTheIssuedProof() = runBlocking {
        val store = sessionStore()
        store.saveTwitchSession(storedSession().copy(browserContext = renewableContext()))
        val issuances = AtomicInteger()
        val checks = AtomicInteger()
        val api = object : TwitchApi by ReviewFixtureApi() {
            override suspend fun validateBrowserContext(context: BrowserSessionContext): StoredTwitchSession {
                if (checks.incrementAndGet() == 1) throw java.io.IOException("synthetic-private-detail")
                return storedSession().copy(browserContext = context)
            }
            override suspend fun fetchCampaignInventory(session: StoredTwitchSession) = CampaignInventory(emptyList())
        }
        val runtime = runtime(store, api, browserRenewal = { _, _ -> issuances.incrementAndGet(); renewableContext(true) })
        try {
            runtime.bootstrap()
            val waiting = withTimeout(3000) { runtime.snapshot.first { it.account.browserRetryAt != null } }
            assertFalse(waiting.error.orEmpty().contains("synthetic-private-detail"))
            withTimeout(21000) { runtime.snapshot.first { it.health.renewedAt != null } }
            assertEquals(1, issuances.get())
            assertEquals(2, checks.get())
            assertEquals("rotated-sdk", sessionStore().twitchSession()?.browserContext?.sdkCookie?.value)
        } finally { runtime.stopMiningAndJoin(shutdown = true) }
    }

    @Test fun omittedCollectionsCannotEraseInventory() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val client = TwitchApiClient(OkHttpClient(), gqlEndpoint = server.url("/gql").toString())
            for (malformed in listOf("""{"data":{"currentUser":null}}""", """{"data":{"currentUser":{"inventory":{"dropCampaignsInProgress":{}},"dropCampaigns":false}}}""")) {
                server.enqueue(MockResponse().setBody(malformed))
                kotlin.test.assertFailsWith<TwitchApiException> {
                    client.fetchCampaignInventory(storedSession().copy(browserContext = renewableContext(true)))
                }
            }
        }
    }

    @Test fun errorPayloadNeverReachesHistory() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setBody("""{"data":{"errors":[{"message":"synthetic-marker","detail":"fictional-user-data"}]}}"""))
            val client = TwitchApiClient(OkHttpClient(), gqlEndpoint = server.url("/gql").toString())
            val result = client.claimDrop(storedSession(), "synthetic-instance")
            assertFalse(result.message!!.contains("fictional-user-data"))
            val snap = com.nathan.twitchdropsminer.android.data.model.RuntimeSnapshot(error=result.message)
            val wire = app.twitchdockdrops.StateJson().encode(snap,com.nathan.twitchdropsminer.android.data.model.AppSettings(),emptyList())
            assertFalse(wire.contains("fictional-user-data"))
            server.enqueue(MockResponse().setBody("""{"data":{"claimDropRewards":{"status":"synthetic-unknown-status"}}}"""))
            val unfamiliar = client.claimDrop(storedSession(), "synthetic-instance")
            assertEquals(DropClaimOutcome.Failed, unfamiliar.outcome)
            assertNull(unfamiliar.twitchStatus)
            assertFalse(unfamiliar.message.orEmpty().contains("synthetic-unknown-status"))
        }
    }

    @Test fun restoredStoppedWithCachedUsernameValidatesOnce() = runBlocking {
        val store = sessionStore().also { it.saveTwitchSession(storedSession().copy(username="example",browserContext=renewableContext(true))) }
        val calls = AtomicInteger()
        val api = object : TwitchApi by ReviewFixtureApi() {
            override suspend fun validateSession(session: StoredTwitchSession): ValidatedToken {
                calls.incrementAndGet()
                return ValidatedToken(session.userId,session.capabilities.oauthClientId)
            }
            override suspend fun fetchCampaignInventory(session: StoredTwitchSession) = CampaignInventory(emptyList())
        }
        val runtime = runtime(store,api,browserRenewal={ _,_ -> error("not due") })
        try {
            runtime.bootstrap()
            withTimeout(3000) { runtime.snapshot.first { it.currentTask == "Inventory refreshed" } }
            delay(150)
            assertEquals(1,calls.get())
        } finally { runtime.stopMiningAndJoin(shutdown=true) }
    }

    @Test fun rotatedTvGrantResumesVerificationAfterRestart() = runBlocking {
        val old = storedSession().copy(username="example",clientId=TwitchTvClientId,refreshToken="synthetic-one",tokenExpiresAt=Instant.now().plusSeconds(100))
        sessionStore().saveTwitchSession(old)
        val uses = AtomicInteger()
        val online = AtomicBoolean(false)
        val api = object : TwitchApi by ReviewFixtureApi() {
            override suspend fun fetchCampaignInventory(session: StoredTwitchSession) = CampaignInventory(emptyList())
            override suspend fun refreshTvSession(session: StoredTwitchSession): StoredTwitchSession {
                if (session.refreshToken==old.refreshToken) uses.incrementAndGet()
                return session.copy(accessToken="synthetic-two", refreshToken="synthetic-replacement",tokenExpiresAt=Instant.now().plusSeconds(10000))
            }
            override suspend fun validateDropsAccess(session: StoredTwitchSession) { if (!online.get()) throw java.io.IOException("offline") }
        }
        repeat(2) {
            val runtime = runtime(sessionStore(),api)
            try {
                runtime.bootstrap()
                if (!online.get()) {
                    withTimeout(4000) { runtime.snapshot.first { it.account.statusText.contains("TV renewal validation pending") } }
                    assertEquals(old, sessionStore().twitchSession())
                    assertEquals("synthetic-two", sessionStore().readRecord()?.candidate?.accessToken)
                    online.set(true)
                } else {
                    withTimeout(4000) { while (sessionStore().twitchSession()?.accessToken != "synthetic-two") delay(10) }
                    assertNull(sessionStore().readRecord()?.candidate)
                }
            } finally { runtime.stopMiningAndJoin(shutdown=true) }
        }
        assertEquals(1,uses.get())
    }

    @Test fun latestAcceptedIntentWinsAndSaturationIsReported() = runBlocking {
        for (start in listOf(false, true)) {
            val store = sessionStore().also { it.saveTwitchSession(storedSession().copy(browserContext = retainedContext(true))) }
            val blocked = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val settings = SettingsRepository(directory)
            val api = object : TwitchApi by ReviewFixtureApi() {
                override suspend fun fetchCampaignInventory(session: StoredTwitchSession) = CampaignInventory(emptyList())
            }
            val runtime = runtime(store, api, settings, browserLeaseRevoke = { blocked.complete(Unit); release.await() })
            try {
                runtime.bootstrap()
                val reset = async { runtime.resetSessionAndJoin() }
                withTimeout(3000) { blocked.await() }
                fun send(value: Boolean) = if (value) runtime.startMining() else runtime.stopMining()
                repeat(29) { assertTrue(send(!start)) }
                assertTrue(send(start))
                assertTrue(send(!start))
                assertTrue(send(start))
                assertFalse(send(!start))
                release.complete(Unit)
                reset.await()
                runtime.stopMiningAndJoin(shutdown = true)
                assertEquals(start, SettingsRepository(directory).settings.value.miningRequested)
            } finally { release.complete(Unit); runtime.stopMiningAndJoin(shutdown = true) }
        }
    }

    @Test fun tvLoginFailureRestoresBrowserAndIntent() = runBlocking {
        val store = sessionStore().also { it.saveTwitchSession(storedSession().copy(username="fixture",browserContext=renewableContext(true))) }
        val calls = AtomicInteger()
        val api = object : TwitchApi by ReviewFixtureApi() {
            override suspend fun requestDeviceCode(deviceId: String): DeviceAuthorization = throw DeviceAuthorizationException("denied","synthetic failure")
            override suspend fun fetchCampaignInventory(session: StoredTwitchSession): CampaignInventory {
                if (session.browserContext != null) calls.incrementAndGet()
                return CampaignInventory(emptyList())
            }
        }
        val runtime = runtime(store,api,tvAuthenticationApi=api)
        try {
            runtime.bootstrap()
            withTimeout(3000) { runtime.snapshot.first { it.currentTask == "Inventory refreshed" } }
            runtime.startTvAuthentication()
            withTimeout(3000) { runtime.snapshot.first { it.currentTask == "Twitch login failed" } }
            delay(100)
            runtime.startMining()
            val snap = withTimeout(3000) { runtime.snapshot.first { it.miningActive && it.phase == RuntimePhase.Idle } }
            assertTrue(snap.account.isAuthenticated)
            assertEquals("browser", snap.account.method)
            assertTrue(calls.get() >= 2)
        } finally { runtime.stopMiningAndJoin(shutdown=true) }
    }

    @Test fun historyProblemPreservesHealthyInventory(): Unit = runBlocking {
        val store = sessionStore().also { it.saveTwitchSession(storedSession().copy(username="fixture")) }
        java.nio.file.Files.writeString(directory.resolve("claims-12345.json"), "unreadable-synthetic")
        val api = object : TwitchApi by ReviewFixtureApi() {
            override suspend fun fetchCampaignInventory(session: StoredTwitchSession) = CampaignInventory(listOf(watchCampaign("c", "Status Game")))
        }
        val runtime = runtime(store,api)
        try {
            runtime.startMining()
            val snap = withTimeout(3000) { runtime.snapshot.first { it.claimIssue != null && it.campaigns.isNotEmpty() } }
            assertTrue(snap.miningActive)
            assertEquals(1, snap.campaigns.size)
            val file = directory.resolve("claims-12345.json")
            assertEquals("unreadable-synthetic", java.nio.file.Files.readString(file))
            java.nio.file.Files.writeString(file, """{"version":1,"account":"12345","records":[]}""")
            runtime.refreshInventory()
            withTimeout(3000) { runtime.snapshot.first { it.claimIssue == null } }
        } finally { runtime.stopMiningAndJoin(shutdown=true) }
    }

    @Test fun writeAndReloadSettings() = runBlocking {
        val settings = SettingsRepository(directory)
        settings.setCampaignExclusion((1..500).map { "c" + it },true)
        val before = settings.settings.value
        kotlin.test.assertFailsWith<IllegalArgumentException> { settings.setCampaignExclusion(listOf("extra"),true) }
        assertEquals(before, SettingsRepository(directory).settings.value)
        kotlin.test.assertFailsWith<IllegalArgumentException> {
            settings.update { it.copy(selectedGamePriority=(1..500).map { n -> "遊".repeat(190) + n }) }
        }
        assertEquals(before, settings.settings.value)
        assertEquals(before, SettingsRepository(directory).settings.value)
    }

    private fun readyCampaign(): Campaign {
        val base = watchCampaign("game","Game")
        val d = base.drops.single().copy(currentMinutes=60,canClaim=true,claimId="instance",claimEvidenceKnown=true,
            rewards=listOf(DropReward("Skin","DIRECT_ENTITLEMENT")))
        return base.copy(drops=listOf(d))
    }

    @Test fun renewalKeepsLinkDeferral() = runBlocking {
        val browser = BrowserSessionContext.parse(kotlinx.serialization.json.JsonObject(renewableContext().toJson() +
            ("expires_at" to kotlinx.serialization.json.JsonPrimitive(Instant.now().plusSeconds(240).epochSecond))))
        val store = sessionStore().also { it.saveTwitchSession(storedSession().copy(browserContext=browser)) }
        val settings = SettingsRepository(directory)
        settings.update { it.copy(miningRequested=true) }
        val release = CompletableDeferred<Unit>()
        val claims = AtomicInteger()
        val api = object : TwitchApi by ReviewFixtureApi() {
            override suspend fun fetchCampaignInventory(session: StoredTwitchSession): CampaignInventory {
                val old = session.browserContext?.headers?.get("client-integrity") == "old-proof"
                return CampaignInventory(listOf(readyCampaign().copy(linked=false,linkStatusKnown=old)))
            }
            override suspend fun validateBrowserContext(context: BrowserSessionContext) = storedSession().copy(browserContext=context)
            override suspend fun claimDrop(session: StoredTwitchSession, dropInstanceId: String): DropClaimResult {
                claims.incrementAndGet()
                return DropClaimResult(DropClaimOutcome.Claimed)
            }
        }
        val runtime = runtime(store,api,settings,browserRenewal={_,_ -> release.await(); renewableContext(true)})
        try {
            runtime.bootstrap()
            withTimeout(3000) { runtime.snapshot.first { it.currentTask == "Waiting for game account link" } }
            assertEquals(0,claims.get())
            release.complete(Unit)
            withTimeout(3000) { runtime.snapshot.first { it.health.renewedAt != null && it.campaigns.singleOrNull()?.previouslyUnlinked == true } }
            assertEquals(0,claims.get())
        } finally { release.complete(Unit); runtime.stopMiningAndJoin(shutdown=true) }
    }

    @Test fun explicitNewLinkUnlocksRejectedClaim() = runBlocking {
        val store = sessionStore().also { it.saveTwitchSession(storedSession().copy(username="fixture")) }
        val linked = AtomicBoolean(false)
        val claims = AtomicInteger()
        val api = object : TwitchApi by ReviewFixtureApi() {
            override suspend fun fetchCampaignInventory(session: StoredTwitchSession): CampaignInventory =
                CampaignInventory(listOf(readyCampaign().copy(linked=linked.get(), linkStatusKnown=linked.get())))
            override suspend fun claimDrop(session: StoredTwitchSession, dropInstanceId: String): DropClaimResult {
                claims.incrementAndGet()
                return if (linked.get()) DropClaimResult(DropClaimOutcome.Claimed) else DropClaimResult(DropClaimOutcome.WaitingForLink,"ACCOUNT_NOT_CONNECTED")
            }
        }
        val runtime = runtime(store,api)
        try {
            runtime.startMining()
            withTimeout(3000) { runtime.snapshot.first { claims.get() == 1 && it.phase == RuntimePhase.Idle } }
            linked.set(true)
            runtime.refreshInventory()
            withTimeout(3000) { runtime.snapshot.first { it.campaigns.singleOrNull()?.linked == true && it.phase == RuntimePhase.Idle } }
            assertEquals(2,claims.get())
        } finally { runtime.stopMiningAndJoin(shutdown=true) }
    }
    @Test fun earlyIntegrityRejectionWakesBrowser() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val original=storedSession().copy(username="fixture",browserContext=renewableContext(true))
            val store=sessionStore().also { it.saveTwitchSession(original) }
            server.enqueue(MockResponse().setBody("""{"user_id":"12345","client_id":"kimne78kx3ncx6brgo4mv6wki5h1ko","expires_in":3000}"""))
            server.enqueue(MockResponse().setBody("""{"errors":[{"message":"failed integrity check"}]}"""))
            server.enqueue(MockResponse().setBody("""{"user_id":"12345","client_id":"kimne78kx3ncx6brgo4mv6wki5h1ko","login":"fixture","expires_in":3000}"""))
            val api = TwitchApiClient(OkHttpClient(),gqlEndpoint=server.url("/gql").toString(),oauthBaseUrl=server.url("/").toString())
            val renewals=AtomicInteger()
            val runtime=runtime(store,api,browserRenewal={_,_ -> renewals.incrementAndGet(); error("unexpected") })
            try {
                runtime.bootstrap()
                val result = withTimeout(3000) { runtime.snapshot.first { it.account.browserRetryAt != null } }
                assertEquals(3,server.requestCount)
                assertEquals(1,renewals.get())
                assertTrue(result.account.browserProofExpired)
                assertFalse(result.miningActive)
                assertTrue(result.health.oauthExpiresAt != null)
                assertTrue(store.twitchSession()!=null)
            } finally { runtime.stopMiningAndJoin(shutdown=true) }
        }
    }

    @Test fun futureClockPreservesValidEncryptedSession() {
        val original = renewableContext(true)
        val simulatedEarlierClock = Instant.now().plusSeconds(120)
        val moved=BrowserSessionContext.parse(kotlinx.serialization.json.JsonObject(original.toJson() +
            ("captured_at" to kotlinx.serialization.json.JsonPrimitive(simulatedEarlierClock.epochSecond))),now=simulatedEarlierClock)
        val store=sessionStore()
        store.saveTwitchSession(storedSession().copy(browserContext=moved,savedAt=simulatedEarlierClock))
        assertNull(store.twitchSession())
        assertTrue(java.nio.file.Files.exists(directory.resolve("session.enc")))
        assertEquals(com.nathan.twitchdropsminer.android.data.local.PersistenceFileState.ClockSkew, store.loadStatus.state)
        val key = Base64.getEncoder().encodeToString(ByteArray(32) { index -> index.toByte() })
        assertEquals(moved.toJson(), SecureSessionStore(directory, key) { simulatedEarlierClock }.twitchSession()?.browserContext?.toJson())
    }

    @Test fun partialResultWithOmittedDropBlocksStaleClaim() = runBlocking {
        val store = sessionStore().also { it.saveTwitchSession(storedSession().copy(username="example", browserContext=renewableContext(true))) }
        val complete=readyCampaign()
        val calls=AtomicInteger()
        val claims=AtomicInteger()
        val api = object : TwitchApi by ReviewFixtureApi() {
            override suspend fun fetchCampaignInventory(session: StoredTwitchSession): CampaignInventory {
                if (calls.incrementAndGet()==1) return CampaignInventory(listOf(complete.copy(linked=false)))
                return CampaignInventory(listOf(complete.copy(drops=emptyList(),totalDrops=0)),diagnostics=listOf("drop list omitted"))
            }
            override suspend fun claimDrop(session: StoredTwitchSession,dropInstanceId: String): DropClaimResult {
                claims.incrementAndGet()
                return DropClaimResult(DropClaimOutcome.Claimed)
            }
        }
        val runtime = runtime(store,api)
        try {
            runtime.bootstrap()
            withTimeout(3000) { runtime.snapshot.first { it.currentTask == "Inventory refreshed" } }
            assertEquals(0,claims.get())
            runtime.startMining()
            withTimeout(3000) { runtime.snapshot.first { it.campaigns.singleOrNull()?.drops?.singleOrNull()?.stale == true } }
            assertEquals(0,claims.get())
        } finally { runtime.stopMiningAndJoin(shutdown=true) }
    }

    @Test fun staleCampaignFlags() {
        val ended=watchCampaign("past", "Game").copy(endsAt=Instant.now().minusSeconds(60))
        val started=watchCampaign("new", "New game").copy(active=false,upcoming=true,startsAt=Instant.now().minusSeconds(60),endsAt=Instant.now().plusSeconds(18000))
        val snap = com.nathan.twitchdropsminer.android.data.model.RuntimeSnapshot(campaigns=listOf(ended,started))
        val wire = app.twitchdockdrops.StateJson().encode(snap,com.nathan.twitchdropsminer.android.data.model.AppSettings(),emptyList())
        val data = (kotlinx.serialization.json.Json.parseToJsonElement(wire) as kotlinx.serialization.json.JsonObject)["snapshot"] as kotlinx.serialization.json.JsonObject
        val rows = data["campaigns"] as kotlinx.serialization.json.JsonArray
        assertEquals("false", (rows[0] as kotlinx.serialization.json.JsonObject)["active"].toString())
        assertEquals("true", (rows[0] as kotlinx.serialization.json.JsonObject)["expired"].toString())
        assertEquals("false", (rows[1] as kotlinx.serialization.json.JsonObject)["upcoming"].toString())
        assertEquals("1",data["activeCampaignCount"].toString())
        assertFalse(ended.isActiveAt(Instant.now()))
        assertTrue(started.isActiveAt(Instant.now()))
        assertTrue(data["selectionPreview"].toString().contains("new"))
    }

    @Test fun progressWatchdogVersusRepeatedRefresh() = runBlocking {
        val store = sessionStore().also { it.saveTwitchSession(storedSession().copy(username="example")) }
        for (refresh in listOf(false,true)) {
            val settings=SettingsRepository(directory)
            val clock=AtomicReference(Instant.now())
            val ticks=CopyOnWriteArrayList<Long>()
            val recoveries=AtomicInteger()
            val inventories=AtomicInteger()
            val api = object : TwitchApi by ReviewFixtureApi() {
                override val watchPollIntervalSeconds: Long = 10
                override suspend fun fetchCampaignInventory(session: StoredTwitchSession): CampaignInventory {
                    inventories.incrementAndGet()
                    return CampaignInventory(listOf(watchCampaign("stuck","Status Game")))
                }
                override suspend fun fetchEligibleChannels(session: StoredTwitchSession, campaign: Campaign, limit: Int, followedChannels: List<Channel>) =
                    listOf(testChannel(7,"stuck","same",100),testChannel(8,"backup","second",20))
                override suspend fun pollWatchStream(session: StoredTwitchSession, channel: Channel, isCurrent: () -> Boolean)=true
                override suspend fun currentDrop(session: StoredTwitchSession,channelId:Long): CurrentDropProgress {
                    ticks += channelId
                    return CurrentDropProgress("stuck-drop",0,channelId)
                }
                override fun invalidateWatchConfiguration(channelId: Long) { recoveries.incrementAndGet() }
            }
            val runtime = runtime(store,api,settings,clock=clock::get,channelStatusCheckInterval=Duration.ofHours(1))
            try {
                runtime.startMining()
                withTimeout(3000) { runtime.snapshot.first { it.progressStatus=="confirmed" } }
                repeat(12) { n ->
                    delay(50)
                    clock.updateAndGet { it.plusSeconds(60) }
                    if (refresh) runtime.refreshInventory() else settings.update { it.copy(debugLogging = !it.debugLogging) }
                    withTimeout(3000) { while (ticks.size<n+2) delay(5) }
                }
                assertEquals(1,recoveries.get())
                assertTrue(ticks.contains(8))
            } finally { runtime.stopMiningAndJoin(shutdown=true) }
        }
    }

    @Test fun interruptedExchangeWithoutACandidateRequiresExplicitRecovery() = runBlocking {
        val original = storedSession().copy(clientId = TwitchTvClientId, refreshToken = "one-use",
            tokenExpiresAt = Instant.now().plusSeconds(45))
        val store = sessionStore()
        store.saveTwitchSession(original)
        store.checkpointTv(SessionRecord(original, rotating = true))
        val calls = AtomicInteger()
        val api = object : TwitchApi by ReviewFixtureApi() {
            override suspend fun refreshTvSession(session: StoredTwitchSession): StoredTwitchSession {
                calls.incrementAndGet()
                error("A potentially consumed grant must never be sent")
            }
            override suspend fun fetchCampaignInventory(session: StoredTwitchSession) = CampaignInventory(emptyList())
        }
        val runtime = runtime(sessionStore(), api)
        try {
            runtime.bootstrap()
            withTimeout(3000) { runtime.snapshot.first { it.account.reconnectRequired } }
            assertEquals(0, calls.get())
            assertTrue(sessionStore().readRecord()!!.rotating)
            assertFalse(java.nio.file.Files.readString(directory.resolve("session.enc")).contains("one-use"))
            runtime.resetSession()
            withTimeout(3000) { runtime.snapshot.first { it.currentTask == "Session reset" } }
            assertNull(sessionStore().readRecord())
        } finally { runtime.stopMiningAndJoin(shutdown = true) }
    }

    @Test fun retainedUpgradeCommitsBeforeReleasingTheBrowser() = runBlocking {
        val original = retainedContext()
        val store = sessionStore()
        store.saveTwitchSession(storedSession().copy(browserContext = original))
        val settings = SettingsRepository(directory)
        settings.update { it.copy(upgradeRetainedBrowser = true) }
        val committed = CompletableDeferred<Boolean>()
        val api = object : TwitchApi by ReviewFixtureApi() {
            override suspend fun validateBrowserContext(context: BrowserSessionContext): StoredTwitchSession {
                assertEquals(original.browserLease, store.twitchSession()?.browserContext?.browserLease)
                return storedSession().copy(browserContext = context)
            }
            override suspend fun fetchCampaignInventory(session: StoredTwitchSession) = CampaignInventory(emptyList())
        }
        val runtime = runtime(store, api, settings, browserRenewal = { _, _ -> renewableContext(true) },
            browserLeaseRevoke = { lease ->
                committed.complete(lease == original.browserLease && sessionStore().twitchSession()?.browserContext?.sdkCookie != null)
            })
        try {
            runtime.bootstrap()
            assertTrue(withTimeout(3000) { committed.await() })
            val state = withTimeout(3000) { runtime.snapshot.first { it.health.renewalMode == "docker_sdk" } }
            assertTrue(state.health.restartCapable)
            assertFalse(state.miningActive)
        } finally { runtime.stopMiningAndJoin(shutdown = true) }
    }

    @Test fun validationSharesInflightChecksAndRecoversFromSleepAndClockRollback() = runBlocking {
        var time = Instant.parse("2026-01-01T00:00:00Z")
        val calls = AtomicInteger()
        var next = Instant.MIN
        val api = object : TwitchApi by ReviewFixtureApi() {
            override suspend fun validateSession(session: StoredTwitchSession): ValidatedToken {
                delay(5)
                if (calls.incrementAndGet() == 3) throw java.io.IOException("outage")
                return ValidatedToken(session.userId, session.capabilities.oauthClientId, expiresAt = time.plusSeconds(7200))
            }
        }
        val checks = SessionValidation(storedSession(), api, { time }, false,
            { _, _, deadline -> next = deadline }, { error("Unexpected logout") })
        suspend fun burst(rejection: Boolean = false) {
            List(8) { async { checks.check(rejection = rejection) } }.forEach { it.await() }
        }
        burst()
        assertEquals(1, calls.get())
        assertEquals(time.plusSeconds(3600), next)
        time = time.plusSeconds(10800)
        burst()
        assertEquals(2, calls.get())
        time = next
        kotlin.test.assertFailsWith<java.io.IOException> { checks.check() }
        kotlin.test.assertFailsWith<TwitchApiException> { checks.check(force = true) }
        assertEquals(3, calls.get())
        time = next
        burst()
        time = time.minusSeconds(120)
        burst()
        assertEquals(5, calls.get())
        burst(rejection = true)
        assertEquals(6, calls.get())
        assertTrue(checks.request())
        assertFalse(checks.request())
    }

    @Test fun pairingInteractionAndVerificationHaveIndependentDeadlines() {
        var time = Instant.parse("2026-01-01T00:00:00Z")
        val admission = BrowserLoginAdmission { time }
        val (code, expiry) = admission.open()
        time = expiry.minusSeconds(1)
        val ticket = admission.claim(code)
        assertEquals(time.plusSeconds(1200), admission.deadline(ticket))
        time = admission.deadline(ticket).minusSeconds(1)
        val attempt = admission.begin(ticket)
        assertEquals(time.plusSeconds(150), admission.deadline(ticket))
        assertTrue(admission.canCommit(attempt.generation))
        val (replacement, _) = admission.open()
        val second = admission.claim(replacement, managed = true)
        admission.failed(attempt.generation)
        assertNull(admission.deadline(attempt.generation))
        assertFalse(admission.canCommit(attempt.generation))
        assertEquals("connected", admission.status(second))
        assertEquals(time.plusSeconds(960), admission.deadline(second))
    }

    @Test fun renewalLeadTimeIncludesABoundedRetryWithoutConsumingTheWholeLifetime() {
        val proof = renewableContext(true)
        assertEquals(810, Duration.between(proof.renewAt(), proof.usableUntil).seconds)
        val short = BrowserSessionContext.parse(kotlinx.serialization.json.JsonObject(proof.toJson() +
            ("expires_at" to kotlinx.serialization.json.JsonPrimitive(proof.capturedAt.plusSeconds(255).epochSecond))))
        assertEquals(short.capturedAt.plusSeconds(60), short.renewAt())
    }

    private fun retainedContext(renewed: Boolean = false): BrowserSessionContext = BrowserSessionContext.parse(
        kotlinx.serialization.json.JsonObject(renewableContext(renewed).toJson() - "sdk_cookie" +
            ("browser_lease" to kotlinx.serialization.json.JsonPrimitive("12345678-1234-1234-1234-123456789abc"))))
    private fun renewableContext(renewed: Boolean = false): BrowserSessionContext {
        val time = Instant.now().epochSecond
        return BrowserSessionContext.parse(kotlinx.serialization.json.Json.parseToJsonElement("""{
          "version":1,"captured_at":${if (renewed) time else time-3600},"expires_at":${if (renewed) time+3600 else time-1},
          "user_agent":"Chrome/Test","headers":{"client-id":"kimne78kx3ncx6brgo4mv6wki5h1ko",
          "authorization":"OAuth test-token","client-integrity":"${if (renewed) "new-proof" else "old-proof"}","x-device-id":"device"},
          "sdk_cookie":{"value":"${if (renewed) "rotated-sdk" else "initial-sdk"}","expires_at":${if (renewed) time+86400 else time+3600}}}
        """) as kotlinx.serialization.json.JsonObject)
    }
    private fun runtime(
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
    )

    private fun sessionStore(): SecureSessionStore {
        val key = Base64.getEncoder().encodeToString(ByteArray(32) { index -> index.toByte() })
        return SecureSessionStore(directory, key)
    }

    private fun storedSession() = StoredTwitchSession(
        accessToken = "test-token",
        userId = "12345",
        deviceId = "device-1",
        savedAt = Instant.parse("2026-08-12T00:00:00Z"),
    )

    private fun watchCampaign(id: String, gameName: String) = Campaign(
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

    private fun testChannel(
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
private class ReviewFixtureApi : TwitchApi {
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
