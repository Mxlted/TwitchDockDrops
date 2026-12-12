package com.nathan.twitchdropsminer.android.runtime

import app.twitchdockdrops.BrowserRenewalClient
import com.nathan.twitchdropsminer.android.data.local.*
import com.nathan.twitchdropsminer.android.data.model.*
import com.nathan.twitchdropsminer.android.data.twitch.*
import java.util.Base64
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.*
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer

class SessionRecoveryTest : RuntimeFixture() {
    @Test
    fun stoppedRestoreMustNotImportInventoryAfterIdentityMismatch(): Unit = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val store = sessionStore()
            val session = storedSession().copy(browserContext = renewableContext(true))
            store.saveTwitchSession(session)
            val before = java.nio.file.Files.readAllBytes(directory.resolve("session.enc"))
            val clientId = session.capabilities.oauthClientId
            server.reply("""{"user_id":"98765","client_id":"$clientId","expires_in":3600}""")
            server.inventory(item("true", reward("d", true, "null")))
            val miner = runtime(store, client(server))
            try {
                miner.bootstrap()
                withTimeout(3500) { miner.snapshot.first { it.health.validationIssue != null } }
                repeat(5) { miner.refreshInventory(); miner.checkSession() }
                withTimeoutOrNull(300) { miner.snapshot.first { it.claimRevision > 0 } }
                assertContentEquals(before, java.nio.file.Files.readAllBytes(directory.resolve("session.enc")))
                assertContains(miner.snapshot.value.health.validationIssue!!, "mismatch")
                val records = miner.claimHistoryJson()
                assertEquals(1, server.requestCount)
                assertFalse(records.contains("confirmed"))
            } finally { miner.stopMiningAndJoin(shutdown = true) }
        }
    }

    @Test
    fun mismatchSurvivesOfflineRetryUntilMatchingValidationInBothDirections(): Unit = runBlocking {
        for (active in listOf(false, true)) for (owner in listOf("12345", "98765")) {
            val other = if (owner == "12345") "98765" else "12345"
            val time = AtomicReference(Instant.now())
            val original = storedSession().copy(userId = owner)
            val store = sessionStore().also { it.saveTwitchSession(original) }
            val before = java.nio.file.Files.readAllBytes(directory.resolve("session.enc"))
            val prefs = SettingsRepository(directory).also { it.update { s -> s.copy(miningRequested = active) } }
            val calls = AtomicInteger()
            val reads = AtomicInteger()
            val claims = AtomicInteger()
            val notices = AtomicInteger()
            val api = object : TwitchApi by ReviewFixtureApi() {
                override suspend fun validateSession(session: StoredTwitchSession): ValidatedToken {
                    val id = when (calls.incrementAndGet()) {
                        1 -> other
                        2 -> throw java.io.IOException("offline")
                        else -> owner
                    }
                    return ValidatedToken(id, session.capabilities.oauthClientId)
                }
                override suspend fun fetchCampaignInventory(session: StoredTwitchSession): CampaignInventory {
                    reads.incrementAndGet()
                    return CampaignInventory(emptyList())
                }
                override suspend fun claimDrop(session: StoredTwitchSession, dropInstanceId: String): DropClaimResult {
                    claims.incrementAndGet()
                    return DropClaimResult(DropClaimOutcome.Claimed)
                }
            }
            val miner = runtime(store, api, prefs, clock = time::get, onClaimed = { _, _ -> notices.incrementAndGet() })
            try {
                miner.bootstrap()
                val blocked = withTimeout(3000) { miner.snapshot.first { it.currentTask == "Checking saved account" } }
                repeat(4) { miner.refreshInventory(); miner.checkSession() }
                delay(50)
                assertEquals(1, calls.get())
                time.set(blocked.health.nextValidationAt!!)
                miner.refreshInventory()
                val offline = withTimeout(3000) { miner.snapshot.first { it.health.nextValidationAt!! > time.get() } }
                assertContains(offline.health.validationIssue!!, "mismatch")
                assertEquals(2, calls.get())
                val alerts = app.twitchdockdrops.OperationalAlerts()
                for (elapsed in listOf(0L, 1800L, 3601L)) {
                    alerts.observe(offline, time.get().plusSeconds(elapsed)) { notices.incrementAndGet(); true }
                }
                assertEquals(0, reads.get() + claims.get() + notices.get())
                assertContentEquals(before, java.nio.file.Files.readAllBytes(directory.resolve("session.enc")))
                time.set(offline.health.nextValidationAt!!)
                miner.refreshInventory()
                val recovered = withTimeout(3000) { miner.snapshot.first { it.inventoryComplete && it.phase == RuntimePhase.Idle } }
                assertNull(recovered.health.validationIssue)
                assertEquals(active, recovered.miningActive)
                assertEquals(owner, recovered.account.userId)
                assertEquals(3, calls.get())
                assertEquals(1, reads.get())
            } finally { miner.stopMiningAndJoin(shutdown = true) }
        }
    }

    @Test
    fun lateInventoryCannotRecordClaimsAfterAnActiveAccountMismatch(): Unit = runBlocking {
        val time = AtomicReference(Instant.now())
        val store = sessionStore().also { it.saveTwitchSession(storedSession()) }
        val reads = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val api = object : TwitchApi by ReviewFixtureApi() {
            override suspend fun validateSession(session: StoredTwitchSession) =
                ValidatedToken(if (calls.incrementAndGet() == 1) session.userId else "98765", session.capabilities.oauthClientId)
            override suspend fun fetchCampaignInventory(session: StoredTwitchSession): CampaignInventory {
                reads.complete(Unit)
                withContext(NonCancellable) { release.await() }
                val c = readyCampaign()
                return CampaignInventory(listOf(c.copy(drops = listOf(c.drops.single().copy(isClaimed = true)))))
            }
        }
        val miner = runtime(store, api, clock = time::get)
        try {
            miner.startMining()
            withTimeout(2000) { reads.await() }
            time.updateAndGet { it.plusSeconds(61) }
            assertTrue(miner.checkSession())
            withTimeout(2000) { miner.snapshot.first { it.currentTask == "Checking saved account" } }
            release.complete(Unit)
            delay(80)
            assertFalse("confirmed" in miner.claimHistoryJson())
            assertFalse(miner.snapshot.value.miningActive)
            miner.resetSessionAndJoin()
            assertNull(store.twitchSession())
            assertFalse(miner.snapshot.value.account.isAuthenticated)
        } finally { release.complete(Unit); miner.stopMiningAndJoin(shutdown = true) }
    }

    @Test
    fun refreshAfterClockRepairOwnsOneMonitorAndOldRetryCannotUndoStopOrReplacement(): Unit = runBlocking {
        val time = AtomicReference(Instant.now().minusSeconds(125))
        val store = SecureSessionStore(directory, Base64.getEncoder().encodeToString(ByteArray(32)), time::get)
        store.saveTwitchSession(storedSession().copy(browserContext = renewableContext(true)))
        val bytes = java.nio.file.Files.readAllBytes(directory.resolve("session.enc"))
        val calls = AtomicInteger()
        val timer = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val api = object : TwitchApi by ReviewFixtureApi() {
            override suspend fun validateSession(session: StoredTwitchSession): ValidatedToken {
                calls.incrementAndGet()
                return ValidatedToken(session.userId, session.capabilities.oauthClientId)
            }
            override suspend fun fetchCampaignInventory(session: StoredTwitchSession) = CampaignInventory(emptyList())
        }
        val miner = runtime(store, api, clock = time::get, browserRenewal = { _, _ -> error("not due") },
            retryDelay = {
                timer.complete(Unit)
                try { awaitCancellation() } finally { cancelled.complete(Unit) }
            })
        try {
            miner.bootstrap()
            withTimeout(2000) { timer.await() }
            time.set(Instant.now())
            miner.refreshInventory()
            val ready = withTimeout(2000) { miner.snapshot.first { it.currentTask == "Inventory refreshed" } }
            withTimeout(2000) { cancelled.await() }
            assertNotNull(ready.health.validatedAt)
            assertNotNull(ready.health.nextRenewalAt)
            assertEquals("12345", ready.account.userId)
            assertEquals(1, calls.get())
            miner.startMining()
            miner.stopMining()
            miner.stopMiningAndJoin()
            val ticket = miner.startManagedBrowserAuthentication()
            assertFalse(miner.snapshot.value.account.isAuthenticated)
            miner.endManagedBrowserLogin(ticket)
            withTimeout(2000) { miner.snapshot.first { it.account.isAuthenticated && it.health.validatedAt != null } }
            assertFalse(miner.snapshot.value.miningRequested)
            assertFalse(SettingsRepository(directory).settings.value.miningRequested)
            assertContentEquals(bytes, java.nio.file.Files.readAllBytes(directory.resolve("session.enc")))
        } finally { miner.stopMiningAndJoin(shutdown = true) }
    }

    @Test
    fun clockRetryCannotStartWorkAfterShutdownOrTakeOverAReplacement(): Unit = runBlocking {
        for (replace in listOf(false, true)) {
            val time = AtomicReference(Instant.now().minusSeconds(125))
            val store = SecureSessionStore(directory, Base64.getEncoder().encodeToString(ByteArray(32)), time::get)
            store.saveTwitchSession(storedSession().copy(browserContext = renewableContext(true)))
            val before = java.nio.file.Files.readAllBytes(directory.resolve("session.enc"))
            val started = CompletableDeferred<Unit>()
            val cancelled = CompletableDeferred<Unit>()
            val calls = AtomicInteger()
            val api = object : TwitchApi by ReviewFixtureApi() {
                override suspend fun validateSession(session: StoredTwitchSession): ValidatedToken {
                    calls.incrementAndGet()
                    return ValidatedToken(session.userId, session.capabilities.oauthClientId)
                }
            }
            val miner = runtime(store, api, clock = time::get, retryDelay = { ms ->
                assertEquals(30_000, ms)
                started.complete(Unit)
                try { awaitCancellation() } finally { cancelled.complete(Unit) }
            })
            try {
                miner.bootstrap()
                withTimeout(2000) { started.await() }
                time.set(Instant.now())
                if (replace) miner.startManagedBrowserAuthentication()
            } finally { miner.stopMiningAndJoin(shutdown = true) }
            withTimeout(2000) { cancelled.await() }
            assertContentEquals(before, java.nio.file.Files.readAllBytes(directory.resolve("session.enc")))
            assertEquals(0, calls.get())
        }
    }

    @Test
    fun tvRotationMustHonorValidatedExpiryIfExchangeLifetimeIsUnknown(): Unit = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val transport = client(server)
            val old = storedSession().copy(clientId = TwitchTvClientId, refreshToken = "original", tokenExpiresAt = Instant.now().plusSeconds(90))
            val store = sessionStore().also { it.saveTwitchSession(old) }
            server.reply("""{"access_token":"second","refresh_token":"rotated"}""")
            server.reply("""{"user_id":"12345","client_id":"$TwitchTvClientId","expires_in":90}""")
            server.reply("""{"data":{"currentUser":{"inventory":{"dropCampaignsInProgress":[],"gameEventDrops":[]}}}}""")
            val api = object : TwitchApi by ReviewFixtureApi() {
                override suspend fun fetchCampaignInventory(session: StoredTwitchSession) = CampaignInventory(emptyList())
                override suspend fun refreshTvSession(session: StoredTwitchSession) = transport.refreshTvSession(session)
                override suspend fun validateDropsAccess(session: StoredTwitchSession) = transport.validateDropsAccess(session)
            }
            val miner = runtime(store, api)
            try {
                miner.bootstrap()
                val health = withTimeout(3000) { miner.snapshot.first { it.health.renewedAt != null && it.currentTask == "Inventory refreshed" } }.health

                val expires = assertNotNull(health.oauthExpiresAt)
                assertTrue(expires in Instant.now().plusSeconds(80)..Instant.now().plusSeconds(91))
                assertEquals(expires, health.nextValidationAt)
                val saved = assertNotNull(sessionStore().twitchSession())
                assertEquals("rotated", saved.refreshToken)
                assertEquals(expires, saved.tokenExpiresAt)
            } finally { miner.stopMiningAndJoin(shutdown = true) }
            val saved = assertNotNull(sessionStore().twitchSession())
            val expires = assertNotNull(saved.tokenExpiresAt)
            val restarted = runtime(sessionStore(), api)
            try {
                restarted.bootstrap()
                val state = withTimeout(2000) { restarted.snapshot.first {
                    it.health.nextRenewalAt == saved.renewedAt!!.plusSeconds(30) && it.health.validatedAt != null
                } }
                assertEquals(expires, state.health.oauthExpiresAt)
                assertEquals(expires, state.health.nextValidationAt)
                assertEquals(3, server.requestCount)
            } finally { restarted.stopMiningAndJoin(shutdown = true) }
        }
    }

    @Test
    fun rotationUsesEarlierCredibleLifetimeAndBoundsRapidReissue() = runBlocking {
        for ((exchange, verified) in listOf(600L to 90L, 90L to 600L, 600L to 5L)) {
            val time = Instant.now()
            val old = storedSession().copy(clientId = TwitchTvClientId, refreshToken = "first", tokenExpiresAt = time)
            val store = sessionStore().also { it.saveTwitchSession(old) }
            val grants = AtomicInteger()
            val api = object : TwitchApi by ReviewFixtureApi() {
                override suspend fun fetchCampaignInventory(session: StoredTwitchSession) = CampaignInventory(emptyList())
                override suspend fun refreshTvSession(session: StoredTwitchSession): StoredTwitchSession {
                    grants.incrementAndGet()
                    return session.copy(accessToken = "second", refreshToken = "second", tokenExpiresAt = time.plusSeconds(exchange))
                }
                override suspend fun validateDropsAccess(session: StoredTwitchSession) = ValidatedToken(
                    session.userId, TwitchTvClientId, expiresAt = time.plusSeconds(verified))
            }
            val miner = runtime(store, api, clock = { time })
            try {
                miner.bootstrap()
                val state = withTimeout(3000) { miner.snapshot.first {
                    it.health.renewedAt != null && it.health.nextRenewalAt == time.plusSeconds(30)
                } }
                val expiry = time.plusSeconds(minOf(exchange, verified))
                assertEquals(expiry, state.health.oauthExpiresAt)
                assertEquals(expiry, sessionStore().twitchSession()?.tokenExpiresAt)
                assertEquals(1, grants.get())
            } finally { miner.stopMiningAndJoin(shutdown = true) }
        }
    }

    @Test
    fun clockRepairBeforeRestoreTimerMustBindAccountBeforeStarting(): Unit = runBlocking {
        val clock = AtomicReference(Instant.now().minusSeconds(125))
        val store = SecureSessionStore(directory, Base64.getEncoder().encodeToString(ByteArray(32)), clock::get)
        store.saveTwitchSession(storedSession().copy(browserContext = renewableContext(true)))
        val reads = AtomicInteger()
        val api = object : TwitchApi by ReviewFixtureApi() {
            override suspend fun fetchCampaignInventory(session: StoredTwitchSession): CampaignInventory {
                reads.incrementAndGet()
                return CampaignInventory(emptyList())
            }
        }
        val miner = runtime(store, api, clock = clock::get)
        try {
            miner.bootstrap()
            assertFalse(miner.snapshot.value.account.isAuthenticated)
            clock.set(Instant.now())
            miner.startMining()
            val s = withTimeout(2000) { miner.snapshot.first { it.phase == RuntimePhase.Idle && reads.get() > 0 } }
            assertEquals("12345", s.account.userId)
            assertTrue(s.account.isAuthenticated)
            assertNotNull(s.health.validatedAt)
            assertEquals("docker_sdk", s.health.renewalMode)
        } finally { miner.stopMiningAndJoin(shutdown = true) }
    }

    @Test
    fun uncertainTvExchangeMustNotAdvertiseRestartRenewal(): Unit = runBlocking {
        val store = sessionStore()
        val original = storedSession().copy(clientId = TwitchTvClientId, refreshToken = "original", tokenExpiresAt = Instant.now().plusSeconds(5000))
        store.saveTwitchSession(original)
        store.checkpointTv(SessionRecord(original, rotating = true))
        val grants = AtomicInteger()
        val api = object : TwitchApi by ReviewFixtureApi() {
            override suspend fun refreshTvSession(session: StoredTwitchSession): StoredTwitchSession {
                grants.incrementAndGet()
                error("A consumed grant cannot be retried")
            }
            override suspend fun fetchCampaignInventory(session: StoredTwitchSession) = CampaignInventory(emptyList())
        }
        val miner = runtime(store, api)
        try {
            miner.bootstrap()
            val s = withTimeout(3000) { miner.snapshot.first { it.account.reconnectRequired } }
            assertFalse(s.health.restartCapable)
            assertEquals(0, grants.get())
            val saved = assertNotNull(sessionStore().readRecord())
            assertTrue(saved.rotating)
            assertNull(saved.candidate)
            assertEquals(original, saved.accepted)
        } finally { miner.stopMiningAndJoin(shutdown = true) }
    }

    @Test
    fun checkDoesNotExpireCredentialsOnBadNetwork(): Unit = runBlocking {
        val store = sessionStore().also { it.saveTwitchSession(storedSession()) }
        val calls = AtomicInteger()
        val api = object : TwitchApi by ReviewFixtureApi() {
            override suspend fun validateSession(session: StoredTwitchSession): ValidatedToken {
                calls.incrementAndGet()
                throw TwitchApiException(TwitchApiErrorType.Network, "Offline")
            }
            override suspend fun fetchCampaignInventory(session: StoredTwitchSession) = CampaignInventory(emptyList())
        }
        val miner = runtime(store, api)
        try {
            miner.bootstrap()
            withTimeout(3000) { miner.snapshot.first { it.health.validationIssue != null } }
            repeat(5) { miner.checkSession() }
            delay(100)
            assertEquals(1, calls.get())
            assertEquals(storedSession(), store.twitchSession())
        } finally { miner.stopMiningAndJoin(shutdown = true) }
    }

    @Test
    fun oldTvVerificationTimeoutCannotCloseTheReplacementAttempt(): Unit = runBlocking {
        val store = sessionStore()
        val entered = CompletableDeferred<Unit>()
        val returned = CompletableDeferred<Unit>()
        val attempts = AtomicInteger()
        val api = object : TwitchApi by ReviewFixtureApi() {
            override suspend fun requestDeviceCode(deviceId: String) = DeviceAuthorization("private",
                "code-${attempts.incrementAndGet()}", "https://www.twitch.tv/activate", Instant.now().plusSeconds(90), 1)
            override suspend fun pollDeviceToken(deviceCode: String, deviceId: String): DeviceTokenPollResult {
                if (attempts.get() > 1) return DeviceTokenPollResult.AuthorizationPending
                return DeviceTokenPollResult.Authorized(TokenResponse("fixture", "replacement", Instant.now().plusMillis(550)))
            }
            override suspend fun validateAccessToken(accessToken: String) = ValidatedToken("12345", TwitchTvClientId)
            override suspend fun validateTvAccountInventory(session: StoredTwitchSession) {
                entered.complete(Unit)
                withContext(NonCancellable) { delay(750); returned.complete(Unit) }
            }
        }
        val miner = runtime(store, api, tvAuthenticationApi = api)
        try {
            miner.startTvAuthentication()
            withTimeout(3500) { entered.await() }
            val first = miner.snapshot.value
            assertNotNull(first.account.verificationExpiresAt)
            miner.startTvAuthentication()
            val second = withTimeout(2500) { miner.snapshot.first { it.account.oauthCode == "code-2" } }
            withTimeout(2000) { returned.await() }
            delay(50)
            assertNull(miner.tvApprovalAccount(first.loginAttempt!!))
            assertEquals(second.account, miner.tvApprovalAccount(second.loginAttempt!!))
            assertNull(second.account.verificationExpiresAt)
            assertNull(store.twitchSession())
        } finally { miner.stopMiningAndJoin(shutdown = true) }
    }

    @Test
    fun workerThrottleControlsTheNextIssuanceAndResetCancelsTheWait(): Unit = runBlocking {
        MockWebServer().use { server ->
            val clock = AtomicReference(Instant.now())
            val issued = java.util.concurrent.CopyOnWriteArrayList<Instant>()
            val hints = listOf("15", "600", "15", "null", "\"bad\"", "999999999")
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                private var id = ""
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                    val body = when (request.path) {
                        "/renew" -> {
                            id = Json.parseToJsonElement(request.body.readUtf8()).jsonObject.getValue("id").jsonPrimitive.content
                            issued.add(clock.get())
                            "{}"
                        }
                        "/status" -> """{"id":"$id","state":"failed","error":"rate_limited","private":"never-forward","retryAfterSeconds":${hints[issued.lastIndex]}}"""
                        "/release" -> "{}"
                        else -> error("Unexpected request")
                    }
                    return MockResponse().setBody(body)
                }
            }
            server.start()
            val store = sessionStore().also { it.saveTwitchSession(storedSession().copy(browserContext = renewableContext())) }
            val waits = kotlinx.coroutines.channels.Channel<Pair<Long, CompletableDeferred<Unit>>>(1)
            val cancelled = CompletableDeferred<Unit>()
            BrowserRenewalClient(server.port).use { bridge ->
                val miner = runtime(store, ReviewFixtureApi(), clock = clock::get,
                    browserRenewal = { context, user -> bridge.renew(context, user) },
                    retryDelay = { millis ->
                        val release = CompletableDeferred<Unit>()
                        waits.send(millis to release)
                        try { release.await() } finally { if (!release.isCompleted) cancelled.complete(Unit) }
                    })
                try {
                    miner.bootstrap()
                    withTimeout(7000) {
                        for ((index, seconds) in listOf(15L, 600L, 60L, 120L, 240L, 604800L).withIndex()) {
                            val (millis, release) = waits.receive()
                            assertEquals(seconds * 1000, millis)
                            assertEquals(index + 1, issued.size)
                            assertEquals(clock.get(), issued.last())
                            val due = clock.get().plusSeconds(seconds)
                            val state = miner.snapshot.first { it.health.nextRenewalAt == due }
                            assertFalse(state.toString().contains("never-forward"))
                            if (index == hints.lastIndex) {
                                miner.resetSessionAndJoin()
                                cancelled.await()
                                assertNull(store.twitchSession())
                            } else {
                                clock.set(due)
                                release.complete(Unit)
                            }
                        }
                    }
                    assertEquals(hints.size * 3, server.requestCount)
                } finally { miner.stopMiningAndJoin(shutdown = true) }
            }
        }
    }

    @Test
    fun activeBrowserRecoveryHonorsBothStartAndStop(): Unit = runBlocking {
        for (stop in listOf(false, true)) MockWebServer().use { server ->
            server.start()
            val api = client(server)
            val context = BrowserSessionContext.parse(JsonObject(renewableContext().toJson() +
                ("expires_at" to JsonPrimitive(Instant.now().plusSeconds(1800).epochSecond))))
            val original = storedSession().copy(browserContext = context, deviceId = context.deviceId)
            val store = sessionStore().also { it.saveTwitchSession(original) }
            val settings = SettingsRepository(directory).also { it.update { s -> s.copy(miningRequested = true) } }
            val clientId = original.capabilities.oauthClientId
            val valid = """{"user_id":"12345","client_id":"$clientId","expires_in":7200}"""
            server.reply(valid)
            server.reply("""{"errors":[{"message":"failed integrity check"}]}""")
            server.reply(valid)
            server.reply(valid)
            server.inventory("")
            server.inventory("")
            val release = CompletableDeferred<Unit>()
            val entered = CompletableDeferred<Unit>()
            val issued = AtomicInteger()
            val miner = runtime(store, api, settings, browserRenewal = {_, _ ->
                issued.incrementAndGet()
                entered.complete(Unit)
                release.await()
                renewableContext(true)
            })
            try {
                miner.bootstrap()
                withTimeout(3500) { entered.await() }
                withTimeout(3500) { miner.snapshot.first { it.account.browserProofExpired } }
                if (stop) {
                    assertTrue(miner.stopMining())
                    withTimeout(3500) { miner.snapshot.first { !it.miningRequested && !it.miningActive } }
                }
                release.complete(Unit)
                val s = withTimeout(3500) { miner.snapshot.first { it.health.renewedAt != null && it.inventoryComplete &&
                    it.phase == RuntimePhase.Idle && !it.account.browserProofExpired } }
                assertEquals(1, issued.get())
                assertEquals(!stop, s.miningActive)
                assertEquals(!stop, SettingsRepository(directory).settings.value.miningRequested)
                assertTrue(s.account.isAuthenticated)
            } finally { release.complete(Unit); miner.stopMiningAndJoin(shutdown = true) }
        }
    }
}
