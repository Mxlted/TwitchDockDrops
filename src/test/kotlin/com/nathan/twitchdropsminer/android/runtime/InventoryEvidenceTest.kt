package com.nathan.twitchdropsminer.android.runtime

import com.nathan.twitchdropsminer.android.data.local.*
import com.nathan.twitchdropsminer.android.data.model.*
import com.nathan.twitchdropsminer.android.data.twitch.*
import java.time.Instant
import java.util.concurrent.atomic.*
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer

class InventoryEvidenceTest : RuntimeFixture() {
    @Test
    fun malformedClaimIdMustNotClearPendingIntent(): Unit = runBlocking {
        val campaign = readyCampaign()
        val drop = campaign.drops.single()
        val now = AtomicReference(Instant.now())
        val history = ClaimHistoryStore(directory, now = now::get)
        history.begin("12345", campaign, drop)
        now.updateAndGet { it.plusSeconds(301) }
        MockWebServer().use { server ->
            server.start()
            server.inventory(item("true", reward(drop.id, false, "false")))
            val loaded = client(server).fetchCampaignInventory(storedSession())
            val parsed = loaded.campaigns.single()
            history.reconcile("12345", loaded.campaigns)
            assertTrue(loaded.isPartial)
            assertIs<DropClaimPreparation.NotClaimable>(DropClaimResolver.prepare(storedSession(), parsed, parsed.drops.single()))
            assertTrue(ClaimHistoryStore(directory).suppressed("12345", campaign.id, drop.id))
        }
    }

    @Test
    fun conflictingPrerequisiteMustNotUnlockAnotherClaim(): Unit = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val before = reward("prereq", false, "null")
            val after = reward("prereq", true, "null")
            val successor = reward("child", false, "\"ready\"", ""","preconditionDrops":[{"id":"prereq"}]""")
            server.inventory(item("true", "$before,$after,$successor"))
            val data = client(server).fetchCampaignInventory(storedSession())
            val campaign = data.campaigns.single().withRewardEligibility(AppSettings())
            val actions = campaign.claimableDropsInEarningOrder().map { it.id }
            val history = ClaimHistoryStore(directory)
            history.reconcile("12345", data.campaigns)
            assertTrue(data.isPartial)
            assertFalse("confirmed" in history.view("12345"))
            assertFalse("child" in actions)
        }
    }

    @Test
    fun conflictingCampaignLinksMustNotAuthorizeAClaim(): Unit = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val drop = reward("game-drop", false, "\"instance\"")
            server.inventory(item("true", drop) + "," + item("false", drop))
            val data = client(server).fetchCampaignInventory(storedSession())
            val actions = data.campaigns.flatMap { it.withRewardEligibility(AppSettings()).claimableDropsInEarningOrder() }
            assertTrue(data.isPartial)
            assertTrue(actions.isEmpty())
        }
    }

    @Test
    fun malformedSummaryStatusIsNotEmptyInventory(): Unit = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.reply("""{"data":{"currentUser":{"inventory":{"dropCampaignsInProgress":[],"gameEventDrops":[]}}}}""")
            server.reply("""{"data":{"currentUser":{"dropCampaigns":[{"id":"game","status":false}]}}}""")
            val data = runCatching { client(server).fetchCampaignInventory(storedSession()) }.getOrNull()
            assertTrue(data == null || data.isPartial)
        }
    }

    @Test
    fun partialErrorOnPrerequisitesMustBlockAffectedMutation(): Unit = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val s = storedSession().copy(browserContext = renewableContext(true))
            val store = sessionStore().also { it.saveTwitchSession(s) }
            val prefs = SettingsRepository(directory)
            prefs.update { it.copy(miningRequested = true) }
            val clientId = s.capabilities.oauthClientId
            server.reply("""{"user_id":"12345","client_id":"$clientId","expires_in":3600}""")
            val campaign = item("true", reward("dependent", false, "null", ""","preconditionDrops":null"""))
            server.reply("""{"errors":[{"message":"fixture failure","path":["currentUser","inventory","dropCampaignsInProgress",0,"timeBasedDrops",0,"preconditionDrops"]}],"data":{"currentUser":{"inventory":{"dropCampaignsInProgress":[$campaign],"gameEventDrops":[]}}}}""")
            server.reply("""{"data":{"currentUser":{"dropCampaigns":[]}}}""")
            server.inventory(item("true", reward("dependent", false, "\"fresh-id\"")))
            server.reply("""{"data":{"claimDropRewards":{"status":"ELIGIBLE_FOR_ALL"}}}""")
            val miner = runtime(store, client(server), prefs)
            try {
                miner.bootstrap()
                val snap = withTimeout(3500) { miner.snapshot.first { it.phase == RuntimePhase.Idle && it.campaigns.isNotEmpty() } }
                val requests = List(server.requestCount) { server.takeRequest().body.readUtf8() }
                val claims = requests.filter { it.contains("DropsPage_ClaimDropRewards") }
                assertFalse(snap.inventoryComplete)
                assertTrue(claims.isEmpty())
                assertFalse("confirmed" in miner.claimHistoryJson())
                assertTrue(miner.refreshInventory())
                withTimeout(3500) { miner.snapshot.first { it.inventoryComplete && it.dropsClaimedThisSession == 1 } }
                val recovery = List(server.requestCount - requests.size) { server.takeRequest().body.readUtf8() }
                val mutation = recovery.single { "DropsPage_ClaimDropRewards" in it }
                assertContains(mutation, "fresh-id")
                assertContains(ClaimHistoryStore(directory).view(s.userId), "confirmed")
            } finally { miner.stopMiningAndJoin(shutdown = true) }
        }
    }

    @Test
    fun failedFieldsStayLocalAndRecoveryReenablesOnlyFreshClaims(): Unit = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val api = client(server)
            val broken = reward("bad", true, "null")
            val child = reward("child", true, "null", ""","preconditionDrops":[{"id":"bad"}]""")
            val valid = reward("valid", false, "\"verified\"")
            val row = item("true", "$broken,$child,$valid")
            suspend fun load(error: String): CampaignInventory {
                server.reply("""{"errors":[$error],"data":{"currentUser":{"inventory":{"dropCampaignsInProgress":[$row],"gameEventDrops":[]}}}}""")
                server.reply("""{"data":{"currentUser":{"dropCampaigns":[]}}}""")
                return api.fetchCampaignInventory(storedSession())
            }
            val history = ClaimHistoryStore(directory)
            val local = load("""{"path":["currentUser","inventory","dropCampaignsInProgress",0,"timeBasedDrops",0,"preconditionDrops"]}""")
            assertTrue(local.isPartial)
            assertEquals(listOf("valid"), local.campaigns.single().claimableDropsFor(storedSession()).map { it.id })
            history.reconcile("12345", local.campaigns)
            assertFalse("confirmed" in history.view("12345"))
            for (error in listOf("{}", """{"path":["unknown"]}""", """{"path":["currentUser","inventory","dropCampaignsInProgress",44]}""")) {
                val uncertain = load(error)
                assertTrue(uncertain.isPartial)
                assertTrue(uncertain.campaigns.none { it.claimableDropsFor(storedSession()).isNotEmpty() })
                history.reconcile("12345", uncertain.campaigns)
                assertFalse("confirmed" in history.view("12345"))
            }
            val recovered = load("")
            assertFalse(recovered.isPartial)
            history.reconcile("12345", recovered.campaigns)
            assertTrue(ClaimHistoryStore(directory).suppressed("12345", "game", "child"))
            server.inventory("")
            val empty = api.fetchCampaignInventory(storedSession())
            assertFalse(empty.isPartial)
            assertTrue(empty.campaigns.isEmpty())
        }
    }

    @Test
    fun reversedDuplicatesAndConflictingProjectionsDoNotAuthorizeWork(): Unit = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val api = client(server)
            val a = reward("p", true, "null")
            val b = reward("p", false, "\"id\"")
            val child = reward("child", false, "\"child\"", ""","preconditionDrops":[{"id":"p"}]""")
            val linked = item("true", b)
            val unlinked = item("false", b)
            val other = linked.replace("\"game\"", "\"other\"")
            for (rows in listOf(item("true", "$a,$b,$child"), "$unlinked,$linked", "$linked,$other")) {
                server.inventory(rows)
                val data = api.fetchCampaignInventory(storedSession())
                assertTrue(data.isPartial)
                assertTrue(data.campaigns.none { it.claimableDropsFor(storedSession()).isNotEmpty() })
                ClaimHistoryStore(directory).reconcile("12345", data.campaigns)
                assertFalse("confirmed" in ClaimHistoryStore(directory).view("12345"))
            }
            server.reply("""{"data":{"currentUser":{"inventory":{"dropCampaignsInProgress":[$linked],"gameEventDrops":[]}}}}""")
            server.reply("""{"data":{"currentUser":{"dropCampaigns":[$unlinked]}}}""")
            val data = api.fetchCampaignInventory(storedSession())
            assertTrue(data.isPartial)
            assertTrue(data.campaigns.none { it.claimableDropsFor(storedSession()).isNotEmpty() })
        }
    }

    @Test
    fun detailErrorsAndMalformedJoinsPreservePendingHistoryWhileIndependentRowsRecover(): Unit = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val api = client(server)
            val source = readyCampaign()
            val id = source.drops.single().id
            val clock = AtomicReference(Instant.now())
            val history = ClaimHistoryStore(directory, now = clock::get)
            history.begin("12345", source, source.drops.single())
            clock.updateAndGet { it.plusSeconds(301) }
            val dependent = reward(id, false, "\"instance\"")
            val clean = item("true", "$dependent," + reward("ok", false, "\"other\""))
            val summary = """{"id":"game","status":"ACTIVE"}"""
            suspend fun load(detail: String, error: String = ""): CampaignInventory {
                server.reply("""{"data":{"currentUser":{"inventory":{"dropCampaignsInProgress":[$clean],"gameEventDrops":[]}}}}""")
                server.reply("""{"data":{"currentUser":{"dropCampaigns":[$summary]}}}""")
                server.reply("""{"errors":[$error],"data":{"user":{"dropCampaign":$detail}}}""")
                return api.fetchCampaignInventory(storedSession())
            }
            val failure = """{"path":["user","dropCampaign","timeBasedDrops",0,"preconditionDrops"]}"""
            val local = load(clean, failure)
            assertTrue(local.isPartial)
            assertEquals(listOf("ok"), local.campaigns.single().claimableDropsFor(storedSession()).map { it.id })
            for (data in listOf(local, load(clean.replace("\"instance\"", "false")),
                load(clean.replace("\"ACTIVE\"", "false")), load(clean.replace("\"game\"", "\"different\"")))) {
                assertTrue(data.isPartial)
                history.reconcile("12345", data.campaigns)
                assertTrue(ClaimHistoryStore(directory).suppressed("12345", "game", id))
            }
            val joined = load(clean.replace("\"id\":\"$id\"", "\"id\":\"$id\",\"preconditionDrops\":[{\"id\":\"ok\"}]"))
            assertEquals(listOf("ok"), joined.campaigns.single().claimableDropsFor(storedSession()).map { it.id })
            history.reconcile("12345", joined.campaigns)
            assertTrue(ClaimHistoryStore(directory).suppressed("12345", "game", id))
            val recovered = load(clean)
            assertFalse(recovered.isPartial)
            history.reconcile("12345", recovered.campaigns)
            assertFalse(ClaimHistoryStore(directory).suppressed("12345", "game", id))
        }
    }

    @Test
    fun tvDeferralCannotCrossAValidatedAccountSwitch(): Unit = runBlocking {
        val tv = storedSession().copy(clientId = TwitchTvClientId, refreshToken = "original")
        val store = sessionStore().also { it.saveTwitchSession(tv) }
        val users = java.util.concurrent.CopyOnWriteArrayList<String>()
        val api = object : TwitchApi by ReviewFixtureApi() {
            override suspend fun requestDeviceCode(deviceId: String) = DeviceAuthorization(
                "private", "CODE", "https://www.twitch.tv/activate", Instant.now().plusSeconds(90), 1)
            override suspend fun pollDeviceToken(deviceCode: String, deviceId: String) =
                DeviceTokenPollResult.Authorized(TokenResponse("next", "new-refresh", Instant.now().plusSeconds(3600)))
            override suspend fun validateAccessToken(accessToken: String) = ValidatedToken("98765", TwitchTvClientId)
            override suspend fun validateTvAccountInventory(session: StoredTwitchSession) = Unit
            override suspend fun fetchCampaignInventory(session: StoredTwitchSession) =
                CampaignInventory(listOf(readyCampaign().copy(publicCatalog = true, linked = false, linkStatusKnown = false)),
                    publicCatalog = true)
            override suspend fun claimDrop(session: StoredTwitchSession, dropInstanceId: String): DropClaimResult {
                users.add(session.userId)
                return DropClaimResult(DropClaimOutcome.WaitingForLink)
            }
        }
        val miner = runtime(store, api, tvAuthenticationApi = api)
        try {
            miner.startMining()
            withTimeout(3000) { miner.snapshot.first { users.size == 1 && it.phase == RuntimePhase.Idle } }
            miner.startTvAuthentication()
            withTimeout(5000) { miner.snapshot.first { it.account.userId == "98765" && users.size == 2 } }
            assertEquals(listOf("12345", "98765"), users)
        } finally { miner.stopMiningAndJoin(shutdown = true) }
    }

    @Test
    fun ambiguousClaimReconciliationMustRemainIdempotent(): Unit = runBlocking {
        val campaign = readyCampaign()
        val drop = campaign.drops.single()
        val notifications = AtomicInteger()
        val history = ClaimHistoryStore(directory, onClaimed = {_, _ -> notifications.incrementAndGet()})
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0"))
            server.reply("""{"data":{"claimDropRewards":{"status":"DROP_INSTANCE_ALREADY_CLAIMED"}}}""")
            val handler = DropClaimHandler(client(server), history = history)
            val s = storedSession()
            handler.claim(s, campaign, drop)
            handler.claim(s, campaign, drop)
            val pending = history.view(s.userId)
            assertTrue(pending.contains("pending"))
            repeat(2) { handler.reconcile(s, listOf(campaign.copy(drops = listOf(drop.copy(isClaimed = true, canClaim = false))))) }
            handler.claim(s, campaign, drop)
            val rows = Json.parseToJsonElement(history.view(s.userId)).jsonObject.getValue("records").jsonArray
            assertEquals(1, server.requestCount)
            assertEquals(1, notifications.get())
            assertEquals(1, rows.size)
            assertEquals("confirmed", rows.single().jsonObject["state"]?.jsonPrimitive?.content)
        }
    }

    @Test
    fun unknownTvLinkMustNotReuseABlockedOpportunity(): Unit = runBlocking {
        val tv = storedSession().copy(clientId = TwitchTvClientId)
        val campaign = readyCampaign().copy(publicCatalog = true)
        val ready = campaign.drops.single()
        val calls = AtomicInteger()
        val handler = DropClaimHandler(object : TwitchApi by ReviewFixtureApi() {
            override suspend fun claimDrop(session: StoredTwitchSession, dropInstanceId: String): DropClaimResult {
                calls.incrementAndGet()
                return DropClaimResult(DropClaimOutcome.WaitingForLink)
            }
        })
        handler.claim(tv, campaign, ready)
        val incomplete = ready.copy(claimId = null, claimEvidenceKnown = true)
        val linked = campaign.copy(drops = listOf(incomplete))
        assertTrue(DropClaimResolver.prepare(tv, linked, incomplete) is DropClaimPreparation.NotClaimable)
        handler.reconcile(tv, listOf(linked))
        val unknown = campaign.copy(linked = false, linkStatusKnown = false)
        handler.reconcile(tv, listOf(unknown))
        handler.claim(tv.copy(accessToken = "renewed"), unknown, ready)
        assertEquals(1, calls.get())
        handler.reconcile(tv, listOf(campaign))
        handler.claim(tv, campaign, ready)
        assertEquals(2, calls.get())
    }

    @Test
    fun completeTvRuntimeMustWaitForLinkAndClaimIdTogether(): Unit = runBlocking {
        val session = storedSession().copy(clientId = TwitchTvClientId)
        val store = sessionStore().also { it.saveTwitchSession(session) }
        val settings = SettingsRepository(directory).also { it.update { saved -> saved.copy(miningRequested = true) } }
        val campaign = readyCampaign().copy(publicCatalog = true)
        val calls = AtomicInteger()
        val reads = AtomicInteger()
        val api = object : TwitchApi by ReviewFixtureApi() {
            override suspend fun fetchCampaignInventory(session: StoredTwitchSession): CampaignInventory {
                val c = when (reads.incrementAndGet()) {
                    1 -> campaign
                    2 -> campaign.copy(drops = listOf(campaign.drops.single().copy(claimId = null)))
                    3 -> campaign.copy(linked = false, linkStatusKnown = false)
                    else -> campaign
                }
                return CampaignInventory(listOf(c), publicCatalog = true)
            }
            override suspend fun claimDrop(session: StoredTwitchSession, dropInstanceId: String): DropClaimResult {
                calls.incrementAndGet()
                return DropClaimResult(DropClaimOutcome.WaitingForLink)
            }
        }
        val miner = runtime(store, api, settings)
        try {
            miner.bootstrap()
            withTimeout(3000) { miner.snapshot.first { calls.get() == 1 && it.phase == RuntimePhase.Idle } }
            miner.refreshInventory()
            withTimeout(3000) { miner.snapshot.first { reads.get() >= 2 && it.phase == RuntimePhase.Idle && it.campaigns.single().linked } }
            miner.refreshInventory()
            withTimeout(3000) { miner.snapshot.first { reads.get() >= 3 && it.phase == RuntimePhase.Idle } }
            assertEquals(1, calls.get())
            miner.refreshInventory()
            withTimeout(3000) { miner.snapshot.first { reads.get() >= 4 && calls.get() == 2 && it.phase == RuntimePhase.Idle } }
            assertEquals(2, calls.get())
        } finally { miner.stopMiningAndJoin(shutdown = true) }
    }
}
