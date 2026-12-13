package com.nathan.twitchdropsminer.android.runtime

import com.nathan.twitchdropsminer.android.data.local.*
import com.nathan.twitchdropsminer.android.data.model.*
import com.nathan.twitchdropsminer.android.data.twitch.*
import java.util.concurrent.CopyOnWriteArrayList
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.*
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer

class SelectionRecoveryTest : RuntimeFixture() {
    @Test
    fun timingMustUseTheSameNextDropAsTheSelector() {
        val now = Instant.now()
        val original = watchCampaign("game", "Game")
        val later = original.drops.single().copy(id = "later", requiredMinutes = 5, startsAt = now.plusSeconds(3600), endsAt = now.plusSeconds(7200))
        val immediate = later.copy(id = "now", requiredMinutes = 10, startsAt = now, endsAt = now.plusSeconds(1200))
        val c = original.copy(drops = listOf(immediate, later), totalDrops = 2).withRewardEligibility(AppSettings(deadlineAware = true), now)
        val estimate = c.timing(now)
        assertEquals("now", c.watchableDrop(now = now)?.id)
        assertEquals(600L, estimate.marginSeconds)
    }

    @Test
    fun watchBudgetPrefersFreshProgressAndWaitsForClaimsOnlyOnce() {
        val now = Instant.now()
        val campaign = watchCampaign("game", "Game")
        val base = campaign.drops.single()
        val root = base.copy(id = "root", currentMinutes = 55, endsAt = now.plusSeconds(310))
        val short = base.copy(id = "short", requiredMinutes = 4)
        val first = base.copy(id = "first", requiredMinutes = 3, preconditionDropIds = listOf(root.id))
        val second = first.copy(id = "second")
        val stale = short.copy(id = "old", stale = true, currentMinutes = 3, progressKnown = false)
        val excluded = short.copy(id = "excluded", name = "Excluded", progressKnown = false)
        val eligible = campaign.copy(drops = listOf(stale, excluded, short, root, first, second))
            .withRewardEligibility(AppSettings(excludedRewardNames = listOf("Excluded")), now)
        assertEquals(root.id, eligible.watchableDrop(now = now)?.id)
        assertTrue(eligible.timing(now).pendingPrerequisite)
        assertEquals(15L, eligible.timing(now).minutes)
        assertEquals(10L, eligible.timing(now).marginSeconds)
        val unknown = campaign.copy(drops = listOf(root.copy(progressKnown = false), short))
        assertEquals(short.id, unknown.watchableDrop(now = now)?.id)
        assertNull(unknown.timing(now).minutes)
        val ready = root.copy(currentMinutes = 60, canClaim = true)
        val waiting = campaign.copy(drops = listOf(ready, first)).withRewardEligibility(AppSettings(), now)
        assertNull(waiting.watchableDrop(now = now))
        assertEquals(3L, waiting.timing(now).minutes)
        assertTrue(waiting.timing(now).pendingPrerequisite)
    }

    @Test
    fun failoverMustReachTheNextPageWhenAllEarlyMatchesAreSkipped(): Unit = runBlocking {
        MockWebServer().use { server ->
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                    val login = Json.parseToJsonElement(request.body.readUtf8()).jsonObject.getValue("variables").jsonObject.getValue("channel").jsonPrimitive.content
                    val id = login.removePrefix("channel-")
                    val stream = if (id in setOf("1", "101")) """{"id":"live-$id","viewersCount":10}""" else "null"
                    return MockResponse().setBody("""{"data":{"user":{"id":"$id","login":"$login","displayName":"Channel","stream":$stream,"broadcastSettings":{"game":{"id":"game","displayName":"Game"},"title":"Live"}}}}""")
                }
            }
            server.start()
            val api = client(server)
            val campaign = watchCampaign("campaign", "Game").copy(allowedChannels = (1..150).map { Channel(it.toLong(), "channel-$it", aclBased = true) })
            val choices = mutableListOf<Long?>()
            repeat(3) {
                val channels = api.fetchEligibleChannels(storedSession(), campaign)
                choices += EligibleChannelSelector.select(channels, setOf(1L))?.id
            }
            assertTrue(101L in choices)
            assertTrue(server.requestCount <= 300)
            val before = server.requestCount
            val selected = withContext(ParticipantSearch(setOf(1L))) {
                api.fetchEligibleChannels(storedSession(), campaign, followedChannels = listOf(Channel(101, "channel-101")))
            }
            assertEquals(101L, selected.single().id)
            assertTrue(selected.single().followed)
            assertTrue(server.requestCount - before <= 100)
            val total = server.requestCount
            withContext(ParticipantSearch((1L..150L).toSet())) {
                assertTrue(api.fetchEligibleChannels(storedSession(), campaign).isEmpty())
            }
            assertEquals(total, server.requestCount)
        }
    }

    @Test
    fun refreshMustNotEraseConsecutiveRejectedHeartbeats(): Unit = runBlocking {
        val store = sessionStore().also { it.saveTwitchSession(storedSession()) }
        val traces = mutableListOf<List<Long>>()
        for (refresh in listOf(false, true)) {
            val settings = SettingsRepository(directory)
            val clock = AtomicReference(Instant.now())
            val ticks = CopyOnWriteArrayList<Long>()
            val api = object : TwitchApi by ReviewFixtureApi() {
                override val watchPollIntervalSeconds: Long = 10
                override suspend fun fetchCampaignInventory(session: StoredTwitchSession) =
                    CampaignInventory(listOf(watchCampaign("stuck", "Status Game")))
                override suspend fun fetchEligibleChannels(session: StoredTwitchSession, campaign: Campaign, limit: Int, followedChannels: List<Channel>) =
                    listOf(testChannel(7, "stuck", "same", 100), testChannel(8, "backup", "second", 20))
                override suspend fun pollWatchStream(session: StoredTwitchSession, channel: Channel, isCurrent: () -> Boolean): Boolean {
                    ticks += channel.id
                    return channel.id != 7L
                }
                override suspend fun currentDrop(session: StoredTwitchSession, channelId:Long): CurrentDropProgress? = null
            }
            val miner = runtime(store, api, settings, clock = clock::get, channelStatusCheckInterval = Duration.ofHours(1))
            try {
                miner.startMining()
                withTimeout(3000) { miner.snapshot.first { it.progressStatus == "no_active_drop" } }
                repeat(6) {
                    delay(50)
                    val before = ticks.size
                    clock.updateAndGet { it.plusSeconds(10) }
                    if (refresh) miner.refreshInventory() else settings.update { it.copy(debugLogging = !it.debugLogging) }
                    withTimeout(1500) { while (ticks.size == before) delay(5) }
                }
                traces += ticks.toList()

            } finally { miner.stopMiningAndJoin(shutdown = true) }
        }
        assertTrue(traces.all { 8L in it })
    }

    @Test
    fun transientFailuresSurviveEventAndManualRefreshUntilBroadcastChangeOrSuccess(): Unit = runBlocking {
        val clock = AtomicReference(Instant.now())
        val store = sessionStore().also { it.saveTwitchSession(storedSession()) }
        val subscribed = CompletableDeferred<okhttp3.WebSocket>()
        val reads = AtomicInteger()
        val polls = CopyOnWriteArrayList<String?>()
        val broadcast = AtomicReference("first")
        val waits = kotlinx.coroutines.channels.Channel<Pair<Long, CompletableDeferred<Unit>>>(1)
        val api = object : TwitchApi by ReviewFixtureApi() {
            override val watchPollIntervalSeconds = 10L
            override suspend fun fetchCampaignInventory(session: StoredTwitchSession): CampaignInventory {
                reads.incrementAndGet()
                return CampaignInventory(listOf(watchCampaign("campaign", "Status Game")))
            }
            override suspend fun fetchEligibleChannels(session: StoredTwitchSession, campaign: Campaign,
                limit: Int, followedChannels: List<Channel>) = listOf(testChannel(7, "stream", broadcast.get(), 15))
            override suspend fun pollWatchStream(session: StoredTwitchSession, channel: Channel, isCurrent: () -> Boolean): Boolean {
                polls += channel.broadcastId
                if (polls.size == 4) return true
                throw java.io.IOException("Temporary outage")
            }
            override suspend fun currentDrop(session: StoredTwitchSession, channelId: Long): CurrentDropProgress? = null
        }
        MockWebServer().use { server ->
            val listener = object : okhttp3.WebSocketListener() {
                override fun onMessage(webSocket: okhttp3.WebSocket, text: String) {
                    val value = Json.parseToJsonElement(text).jsonObject
                    if ("video-playback-by-id.7" !in text) return
                    webSocket.send(buildJsonObject {
                        put("type", "RESPONSE")
                        put("nonce", value.getValue("nonce"))
                        put("error", "")
                    }.toString())
                    subscribed.complete(webSocket)
                }
            }
            repeat(8) { server.enqueue(MockResponse().withWebSocketUpgrade(listener)) }
            server.start()
            val client = okhttp3.OkHttpClient()
            val events = TwitchEvents(client, server.url("/v1").toString().replace("http:", "ws:"))
            val miner = runtime(store, api, clock = clock::get, twitchEvents = events, retryDelay = { ms ->
                val resume = CompletableDeferred<Unit>()
                waits.send(ms to resume)
                resume.await()
            })
            try {
                miner.startMining()
                withTimeout(7000) {
                    suspend fun waitForFailure(seconds: Long): CompletableDeferred<Unit> {
                        val (millis, resume) = waits.receive()
                        assertEquals(seconds * 1000, millis)
                        clock.updateAndGet { it.plusSeconds(seconds) }
                        return resume
                    }
                    val first = waitForFailure(15)
                    // Keep the next poll in the future. Only the loopback hint can wake selection.
                    clock.updateAndGet { it.minusSeconds(10) }
                    assertTrue(subscribed.await().send("""{"type":"MESSAGE","data":{"topic":"video-playback-by-id.7","message":"{\"type\":\"stream-up\"}"}}"""))
                    first.complete(Unit)
                    val second = waitForFailure(30)
                    assertEquals(2, reads.get())
                    broadcast.set("second")
                    assertTrue(miner.refreshInventory())
                    // Admission only queues the command. Hold the retry until the runtime has
                    // requested a new inventory, or a third poll of the old stream is valid.
                    miner.snapshot.first { it.currentTask == "Inventory refresh requested" }
                    second.complete(Unit)
                    val changed = waitForFailure(15)
                    assertEquals(listOf("first", "first", "second"), polls.toList())
                    changed.complete(Unit)
                    miner.snapshot.first { it.progressStatus == "no_active_drop" }
                    // A successful poll keeps its deadline through Refresh. Advance to that
                    // deadline to exercise the next failure and verify the backoff reset.
                    clock.updateAndGet { it.plusSeconds(10) }
                    assertTrue(miner.refreshInventory())
                    waitForFailure(15)
                    assertEquals(listOf("first", "first", "second", "second", "second"), polls.toList())
                    assertEquals(4, reads.get())
                }
            } finally {
                miner.stopMiningAndJoin(shutdown = true)
                client.dispatcher.executorService.shutdown()
                client.connectionPool.evictAll()
            }
        }
    }

    @Test
    fun partialDisplayRowsMustNotReorderMiningCandidates(): Unit = runBlocking {
        val store = sessionStore().also { it.saveTwitchSession(storedSession()) }
        val a = watchCampaign("a", "A")
        val b = watchCampaign("b", "B").let { it.copy(drops = listOf(it.drops.single().copy(currentMinutes = 10))) }
        val old = a.drops.single().copy(id = "old", isClaimed = true, currentMinutes = 60)
        val calls = AtomicInteger()
        val api = object : TwitchApi by ReviewFixtureApi() {
            override suspend fun fetchCampaignInventory(session: StoredTwitchSession) =
                if (calls.incrementAndGet() == 1) CampaignInventory(listOf(a.copy(drops = a.drops+old, claimedDrops = 1, totalDrops = 2), b))
                else CampaignInventory(listOf(a, b), diagnostics = listOf("An earlier drop was omitted"))
        }
        val miner = runtime(store, api)
        try {
            miner.bootstrap()
            withTimeout(3000) { miner.snapshot.first { it.inventoryComplete && it.currentTask == "Inventory refreshed" } }
            delay(50)
            miner.refreshInventory()
            val s = withTimeout(3000) { miner.snapshot.first { it.campaigns.any { c -> c.drops.any { d -> d.stale } } } }
            val fresh = CampaignPrioritySelector.orderedCandidates(AppSettings(), listOf(a, b)).map { it.id }
            val ranked = CampaignPrioritySelector.orderedCandidates(AppSettings(), s.campaigns).map { it.id }
            assertEquals(fresh, ranked)
        } finally { miner.stopMiningAndJoin(shutdown = true) }
    }

    @Test
    fun anotherChannelsProgressMustNotAnnounceRecovery() {
        val alerts = app.twitchdockdrops.OperationalAlerts()
        val sent = mutableListOf<String>()
        val idle = RuntimeSnapshot(miningRequested = true, account = LoginSession(LoginState.LoggedIn, "Ready", userId = "12345"))
        val resumed = idle.copy(phase = RuntimePhase.Watching, miningActive = true, currentChannel = testChannel(7, "a", "same", 100),
            progressStatus = ProgressObservation.OtherChannel.status)
        val now = Instant.now()
        fun observe(snapshot: RuntimeSnapshot, t: Long) = alerts.observe(snapshot, now.plusSeconds(t)) { sent += it.name; true }
        observe(idle, 0)
        observe(idle, 1800)
        observe(resumed, 1815)

        for (status in listOf("not_checked", "unavailable", "malformed", "reconciling", "no_active_drop", "awaiting_claim_evidence"))
            observe(resumed.copy(progressStatus = status), 1820)
        val genuine = resumed.copy(progressStatus = ProgressObservation.Confirmed.status)
        observe(genuine.copy(miningActive = false), 1825)
        observe(genuine.copy(account = genuine.account.copy(browserProofExpired = true)), 1826)
        assertEquals(listOf("Interrupted"), sent)
        observe(genuine, 1830)
        observe(genuine, 1840)
        assertEquals(listOf("Interrupted", "Watching"), sent)
    }
}
