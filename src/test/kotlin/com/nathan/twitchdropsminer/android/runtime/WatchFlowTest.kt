package com.nathan.twitchdropsminer.android.runtime

import com.nathan.twitchdropsminer.android.data.local.SettingsRepository
import com.nathan.twitchdropsminer.android.data.model.*
import com.nathan.twitchdropsminer.android.data.twitch.*
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockWebServer

class WatchFlowTest : RuntimeFixture() {
    private val start = Instant.parse("2026-12-01T00:00:00Z")
    private val clock = AtomicReference(start)
    private val game = watchCampaign("game", "Status Game")
    private val primary = testChannel(7, "first", "one", 100)
    private val backup = testChannel(8, "second", "two", 50)

    private inner class Streams : TwitchApi by ReviewFixtureApi() {
        override val watchPollIntervalSeconds = 10L
        val reads = AtomicInteger()
        val polls = CopyOnWriteArrayList<Pair<Int, Long>>()
        val pollTimes = CopyOnWriteArrayList<Instant>()
        val checks = CopyOnWriteArrayList<String>()
        val claims = CopyOnWriteArrayList<String>()
        var directoryClient: TwitchApi? = null
        @Volatile var inventory = listOf(game)
        @Volatile var channels = listOf(primary, backup)
        @Volatile var status = primary
        @Volatile var reported = "game-drop"
        @Volatile var minutes = 1
        @Volatile var beforeSearch: suspend () -> Unit = {}

        override suspend fun fetchCampaignInventory(session: StoredTwitchSession): CampaignInventory {
            val index = reads.incrementAndGet()
            return CampaignInventory(inventory.map { it.copy(name = "Load $index") }, publicCatalog = session.capabilities.publicCatalog)
        }

        override suspend fun fetchEligibleChannels(session: StoredTwitchSession, campaign: Campaign,
            limit: Int, followedChannels: List<Channel>): List<Channel> {
            beforeSearch()
            return directoryClient?.fetchEligibleChannels(session, campaign, limit, followedChannels) ?: channels
        }

        override suspend fun fetchCampaignChannel(session: StoredTwitchSession, login: String, campaign: Campaign): Channel {
            checks += login
            return status
        }

        override suspend fun pollWatchStream(session: StoredTwitchSession, channel: Channel, isCurrent: () -> Boolean): Boolean {
            if (!isCurrent()) return false
            pollTimes += clock.get()
            polls += reads.get() to channel.id
            return true
        }

        override suspend fun currentDrop(session: StoredTwitchSession, channelId: Long) =
            CurrentDropProgress(reported, minutes, channelId)

        override suspend fun claimDrop(session: StoredTwitchSession, dropInstanceId: String): DropClaimResult {
            claims += dropInstanceId
            return DropClaimResult(DropClaimOutcome.Claimed)
        }
    }

    private suspend fun Streams.mining(
        settings: SettingsRepository = SettingsRepository(directory),
        statusInterval: Duration = Duration.ofMinutes(3),
        tv: Boolean = false,
        block: suspend LocalMinerRuntime.() -> Unit,
    ) {
        val session = if (tv) storedSession().copy(clientId = TwitchTvClientId, refreshToken = "synthetic-refresh",
            tokenExpiresAt = start.plusSeconds(36000)) else storedSession()
        val store = sessionStore().also { it.saveTwitchSession(session) }
        val miner = runtime(store, this, settings, clock = clock::get, channelStatusCheckInterval = statusInterval)
        try {
            assertTrue(miner.startMining())
            withTimeout(5000) { miner.block() }
        } finally { miner.stopMiningAndJoin(shutdown = true) }
    }

    private suspend fun LocalMinerRuntime.refreshAt(seconds: Long, load: Int): RuntimeSnapshot {
        clock.set(start.plusSeconds(seconds))
        assertTrue(refreshInventory())
        return snapshot.first { it.phase == RuntimePhase.Watching && it.activeCampaign?.name == "Load $load" }
    }

    @Test fun `refresh keeps a manual choice until fresh discovery rules it out`() = runBlocking {
        val api = Streams()
        api.mining {
            snapshot.first { it.progressStatus == "confirmed" }
            selectChannel(backup.id)
            while (api.polls.size < 2) delay(1)
            assertEquals(backup.id, refreshAt(2, 2).currentChannel?.id)
            api.channels = listOf(primary, backup.copy(online = false))
            assertEquals(primary.id, refreshAt(4, 3).currentChannel?.id)
            while (api.polls.size < 3) delay(1)
            assertEquals(listOf(1 to 7L, 1 to 8L, 3 to 7L), api.polls.toList())
        }
    }

    @Test fun `inventory refresh cannot accelerate playlist polling or postpone live checks`() = runBlocking {
        val api = Streams()
        api.mining(statusInterval = Duration.ofSeconds(15)) {
            snapshot.first { it.progressStatus == "confirmed" }
            refreshAt(3, 2)
            refreshAt(8, 3)
            refreshAt(10, 4)
            // At the deadline a poll may win the race with the queued refresh.
            while (api.polls.size < 2) delay(1)
            assertEquals(listOf(start, start.plusSeconds(10)), api.pollTimes.toList())
            api.status = primary.copy(online = false)
            clock.set(start.plusSeconds(15))
            assertTrue(refreshInventory())
            val recovered = snapshot.first { it.phase == RuntimePhase.Watching && it.currentChannel?.id == 8L }
            assertEquals(listOf("first"), api.checks.toList())
            assertFalse(recovered.channels.any { it.id == primary.id })
            assertEquals(2, api.polls.count { it.second == primary.id })
        }
    }

    @Test fun `a refresh queued during discovery cannot starve a due poll`() = runBlocking {
        val api = Streams()
        val searching = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        api.beforeSearch = { searching.complete(Unit); release.await() }
        api.mining {
            searching.await()
            assertTrue(refreshInventory())
            snapshot.first { it.currentTask == "Inventory refresh requested" }
            release.complete(Unit)
            snapshot.first { it.phase == RuntimePhase.Watching && it.activeCampaign?.name == "Load 2" }
            assertEquals(1 to primary.id, api.polls.firstOrNull())
            assertEquals(2, api.reads.get())
        }
    }

    @Test fun `a TV reward awaiting evidence does not interrupt an independent drop`() = runBlocking {
        val api = Streams()
        val settings = SettingsRepository(directory)
        settings.update { it.copy(watchIntervalSeconds = 20) }
        val active = game.drops.single()
        val pending = active.copy(id = "pending", currentMinutes = 60)
        api.inventory = listOf(game.copy(publicCatalog = true, drops = listOf(pending, active)))
        api.mining(settings, tv = true) {
            snapshot.first { it.progressStatus == "confirmed" }
            clock.set(start.plusSeconds(20))
            settings.update { it.copy(debugLogging = true) }
            while (api.polls.size < 2) delay(1)
            assertEquals(listOf(1 to primary.id, 1 to primary.id), api.polls.toList())
            assertTrue(api.claims.isEmpty())
            api.inventory = listOf(game.copy(publicCatalog = true, drops = listOf(
                pending.copy(claimId = "pending-instance", claimEvidenceKnown = true, canClaim = true), active)))
            clock.set(start.plusSeconds(60))
            settings.update { it.copy(debugLogging = false) }
            snapshot.first { it.dropsClaimedThisSession == 1 && it.phase == RuntimePhase.Watching }
            assertEquals(listOf("pending-instance"), api.claims.toList())
            assertEquals(2, api.reads.get())
        }
    }

    @Test fun `already claimed progress cannot confirm the next drop`() = runBlocking {
        val api = Streams()
        val previous = game.drops.single().copy(id = "previous", isClaimed = true, currentMinutes = 60)
        api.inventory = listOf(game.copy(drops = game.drops + previous))
        api.reported = previous.id
        api.mining {
            val result = snapshot.first { it.progressStatus != "not_checked" }
            assertNotEquals("confirmed", result.progressStatus)
            assertEquals("game-drop", result.activeDrop?.id)
            assertEquals(60, result.activeCampaign?.drops?.single { it.id == previous.id }?.currentMinutes)
            assertTrue(api.claims.isEmpty())
        }
    }

    @Test fun `a filter change on the same broadcast requires fresh progress for the new reward`() = runBlocking {
        val settings = SettingsRepository(directory)
        val api = Streams()
        val first = game.drops.single()
        val next = first.copy(id = "next", name = "Different reward")
        api.inventory = listOf(game.copy(drops = listOf(first, next)))
        api.mining(settings) {
            snapshot.first { it.progressStatus == "confirmed" && it.activeDrop?.id == first.id }
            clock.set(start.plusSeconds(3))
            settings.update { it.copy(excludedRewardNames = listOf(first.name)) }
            val changed = snapshot.first { it.activeDrop?.id == next.id }
            assertEquals("not_checked", changed.progressStatus)
            assertEquals(primary.id, changed.currentChannel?.id)
            assertEquals(0, changed.activeDrop?.currentMinutes)
            assertEquals(1, api.polls.size)
            api.reported = next.id
            clock.set(start.plusSeconds(60))
            settings.update { it.copy(debugLogging = true) }
            val confirmed = snapshot.first { it.progressStatus == "confirmed" && it.activeDrop?.id == next.id }
            assertEquals(1, confirmed.activeDrop?.currentMinutes)
            assertEquals(1, api.reads.get())
        }
    }

    @Test fun `an unlinked completion cannot confirm an independent sibling`() = runBlocking {
        val api = Streams()
        val first = game.drops.single()
        val next = first.copy(id = "next")
        api.inventory = listOf(game.copy(linked = false, drops = listOf(first, next)))
        api.minutes = 60
        api.mining {
            val pending = snapshot.first { it.phase == RuntimePhase.Watching && it.activeDrop?.id == next.id }
            assertEquals("not_checked", pending.progressStatus)
            assertEquals(60, pending.activeCampaign!!.drops.first().currentMinutes)
            assertEquals(0, pending.activeDrop?.currentMinutes)
            assertTrue(api.claims.isEmpty())
        }
    }

    @Test fun `viewer changes preserve the broadcast but new priority work takes over`() = runBlocking {
        val settings = SettingsRepository(directory)
        settings.update { it.copy(selectedGamePriority = listOf("Preferred", game.gameName)) }
        val api = Streams()
        api.mining(settings) {
            snapshot.first { it.progressStatus == "confirmed" }
            api.channels = listOf(primary.copy(viewers = 10), backup)
            val stable = refreshAt(1, 2)
            assertEquals(primary.id, stable.currentChannel?.id)
            assertEquals(10, stable.currentChannel?.viewers)
            assertEquals("confirmed", stable.progressStatus)
            api.inventory = listOf(game, watchCampaign("new", "Preferred"))
            api.channels = listOf(backup.copy(game = "Preferred"))
            val promoted = refreshAt(2, 3)
            assertEquals("new", promoted.activeCampaign?.id)
            assertEquals("not_checked", promoted.progressStatus)
            while (api.polls.size < 2) delay(1)
            assertEquals(listOf(1 to 7L, 3 to 8L), api.polls.toList())
        }
    }

    @Test fun `a new TV completion refreshes immediately and waits for the real claim ID`() = runBlocking {
        val api = Streams()
        api.minutes = 60
        api.inventory = listOf(game.copy(publicCatalog = true))
        api.mining(tv = true) {
            snapshot.first { it.phase == RuntimePhase.Idle && it.progressStatus == "awaiting_claim_evidence" }
            assertEquals(2, api.reads.get())
            assertEquals(1, api.polls.size)
            assertTrue(api.claims.isEmpty())
            api.inventory = listOf(readyCampaign().copy(publicCatalog = true))
            assertTrue(refreshInventory())
            snapshot.first { it.dropsClaimedThisSession == 1 }
            assertEquals(listOf("instance"), api.claims.toList())
        }
    }

    @Test fun `a confirmed claim unlocks the next drop on the same watch without a reload`() = runBlocking {
        val api = Streams()
        val first = game.drops.single().copy(claimId = "first-instance")
        val next = first.copy(id = "next", claimId = null, preconditionDropIds = listOf(first.id))
        api.inventory = listOf(game.copy(drops = listOf(next, first)))
        api.minutes = 60
        api.mining {
            val watching = snapshot.first { it.phase == RuntimePhase.Watching && it.activeDrop?.id == next.id }
            assertEquals(listOf("first-instance"), api.claims.toList())
            assertEquals(1, api.reads.get())
            assertEquals(1, api.polls.size)
            assertEquals("not_checked", watching.progressStatus)
            assertTrue(watching.activeCampaign!!.drops.single { it.id == first.id }.isClaimed)
            assertNull(watching.activeDrop?.blockedReason)
        }
    }

    @Test fun `completion of another eligible campaign on the same stream is claimed without penalizing the channel`() = runBlocking {
        val api = Streams()
        val other = watchCampaign("other", game.gameName)
        api.inventory = listOf(game, other.copy(drops = listOf(other.drops.single().copy(claimId = "other-instance"))))
        api.reported = "other-drop"
        api.minutes = 60
        api.mining {
            val result = snapshot.first { it.dropsClaimedThisSession == 1 ||
                it.activity.any { item -> item.title == "Channel is progressing a campaign outside current settings" } }
            assertEquals(listOf("other-instance"), api.claims.toList())
            assertEquals(1, result.dropsClaimedThisSession)
            assertEquals(primary.id, snapshot.first { it.phase == RuntimePhase.Watching &&
                it.activeCampaign?.id == game.id && it.dropsClaimedThisSession == 1 }.currentChannel?.id)
        }
    }

    @Test fun `a mismatched live identity never supplies another channels broadcast`() = runBlocking {
        val api = Streams()
        api.status = primary.copy(id = 99, broadcastId = "unrelated")
        api.mining(statusInterval = Duration.ofSeconds(5)) {
            snapshot.first { it.progressStatus == "confirmed" }
            clock.set(start.plusSeconds(5))
            assertTrue(refreshInventory())
            val changed = snapshot.first { it.phase == RuntimePhase.Watching && it.currentChannel?.id == backup.id }
            assertEquals(backup.broadcastId, changed.currentChannel?.broadcastId)
            assertFalse(changed.channels.any { it.id == primary.id })
            assertEquals(1, api.polls.count { it.second == primary.id })
        }
    }

    @Test fun `empty game directory is shared only within one search across fallback groups`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val api = Streams()
            api.directoryClient = client(server)
            val other = watchCampaign("other", game.gameName).copy(linked = false)
            api.inventory = listOf(game, other)
            val slug = """{"data":{"game":{"slug":"status-game"}}}"""
            server.reply(slug)
            server.reply("""{"data":{"game":{"streams":{"edges":[]}}}}""")
            server.reply(slug)
            server.reply("""{"data":{"game":{"streams":{"edges":[{"node":{"id":"one","broadcaster":{"id":"7","login":"first"}}}]}}}}""")
            api.mining {
                snapshot.first { it.currentTask == "No fallback game has an eligible live channel" ||
                    it.phase == RuntimePhase.Watching }
                assertEquals(2, server.requestCount)
                assertTrue(refreshInventory())
                snapshot.first { it.progressStatus == "confirmed" }
                assertEquals(4, server.requestCount)
                assertEquals(listOf(2 to primary.id), api.polls.toList())
            }
        }
    }

    @Test fun `partial directory does not suppress the next campaign lookup`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val api = Streams()
            api.directoryClient = client(server)
            api.inventory = listOf(game, watchCampaign("other", game.gameName))
            api.reported = "other-drop"
            val slug = """{"data":{"game":{"slug":"status-game"}}}"""
            server.reply(slug)
            server.reply("""{"errors":[{"message":"Unavailable"}],"data":{"game":{"streams":{"edges":[]}}}}""")
            server.reply(slug)
            server.reply("""{"data":{"game":{"streams":{"edges":[{"node":{"id":"one","broadcaster":{"id":"7","login":"first"}}}]}}}}""")
            api.mining {
                val watched = snapshot.first { it.progressStatus == "confirmed" }
                assertEquals("other", watched.activeCampaign?.id)
                assertEquals(4, server.requestCount)
            }
        }
    }
}
