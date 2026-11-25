package com.nathan.twitchdropsminer.android.data.twitch

import com.nathan.twitchdropsminer.android.data.model.Campaign
import com.nathan.twitchdropsminer.android.data.model.RewardCampaign
import com.nathan.twitchdropsminer.android.data.model.TvCampaignSource
import com.nathan.twitchdropsminer.android.data.model.TvParticipantHints
import java.time.Instant
import kotlinx.serialization.json.*

internal data class PublicFeedResult<T>(
    val campaigns: List<T> = emptyList(),
    val updatedAt: Instant? = null,
    val problem: String? = null,
)

internal typealias PublicCatalogResult = PublicFeedResult<Campaign>

private const val MaxCampaignParticipants = 2000

internal fun freshCatalogScan(updated: Instant?, now: Instant) =
    updated != null && updated >= now.minusSeconds(1800) && updated <= now.plusSeconds(300)

/** Independently validates the public wire schema; account fields are deliberately discarded. */
internal fun parsePublicCatalog(body: String, now: Instant): PublicCatalogResult {
    try {
        val root = Json.parseToJsonElement(body).jsonObject
        if (root["refreshedAt"] == JsonNull) return PublicCatalogResult(problem = "Waiting for the public catalog's first scan.")
        val updated = Instant.parse(root.getValue("refreshedAt").jsonPrimitive.content)
        if (!freshCatalogScan(updated, now)) return PublicCatalogResult(problem = "Public catalog scan is out of date.")
        val groups = root.getValue("games").jsonArray
        require(groups.size <= 2000)
        var partial = false
        var count = 0
        val records = linkedMapOf<String, Campaign>()
        val seen = mutableSetOf<String>()
        for (element in groups) {
            val group = element as? JsonObject
            val rewards = group?.get("rewards") as? JsonArray
            if (rewards == null) { partial = true; continue }
            count += rewards.size
            require(count <= 2000)
            for (record in rewards) {
                val id = ((record as? JsonObject)?.get("id") as? JsonPrimitive)?.contentOrNull
                if (id != null && !seen.add(id)) { records.remove(id); partial = true; continue }
                val campaign = runCatching {
                    val normalized = validateCampaignMetadata(record.jsonObject)
                    val mapped = TwitchCampaignMapper.mapCampaign(normalized, emptyMap())
                    require(mapped.diagnostics.isEmpty())
                    requireNotNull(mapped.campaign).copy(
                        publicCatalog = true, tvSource = TvCampaignSource.PublicCatalog, linked = false, linkStatusKnown = false,
                        tvParticipantHints = participantHints(record.jsonObject, now),
                        gameBoxArtUrl = mapped.campaign.gameBoxArtUrl ?: group["gameBoxArtURL"]?.jsonPrimitive?.contentOrNull,
                        drops = mapped.campaign.drops.map { it.copy(progressKnown = false, claimEvidenceKnown = false) },
                    )
                }.getOrNull()
                if (campaign == null) { partial = true; continue }
                if (campaign.endsAt!! > now) records[campaign.id] = campaign
            }
        }
        return PublicCatalogResult(records.values.toList(), updated,
            if (partial) "Public catalog is partial; retained known metadata for missing records." else null)
    } catch (_: Exception) {
        return PublicCatalogResult(problem = "Public catalog schema is malformed; retained metadata.")
    }
}

internal fun parsePublicRewards(body: String, now: Instant): PublicFeedResult<RewardCampaign> {
    val root = Json.parseToJsonElement(body).jsonObject
    if (root["refreshedAt"] == JsonNull) return PublicFeedResult(problem = "Waiting for the public rewards catalog's first scan.")
    val updated = Instant.parse(root.getValue("refreshedAt").jsonPrimitive.content)
    if (!freshCatalogScan(updated, now)) return PublicFeedResult(problem = "Public rewards scan is out of date.")
    // Only the display fields from this mapper are used. Grant counts require a Twitch account reading.
    val listing = mapRewardCampaigns(root.getValue("campaigns").jsonArray)
    return PublicFeedResult(listing.campaigns.filter { it.endsAt > now }, updated,
        if (listing.available) null else "Public rewards listing is incomplete.")
}

private fun participantHints(record: JsonObject, now: Instant): TvParticipantHints? {
    val stamp = (record["liveChannelsReadAt"] as? JsonPrimitive)?.contentOrNull ?: return null
    val readAt = runCatching { Instant.parse(stamp) }.getOrNull() ?: return null
    val channels = record["liveChannels"] as? JsonArray ?: return null
    if (channels.size !in 1..MaxCampaignParticipants) return null
    val logins = buildMap {
        for (element in channels) {
            val channel = element as? JsonObject ?: continue
            if (channel["dropsEnabled"] != JsonPrimitive(true)) continue
            val id = (channel["id"] as? JsonPrimitive)?.longOrNull ?: continue
            val login = (channel["login"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: continue
            if (id > 0 && login.length in 1..100) put(id, login)
        }
    }
    return TvParticipantHints(readAt, logins).takeIf { logins.isNotEmpty() && it.recent(now) }
}

internal fun validateCampaignMetadata(record: JsonObject): JsonObject {
    fun JsonObject.text(key: String): String = getValue(key).jsonPrimitive.let {
        require(it.isString && it.content.isNotBlank() && it.content.length <= 2048); it.content
    }
    fun window(obj: JsonObject) { require(Instant.parse(obj.text("startAt")) < Instant.parse(obj.text("endAt"))) }
    record.text("id"); record.text("name"); window(record)
    require(record.text("status") in setOf("ACTIVE", "UPCOMING", "EXPIRED"))
    val game = record.getValue("game").jsonObject
    require(game.text("id").toLong() > 0); game.text("displayName")
    val allow = record.getValue("allow").jsonObject
    val restriction = allow.getValue("isEnabled").jsonPrimitive
    require(!restriction.isString)
    val restricted = requireNotNull(restriction.booleanOrNull)
    require(allow["channels"] == null || allow["channels"] == JsonNull || allow["channels"] is JsonArray)
    val channels = if (restricted) allow.getValue("channels").jsonArray else JsonArray(emptyList())
    require(channels.size <= MaxCampaignParticipants && (!restricted || channels.isNotEmpty()))
    val cleanChannels = channels.map {
        val channel = it.jsonObject
        require(channel.text("id").toLong() > 0)
        val login = channel.text(if (channel["login"] == null || channel["login"] == JsonNull) "name" else "login")
        require(login.matches(Regex("[A-Za-z0-9_]{1,100}")))
        JsonObject(channel + ("login" to JsonPrimitive(login)))
    }
    val drops = record.getValue("timeBasedDrops").jsonArray
    require(drops.size <= 256)
    val ids = mutableSetOf<String>()
    val cleanDrops = drops.map { element ->
        val drop = element.jsonObject
        require(ids.add(drop.text("id"))); drop.text("name"); window(drop)
        val required = drop.getValue("requiredMinutesWatched").jsonPrimitive
        require(!required.isString && required.intOrNull in 0..100000)
        val subscription = drop["requiredSubs"]
        require(subscription == null || (subscription is JsonPrimitive && !subscription.isString && subscription.intOrNull != null))
        val subs = subscription?.jsonPrimitive?.intOrNull ?: 0
        require(subs >= 0)
        val prerequisites = drop.getValue("preconditionDrops")
        require(prerequisites == JsonNull || prerequisites is JsonArray)
        if (prerequisites is JsonArray) {
            require(prerequisites.size <= 256)
            prerequisites.forEach { it.jsonObject.text("id") }
        }
        val benefits = drop.getValue("benefitEdges").jsonArray
        require(benefits.size in 1..64)
        benefits.forEach { edge ->
            val benefit = edge.jsonObject.getValue("benefit").jsonObject
            benefit.text("id"); benefit.text("name"); benefit.text("distributionType")
        }
        JsonObject(drop - "self" + if (subs > 0) mapOf("requiredMinutesWatched" to JsonPrimitive(0)) else emptyMap())
    }
    return JsonObject(record - "self" + mapOf("timeBasedDrops" to JsonArray(cleanDrops),
        "allow" to JsonObject(allow + ("channels" to JsonArray(cleanChannels)))))
}
