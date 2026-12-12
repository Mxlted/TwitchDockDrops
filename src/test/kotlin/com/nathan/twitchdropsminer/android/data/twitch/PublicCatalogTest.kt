package com.nathan.twitchdropsminer.android.data.twitch

import com.nathan.twitchdropsminer.android.data.model.*
import com.nathan.twitchdropsminer.android.runtime.*
import java.time.Instant
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.mockwebserver.*
import kotlin.test.*

class PublicCatalogTest {
    @org.junit.jupiter.api.io.TempDir lateinit var directory: java.nio.file.Path
    private val now = Instant.now()
    private val session = StoredTwitchSession("private-access", "42", "private-device", now,
        clientId = TwitchTvClientId, refreshToken = "private-refresh")
    private fun response(body: String) = MockResponse().setBody(body).setHeader("Content-Type", "application/json")
    private fun record(id: String = "campaign", minutes: Int? = null): JsonObject = Json.parseToJsonElement("""{
        "id":"$id","name":"Campaign","status":"ACTIVE","startAt":"${now.minusSeconds(43200)}","endAt":"${now.plusSeconds(129600)}",
        "game":{"id":"1","displayName":"Game"},"allow":{"isEnabled":false},"accountLinkURL":"https://example.com/link",
        "self":{"isAccountConnected":true},
        "timeBasedDrops":[{"id":"drop","name":"Reward","requiredMinutesWatched":60,"requiredSubs":0,
        "startAt":"${now.minusSeconds(43200)}","endAt":"${now.plusSeconds(129600)}","preconditionDrops":null,
        "benefitEdges":[{"benefit":{"id":"benefit","name":"Item","distributionType":"BADGE"}}]
        ${minutes?.let { ",\"self\":{\"currentMinutesWatched\":$it,\"isClaimed\":false,\"dropInstanceID\":\"private-claim\"}" }.orEmpty()}}]}""").jsonObject
    private fun feed(vararg records: JsonObject, time: Instant = now) = buildJsonObject {
        put("refreshedAt", time.toString()); put("games", buildJsonArray {
            add(buildJsonObject { put("gameBoxArtURL", "https://example.com/art"); put("rewards", JsonArray(records.toList())) })
        }) }.toString()
    private fun inventory(vararg records: JsonObject) = Json.parseToJsonElement(
        """{"data":{"currentUser":{"inventory":{"dropCampaignsInProgress":${JsonArray(records.toList())},"gameEventDrops":[]}}}}""").jsonObject
    private fun api(twitch: MockWebServer, catalog: MockWebServer, client: OkHttpClient = OkHttpClient()) = TwitchApiClient(client,
        gqlEndpoint = twitch.url("/gql").toString(), oauthBaseUrl = twitch.url("/").toString(),
        publicCatalogClient = PublicCatalogClient(catalog.url("/").toString()) { now })

    private fun promotions() = """{"refreshedAt":"$now","campaigns":[{"id":"promo","name":"Promotion",
        "startsAt":"${now.minusSeconds(600)}","endsAt":"${now.plusSeconds(3600)}",
        "rewardGroups":[{"id":"group","self":{"grantCount":91},"rewards":[{"name":"Badge"}]}]}]}"""

    private fun inventoryProjection(claimed: Boolean = false): JsonObject {
        val original = record(minutes = 12)
        val drop = original.getValue("timeBasedDrops").jsonArray.single().jsonObject
        val benefit = drop.getValue("benefitEdges").jsonArray.single().jsonObject.getValue("benefit").jsonObject
        return JsonObject(original - "status" + mapOf(
            "game" to buildJsonObject { put("id", "1"); put("name", "Game") },
            "allow" to Json.parseToJsonElement("""{"channels":[{"id":"7","name":"allowed"}]}"""),
            "self" to buildJsonObject {},
            "timeBasedDrops" to JsonArray(listOf(JsonObject(drop + mapOf(
                "benefitEdges" to buildJsonArray { add(buildJsonObject { put("benefit", JsonObject(benefit - "distributionType")) }) },
                "self" to if (claimed) buildJsonObject { put("isClaimed", true); put("currentMinutesWatched", JsonNull) }
                    else drop.getValue("self"),
            )))),
        ))
    }

    @Test fun `inventory projection accepts nullable claimed minutes and omitted metadata without public assumptions`() {
        for (claimed in listOf(false, true)) {
            val account = parseTvAccountInventory(inventory(inventoryProjection(claimed)))
            assertTrue(account.usableForLogin); assertTrue(account.diagnostics.isEmpty())
            val campaign = account.campaigns.single()
            assertEquals("Game", campaign.gameName)
            assertEquals("allowed", campaign.allowedChannels.single().login)
            assertFalse(campaign.linkStatusKnown)
            assertEquals(claimed, campaign.drops.single().isClaimed)
            assertEquals(if (claimed) 60 else 12, campaign.drops.single().currentMinutes)
            assertEquals("UNKNOWN", campaign.drops.single().rewards.single().type)
            assertTrue(campaign.drops.single().progressKnown)
        }
    }

    @Test fun `inventory optional flags never widen malformed or explicit channel restrictions`() {
        val original = inventoryProjection()
        for (channels in listOf(JsonNull, JsonArray(emptyList()))) {
            val unrestricted = JsonObject(original + ("allow" to buildJsonObject { put("channels", channels) }))
            assertTrue(parseTvAccountInventory(inventory(unrestricted)).campaigns.single().allowedChannels.isEmpty())
        }
        for (allow in listOf("{}", "null", """{"channels":{}}""", """{"isEnabled":true,"channels":[]}""",
            """{"isEnabled":"false","channels":[]}""", """{"channels":[{"id":"7","name":"https://bad.invalid"}]}""")) {
            val bad = JsonObject(original + ("allow" to Json.parseToJsonElement(allow)))
            val account = parseTvAccountInventory(inventory(bad))
            assertFalse(account.usableForLogin, allow)
            assertEquals(setOf("campaign"), account.rejectedIds)
        }
    }

    @Test fun `public restricted channels accept name while public schema remains strict`() {
        val restricted = JsonObject(record() + ("allow" to Json.parseToJsonElement(
            """{"isEnabled":true,"channels":[{"id":"7","name":"allowed"}]}""")))
        assertEquals("allowed", parsePublicCatalog(feed(restricted), now).campaigns.single().allowedChannels.single().login)
        assertTrue(parsePublicCatalog(feed(inventoryProjection()), now).campaigns.isEmpty())
        val bad = JsonObject(record() + ("allow" to Json.parseToJsonElement("""{"isEnabled":false,"channels":{}}""")))
        assertTrue(parsePublicCatalog(feed(bad), now).campaigns.isEmpty())
    }

    @Test fun `large participant campaigns keep the exact list and verify recent public hints on Twitch`() = runBlocking {
        fun restricted(size: Int, readAt: Instant = now) = JsonObject(record() + mapOf(
            "allow" to buildJsonObject {
                put("isEnabled", true)
                put("channels", buildJsonArray { for (id in 1..size) add(buildJsonObject {
                    put("id", id.toString()); put("name", "channel$id")
                }) })
            },
            "liveChannelsReadAt" to JsonPrimitive(readAt.toString()),
            "liveChannels" to Json.parseToJsonElement("""[
                {"id":"999","login":"outsider","dropsEnabled":true},
                {"id":"1","login":"impostor","dropsEnabled":true},
                {"id":"638","login":"channel638","dropsEnabled":true}]"""),
        ))
        val public = parsePublicCatalog(feed(restricted(638)), now)
        assertNull(public.problem)
        val campaign = public.campaigns.single()
        assertEquals(638, campaign.allowedChannels.size)
        assertNull(parsePublicCatalog(feed(restricted(638, now.minusSeconds(601))), now).campaigns.single().tvParticipantHints)
        assertNotNull(parsePublicCatalog(feed(restricted(2001)), now).problem)
        val overlap = mergeTvSources(parseTvAccountInventory(inventory(restricted(638))), public).campaigns.single()
        assertEquals(TvCampaignSource.AccountInventory, overlap.tvSource)
        MockWebServer().use { twitch -> MockWebServer().use { catalog ->
            twitch.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val login = Json.parseToJsonElement(request.body.readUtf8()).jsonObject.getValue("variables").jsonObject
                        .getValue("channel").jsonPrimitive.content
                    if (login != "channel638") return response("""{"data":{"user":null}}""")
                    return response("""{"data":{"user":{"id":"638","login":"channel638","stream":{"id":"broadcast"},
                        "broadcastSettings":{"game":{"id":"1","displayName":"Game"}}}}}""")
                }
            }
            val channels = api(twitch, catalog).fetchEligibleChannels(session, overlap, limit = 1)
            assertEquals("channel638", channels.single().login)
            assertEquals(1, twitch.requestCount)
            assertEquals(0, catalog.requestCount)
        } }
    }

    @Test fun `unclaimed drops still require typed progress and malformed account state cannot be filled by catalog`() {
        val original = record(minutes = 12)
        val drop = original.getValue("timeBasedDrops").jsonArray.single().jsonObject
        for (state in listOf("{}", """{"isClaimed":false}""", """{"isClaimed":false,"currentMinutesWatched":null}""",
            """{"isClaimed":"true","currentMinutesWatched":60}""", """{"isClaimed":false,"currentMinutesWatched":-1}""")) {
            val bad = JsonObject(original + ("timeBasedDrops" to JsonArray(listOf(JsonObject(drop + ("self" to Json.parseToJsonElement(state)))))))
            val account = parseTvAccountInventory(inventory(bad))
            assertFalse(account.usableForLogin)
            assertContains(account.diagnostics.single(), "drop account state: 1")
            assertTrue(mergeTvSources(account, parsePublicCatalog(feed(record(minutes = 60)), now)).campaigns.isEmpty())
        }
    }

    @Test fun `TV admission accepts usable partial inventory and still rejects wholly unusable responses`() = runBlocking {
        MockWebServer().use { twitch -> MockWebServer().use { catalog ->
            twitch.start(); catalog.start(); val client = api(twitch, catalog)
            val damaged = JsonObject(record("damaged") - "allow")
            twitch.enqueue(response("""{"client_id":"$TwitchTvClientId","user_id":"42"}"""))
            twitch.enqueue(response(inventory(inventoryProjection(), damaged).toString()))
            client.validateDropsAccess(session)
            val partial = parseTvAccountInventory(inventory(inventoryProjection(), damaged))
            assertContains(partial.diagnostics.single(), "1 of 2 campaigns usable")
            assertEquals(setOf("damaged"), partial.rejectedIds)
            for (body in listOf(inventory(damaged).toString(), """{"data":{"currentUser":{"inventory":{}}}}""",
                """{"errors":[{"message":"private-error"}],"data":{"currentUser":null}}""")) {
                twitch.enqueue(response("""{"client_id":"$TwitchTvClientId","user_id":"42"}"""))
                twitch.enqueue(response(body))
                val error = assertFails { client.validateDropsAccess(session) }
                assertContains(error.message!!, "credentials preserved")
                assertFalse(error.message!!.contains("private-error"))
            }
            assertEquals(0, catalog.requestCount)
        } }
    }

    @Test fun `bad award history does not block usable login or invent claim evidence`() {
        val response = inventory(record())
        val data = response.getValue("data").jsonObject
        val user = data.getValue("currentUser").jsonObject
        val raw = user.getValue("inventory").jsonObject
        val awards = Json.parseToJsonElement("""[{"id":"private-benefit","lastAwardedAt":"private-invalid"}]""")
        val changed = JsonObject(response + ("data" to JsonObject(data + ("currentUser" to JsonObject(user +
            ("inventory" to JsonObject(raw + ("gameEventDrops" to awards))))))))
        val account = parseTvAccountInventory(changed)
        assertTrue(account.usableForLogin)
        assertTrue(account.awards.isEmpty())
        assertContains(account.diagnostics.single(), "1 invalid records")
        assertFalse(account.diagnostics.single().contains("private"))
        assertFalse(account.campaigns.single().drops.single().isClaimed)
    }

    @Test fun `catalog discards forged account state and selection preserves unknowns`() {
        val catalog = parsePublicCatalog(feed(record(minutes = 60)), now)
        assertNull(catalog.problem)
        val campaign = catalog.campaigns.single()
        assertFalse(campaign.linked); assertFalse(campaign.linkStatusKnown); assertFalse(campaign.isKnownUnlinked)
        val drop = campaign.drops.single()
        assertFalse(drop.progressKnown); assertFalse(drop.canClaim); assertNull(drop.claimId); assertFalse(drop.isClaimed)
        val settings = AppSettings(selectedGamePriority = listOf("Game"), fallbackToOtherGames = false)
        assertEquals("campaign", CampaignPrioritySelector.orderedCandidates(settings, listOf(campaign), now).single().id)
        assertTrue(CampaignPrioritySelector.orderedCandidates(settings.copy(excludedRewardNames = listOf("Item")), listOf(campaign), now).isEmpty())
        assertTrue(CampaignPrioritySelector.orderedCandidates(settings.copy(allowedRewardTypes = setOf("EMOTE")), listOf(campaign), now).isEmpty())
        assertIs<DropClaimPreparation.NotClaimable>(DropClaimResolver.prepare(session, campaign, drop))
        val confirmed = assertIs<TwitchProgressUpdate.Updated>(campaign.applyTwitchProgress(CurrentDropProgress("drop", 60))).campaign
        assertTrue(confirmed.drops.single().progressKnown)
        assertIs<DropClaimPreparation.NotClaimable>(DropClaimResolver.prepare(session, confirmed, confirmed.drops.single()))
    }

    @Test fun `TV admission and rotation validation use only OAuth and inventory`() = runBlocking {
        MockWebServer().use { twitch -> MockWebServer().use { catalog ->
            twitch.start(); catalog.start()
            val client = api(twitch, catalog)
            repeat(2) {
                twitch.enqueue(response("""{"client_id":"$TwitchTvClientId","user_id":"42"}"""))
                twitch.enqueue(response(inventory().toString()))
                client.validateDropsAccess(session.copy(accessToken = "private-$it"))
                assertEquals("/oauth2/validate", twitch.takeRequest().path)
                val request = twitch.takeRequest()
                val payload = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                assertEquals("Inventory", payload["operationName"]!!.jsonPrimitive.content)
                assertEquals("d86775d0ef16a63a33ad52e80eaff963b2d5b72fada7c991504a57496e1d8e4b",
                    payload.getValue("extensions").jsonObject.getValue("persistedQuery").jsonObject.getValue("sha256Hash").jsonPrimitive.content)
                assertEquals("false", payload.getValue("variables").jsonObject.getValue("fetchRewardCampaigns").toString())
                assertEquals(TwitchTvClientId, request.getHeader("Client-Id"))
                assertEquals("https://android.tv.twitch.tv", request.getHeader("Origin"))
                assertTrue(request.getHeader("User-Agent")!!.contains("Smart Box"))
            }
            assertEquals(0, catalog.requestCount)
        } }
    }

    @Test fun `TV discovery isolates cookies interceptors identifiers and authentication from catalog`() = runBlocking {
        MockWebServer().use { twitch -> MockWebServer().use { catalog ->
            twitch.start(); catalog.start()
            val cookieJar = object : CookieJar {
                override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) = Unit
                override fun loadForRequest(url: HttpUrl) = listOf(Cookie.Builder().name("auth-token").value("private-cookie").domain(url.host).build())
            }
            val shared = OkHttpClient.Builder().cookieJar(cookieJar).addInterceptor { chain ->
                chain.proceed(chain.request().newBuilder().header("X-Private", "private-interceptor").build())
            }.build()
            twitch.enqueue(response(inventory(record(minutes = 12)).toString()))
            catalog.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: RecordedRequest) = when (request.path) {
                    "/api/twitch/drops" -> response(feed(record(minutes = 60), record("public", 60)))
                    "/api/twitch/rewards" -> response(promotions())
                    else -> MockResponse().setResponseCode(404)
                }
            }
            val result = api(twitch, catalog, shared).fetchCampaignInventory(session)
            assertEquals(12, result.campaigns.first { it.id == "campaign" }.drops.single().currentMinutes)
            assertFalse(result.campaigns.first { it.id == "public" }.linkStatusKnown)
            assertEquals(TvCampaignSource.AccountInventory, result.campaigns.first { it.id == "campaign" }.tvSource)
            assertEquals(TvCampaignSource.PublicCatalog, result.campaigns.first { it.id == "public" }.tvSource)
            assertEquals(setOf("public", "campaign"), result.campaigns.map { it.id }.toSet())
            assertTrue(result.rewardCampaignsAvailable)
            assertEquals(now, result.rewardCatalogUpdatedAt)
            assertNull(result.rewardCampaigns.single().rewardGroups.single().timesEarned)
            assertEquals(1, twitch.requestCount)
            assertEquals("Inventory", Json.parseToJsonElement(twitch.takeRequest().body.readUtf8()).jsonObject["operationName"]!!.jsonPrimitive.content)
            val requests = List(2) { catalog.takeRequest() }
            assertEquals(setOf("/api/twitch/drops", "/api/twitch/rewards"), requests.map { it.path }.toSet())
            for (request in requests) {
                assertEquals("GET", request.method); assertEquals(0, request.bodySize)
                for (header in listOf("Authorization", "Cookie", "Client-Id", "X-Device-Id", "Client-Session-Id", "Origin", "Referer", "X-Private")) assertNull(request.getHeader(header))
                assertFalse(request.headers.toString().contains("private"))
            }
        } }
    }

    @Test fun `legacy browser discovery does not contact catalog`() = runBlocking {
        MockWebServer().use { twitch -> MockWebServer().use { catalog ->
            twitch.start(); catalog.start()
            twitch.enqueue(response(inventory().toString()))
            twitch.enqueue(response("""{"data":{"currentUser":{"dropCampaigns":[]}}}"""))
            api(twitch, catalog).fetchCampaignInventory(session.copy(clientId = null, refreshToken = null))
            assertEquals(2, twitch.requestCount); assertEquals(0, catalog.requestCount)
            twitch.takeRequest()
            assertContains(twitch.takeRequest().body.readUtf8(), "ViewerDropsDashboard")
        } }
    }

    @Test fun `catalog timestamp schema partial duplicates and unsafe restrictions are rejected`() {
        assertContains(parsePublicCatalog("""{"refreshedAt":null,"games":[]}""", now).problem!!, "first scan")
        assertContains(parsePublicRewards("""{"refreshedAt":null,"campaigns":[]}""", now).problem!!, "first scan")
        assertNotNull(parsePublicCatalog(feed(record(), time = now.minusSeconds(1801)), now).problem)
        assertNotNull(parsePublicCatalog(feed(record(), time = now.plusSeconds(301)), now).problem)
        for (bad in listOf("{}", "[]", "garbage", "{\"refreshedAt\":\"$now\",\"games\":null}")) assertNotNull(parsePublicCatalog(bad, now).problem)
        val duplicate = parsePublicCatalog(feed(record(), record(), record()), now)
        assertTrue(duplicate.campaigns.isEmpty()); assertNotNull(duplicate.problem)
        val malformed = listOf(
            JsonObject(record() - "allow"),
            JsonObject(record() + ("allow" to Json.parseToJsonElement("""{"isEnabled":true,"channels":[]}"""))),
            JsonObject(record() + ("timeBasedDrops" to JsonArray(listOf(JsonObject(record()["timeBasedDrops"]!!.jsonArray[0].jsonObject - "preconditionDrops"))))),
        )
        for (bad in malformed) {
            val result = parsePublicCatalog(feed(record("good"), bad), now)
            assertNotNull(result.problem); assertEquals(listOf("good"), result.campaigns.map { it.id })
        }
    }

    @Test fun `catalog failures retain metadata throttle requests and cannot invalidate OAuth`() = runBlocking {
        MockWebServer().use { server ->
            server.start(); var time = now
            val client = PublicCatalogClient(server.url("/").toString()) { time }
            server.enqueue(response(feed(record())))
            assertNull(client.fetch().problem)
            (1..8).map { async { client.fetch() } }.awaitAll()
            assertEquals(1, server.requestCount)
            time = time.plusSeconds(301)
            server.enqueue(response("private-response").setResponseCode(401))
            val failed = client.fetch()
            assertEquals(1, failed.campaigns.size); assertContains(failed.problem!!, "Public catalog")
            assertFalse(failed.problem.contains("private"))
            time = time.plusSeconds(1801)
            server.enqueue(response(feed(record())))
            assertNotNull(client.fetch().problem)
            assertEquals(1, client.fetch().campaigns.size)
            assertEquals(3, server.requestCount)
        }
    }

    @Test fun `public feed validators and anonymous cooldowns are independent per route`() = runBlocking {
        MockWebServer().use { server ->
            var time = now
            val client = PublicCatalogClient(server.url("/").toString()) { time }
            server.enqueue(response(feed(record())).setHeader("ETag", "\"timed\"").setHeader("RateLimit-Reset", "420"))
            assertNull(client.fetch().problem)
            assertNull(server.takeRequest().getHeader("If-None-Match"))
            server.enqueue(response(promotions()).setHeader("ETag", "W/\"promos\""))
            assertNull(client.fetchRewards().problem)
            assertNull(server.takeRequest().getHeader("If-None-Match"))
            time = now.plusSeconds(300)
            server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "900").setBody("private"))
            val throttled = client.fetchRewards()
            assertContains(throttled.problem!!, "rate limit")
            assertEquals("promo", throttled.campaigns.single().id)
            assertEquals("W/\"promos\"", server.takeRequest().getHeader("If-None-Match"))
            assertNull(client.fetch().problem)
            assertEquals(3, server.requestCount)
            time = now.plusSeconds(420)
            server.enqueue(MockResponse().setResponseCode(304))
            val same = client.fetch()
            assertNull(same.problem)
            assertEquals(now, same.updatedAt)
            assertEquals("campaign", same.campaigns.single().id)
            assertEquals("\"timed\"", server.takeRequest().getHeader("If-None-Match"))
            time = now.plusSeconds(1199)
            assertNotNull(client.fetchRewards().problem)
            assertEquals(4, server.requestCount)
            time = now.plusSeconds(1200)
            server.enqueue(response("""{"campaigns":[],"refreshedAt":"$time"}"""))
            assertTrue(client.fetchRewards().campaigns.isEmpty())
            server.takeRequest()
            time = now.plusSeconds(1801)
            server.enqueue(response(feed(time = time)))
            assertTrue(client.fetch().campaigns.isEmpty())
            assertNull(server.takeRequest().getHeader("If-None-Match"))
        }
    }

    @Test fun `rewards feed failure preserves timed inventory and partial timed feed still shows promotions`() = runBlocking {
        for (badRewards in listOf(true, false)) MockWebServer().use { twitch -> MockWebServer().use { catalog ->
            twitch.enqueue(response(inventory(record(minutes = 18)).toString()))
            catalog.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val rewards = request.path == "/api/twitch/rewards"
                    if (rewards == badRewards) return MockResponse().setResponseCode(503)
                    return response(if (rewards) promotions() else feed(record()))
                }
            }
            val loaded = api(twitch, catalog).fetchCampaignInventory(session)
            assertEquals(18, loaded.campaigns.single().drops.single().currentMinutes)
            assertEquals(!badRewards, loaded.isPartial)
            assertEquals(!badRewards, loaded.rewardCampaignsAvailable)
            assertEquals(if (badRewards) emptyList() else listOf("promo"), loaded.rewardCampaigns.map { it.id })
        } }
    }

    @Test fun `catalog rejects oversized bodies and never follows redirects`(): Unit = runBlocking {
        MockWebServer().use { server -> MockWebServer().use { other ->
            server.start(); other.start()
            server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0"))
            server.enqueue(response(feed()))
            val unavailable = PublicCatalogClient(server.url("/").toString()) { now }.fetch()
            assertContains(unavailable.problem!!, "HTTP 503")
            assertEquals(1, server.requestCount)
            assertNull(PublicCatalogClient(server.url("/").toString()) { now }.fetch().problem)
            server.enqueue(response("{}").setResponseCode(302).setHeader("Location", other.url("/leak")))
            assertNotNull(PublicCatalogClient(server.url("/").toString()) { now }.fetch().problem)
            assertEquals(0, other.requestCount)
            server.enqueue(response("x".repeat(8 * 1024 * 1024 + 1)))
            assertNotNull(PublicCatalogClient(server.url("/").toString()) { now }.fetch().problem)
        } }
        assertFailsWith<IllegalArgumentException> { PublicCatalogClient("https://example.com/catalog") }
    }

    @Test fun `scoped TV errors stay with the reward through the public join`() {
        val campaign = record(minutes = 60)
        val original = campaign.getValue("timeBasedDrops").jsonArray.single().jsonObject
        val extra = JsonObject(original + ("id" to JsonPrimitive("verified")))
        val both = JsonObject(campaign + ("timeBasedDrops" to JsonArray(listOf(original, extra))))
        val raw = inventory(both)
        fun response(path: String) = JsonObject(raw + ("errors" to Json.parseToJsonElement("""[{"path":$path}]""")))
        val account = parseTvAccountInventory(response(
            """["currentUser","inventory","dropCampaignsInProgress",0,"timeBasedDrops",0,"preconditionDrops"]"""))
        val merged = mergeTvSources(account, parsePublicCatalog(feed(both), now))
        assertTrue(merged.isPartial)
        val result = merged.campaigns.single()
        assertTrue(result.drops.single { it.id == "drop" }.stale)
        assertEquals(listOf("verified"), result.claimableDropsInEarningOrder().map { it.id })
        assertFailsWith<TwitchApiException> { parseTvAccountInventory(response("""["unknown"]""")) }
    }

    @Test fun `malformed account records never acquire public account state and cannot be mined`() {
        val valid = parseTvAccountInventory(inventory(record(minutes = 60)))
        val known = mergeTvSources(valid, parsePublicCatalog(feed(record()), now)).campaigns.single()
        assertTrue(known.drops.single().canClaim)
        assertIs<DropClaimPreparation.Ready>(DropClaimResolver.prepare(session, known, known.drops.single()))
        val duplicate = parseTvAccountInventory(inventory(record(), record()))
        assertEquals(setOf("campaign"), duplicate.rejectedIds)
        val partial = mergeTvSources(duplicate, parsePublicCatalog(feed(record()), now))
        assertTrue(partial.campaigns.isEmpty())
        val retained = retainTvInventory(listOf(known), partial, now).single()
        assertEquals(TvCampaignSource.Retained, retained.tvSource)
        assertFalse(retained.accountStateUsable); assertFalse(retained.canEarnLocallyAt(now))
        val stillMissing = mergeTvSources(parseTvAccountInventory(inventory()), PublicCatalogResult(problem = "Public catalog unavailable"))
        assertFalse(retainTvInventory(listOf(retained), stillMissing, now).single().accountStateUsable)
        assertFalse(retained.drops.single().canClaim); assertNull(retained.drops.single().claimId)
        assertFalse(retained.drops.single().hasCompletedProgress)
        assertFailsWith<TwitchApiException> { parseTvAccountInventory(Json.parseToJsonElement("""{"data":{"currentUser":{"inventory":{}}}}""").jsonObject) }
    }

    @Test fun `account drop IDs shared by different campaigns cannot acquire catalog fallback`() {
        val account = parseTvAccountInventory(inventory(record("first"), record("second")))
        assertFalse(account.usableForLogin)
        assertEquals(setOf("first", "second"), account.rejectedIds)
        assertTrue(mergeTvSources(account, parsePublicCatalog(feed(record("first"), record("second")), now)).campaigns.isEmpty())
    }

    @Test fun `fresh inventory wins during catalog outage and missing account progress stays unknown`() {
        val owned = mergeTvSources(parseTvAccountInventory(inventory(record(minutes = 12))), PublicCatalogResult(problem = "Public catalog unavailable"))
        assertEquals(12, owned.campaigns.single().drops.single().currentMinutes); assertTrue(owned.isPartial)
        val fresh = mergeTvSources(parseTvAccountInventory(inventory()), parsePublicCatalog(feed(record()), now))
        val retained = retainTvInventory(owned.campaigns, fresh, now).single()
        assertEquals(12, retained.drops.single().currentMinutes)
        assertFalse(retained.drops.single().progressKnown); assertFalse(retained.linkStatusKnown)
        assertFalse(retained.drops.single().canClaim)
    }

    @Test fun `public additions to an account campaign use only matching Twitch award history`() {
        val record = record(minutes = 12)
        val base = record.getValue("timeBasedDrops").jsonArray.single().jsonObject
        val extra = JsonObject(base + ("id" to JsonPrimitive("extra")))
        val metadata = JsonObject(record + ("timeBasedDrops" to JsonArray(listOf(base, extra))))
        val catalog = parsePublicCatalog(feed(metadata), now)
        val account = parseTvAccountInventory(inventory(record))
        for ((award, expected) in listOf(now to true, now.minusSeconds(86400) to false)) {
            val campaign = mergeTvSources(account.copy(awards = mapOf("benefit" to award)), catalog).campaigns.single()
            assertEquals(TvCampaignSource.AccountInventory, campaign.tvSource)
            assertFalse(campaign.drops.first { it.id == "drop" }.isClaimed)
            val added = campaign.drops.first { it.id == "extra" }
            assertEquals(expected, added.isClaimed)
            assertEquals(expected, added.progressKnown)
            assertEquals(if (expected) 1 else 0, campaign.claimedDrops)
            assertFalse(added.canClaim)
            assertNull(added.claimId)
        }
    }

    @Test fun `restricted catalog channels reject manual outside channel before Twitch request`() = runBlocking {
        MockWebServer().use { twitch -> MockWebServer().use { catalog ->
            twitch.start(); catalog.start()
            val campaign = parsePublicCatalog(feed(record()), now).campaigns.single().copy(allowedChannels = listOf(Channel(7, "allowed", login = "allowed")))
            assertFalse(api(twitch, catalog).fetchCampaignChannel(session, "outside", campaign).dropsEnabled)
            assertEquals(0, twitch.requestCount)
        } }
    }

    @Test fun `catalog prerequisites and subscription rewards remain constrained through merging`() {
        val original = record()
        val first = original.getValue("timeBasedDrops").jsonArray.single().jsonObject
        val dependent = JsonObject(first + mapOf("id" to JsonPrimitive("dependent"),
            "preconditionDrops" to JsonArray(listOf(buildJsonObject { put("id", "drop") }))))
        val subscription = JsonObject(first + mapOf("id" to JsonPrimitive("subscription"), "requiredSubs" to JsonPrimitive(1)))
        val campaign = JsonObject(original + ("timeBasedDrops" to JsonArray(listOf(first, dependent, subscription))))
        val catalog = parsePublicCatalog(feed(campaign), now)
        val public = catalog.campaigns.single().withRewardEligibility(AppSettings(), now)
        assertContains(public.drops.first { it.id == "dependent" }.blockedReason!!, "prerequisite")
        assertEquals(0, public.drops.first { it.id == "subscription" }.requiredMinutes)
        val merged = mergeTvSources(parseTvAccountInventory(inventory(record(minutes = 12))), catalog).campaigns.single()
        assertEquals(3, merged.drops.size)
        assertEquals(12, merged.drops.first { it.id == "drop" }.currentMinutes)
        assertFalse(merged.drops.first { it.id == "dependent" }.progressKnown)
    }

    @Test fun `pending claim recovery requires fresh Twitch evidence despite forged catalog self`() {
        var time = now
        val history = com.nathan.twitchdropsminer.android.data.local.ClaimHistoryStore(directory, now = { time })
        val owned = mergeTvSources(parseTvAccountInventory(inventory(record(minutes = 60))), PublicCatalogResult()).campaigns.single()
        history.begin(session.userId, owned, owned.drops.single())
        time = now.plusSeconds(601)
        val public = mergeTvSources(parseTvAccountInventory(inventory()), parsePublicCatalog(feed(record(minutes = 60)), now))
        history.reconcile(session.userId, public.campaigns)
        assertTrue(history.suppressed(session.userId, "campaign", "drop"))
        history.reconcile(session.userId, listOf(owned))
        assertFalse(history.suppressed(session.userId, "campaign", "drop"))
        val completed = assertIs<TwitchProgressUpdate.Updated>(public.campaigns.single().applyTwitchProgress(CurrentDropProgress("drop", 60))).campaign
        assertTrue(completed.awaitingTvClaimEvidence())
        assertFalse(completed.drops.single().canClaim)
    }

    @Test fun `lagging inventory after confirmed completion waits without repeated watch or unsafe claim`() {
        val public = parsePublicCatalog(feed(record()), now).campaigns.single()
        val complete = assertIs<TwitchProgressUpdate.Updated>(public.applyTwitchProgress(CurrentDropProgress("drop", 60))).campaign
        val lagging = mergeTvSources(parseTvAccountInventory(inventory(record(minutes = 12))), PublicCatalogResult())
        val retained = retainTvInventory(listOf(complete), lagging, now).single()
        assertEquals(60, retained.drops.single().currentMinutes)
        assertFalse(retained.drops.single().progressKnown)
        assertFalse(retained.drops.single().canClaim)
        assertTrue(retained.awaitingTvClaimEvidence())
        assertNull(retained.watchableDrop(now = now))
        assertIs<DropClaimPreparation.NotClaimable>(DropClaimResolver.prepare(session, retained, retained.drops.single()))
        val ready = retainTvInventory(listOf(retained), mergeTvSources(parseTvAccountInventory(inventory(record(minutes = 60))), PublicCatalogResult()), now).single()
        assertFalse(ready.awaitingTvClaimEvidence())
        assertIs<DropClaimPreparation.Ready>(DropClaimResolver.prepare(session, ready, ready.drops.single()))
    }

    @Test fun `TV progress errors cannot masquerade as zero progress`() = runBlocking {
        MockWebServer().use { twitch -> MockWebServer().use { catalog ->
            twitch.start(); catalog.start(); val client = api(twitch, catalog)
            for (body in listOf("{}", """{"errors":[{"message":"private-error"}]}""",
                """{"data":{"currentUser":{"dropCurrentSession":{"dropID":"drop"}}}}""")) {
                twitch.enqueue(response(body))
                val failure = assertFailsWith<TwitchApiException> { client.currentDrop(session, 7) }
                assertContains(failure.message!!, "Twitch progress"); assertFalse(failure.message!!.contains("private"))
            }
        } }
    }
}
