package com.nathan.twitchdropsminer.android.data.twitch

import com.nathan.twitchdropsminer.android.data.model.RewardCampaign
import com.nathan.twitchdropsminer.android.data.model.RewardGroup
import java.time.Instant
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

internal data class RewardCampaignListing(
    val campaigns: List<RewardCampaign>,
    val available: Boolean,
)

internal fun mapRewardCampaigns(value: JsonElement?): RewardCampaignListing {
    val records = value as? JsonArray ?: return RewardCampaignListing(emptyList(), false)
    var complete = records.size <= 500
    val campaigns = records.take(500).mapNotNull { element ->
        val record = element as? JsonObject
        val id = record?.identifier()
        val name = record?.text("name")
        val start = record?.text("startsAt")?.let { runCatching { Instant.parse(it) }.getOrNull() }
        val end = record?.text("endsAt")?.let { runCatching { Instant.parse(it) }.getOrNull() }
        if (record == null || id == null || name == null || start == null || end == null || end <= start) {
            complete = false
            return@mapNotNull null
        }
        val groups = (record["rewardGroups"] as? JsonArray).orEmpty().take(50)
        val rewards = groups.flatMap { ((it as? JsonObject)?.get("rewards") as? JsonArray).orEmpty() } +
            (record["rewards"] as? JsonArray).orEmpty()
        RewardCampaign(
            id = id,
            name = name,
            brand = record.text("brand"),
            gameName = (record["game"] as? JsonObject)?.text("displayName"),
            summary = record.text("summary", 2000),
            startsAt = start,
            endsAt = end,
            rewardNames = rewards.mapNotNull { (it as? JsonObject)?.text("name") }.distinct().take(50),
            rewardGroups = groups.mapNotNull group@{ element ->
                val group = element as? JsonObject ?: return@group null
                val groupId = group.identifier() ?: return@group null
                RewardGroup(groupId, group.rewardNames())
            }.distinctBy { it.id },
        )
    }.distinctBy { it.id }
    return RewardCampaignListing(campaigns, complete)
}

internal const val RewardProgressQuery = """
    query RewardCampaignProgress {
        currentUser { inventory { viewerRewardDropCampaignsInProgress {
            id rewardGroups { id rewards { name } self { grantCount } }
        } } }
    }
"""

internal fun RewardCampaignListing.withGrantCounts(records: JsonArray): RewardCampaignListing {
    // Counts belong to a group in a particular campaign. Ambiguous readings stay unknown.
    val readings = mutableMapOf<String, MutableMap<String, RewardGroup>>()
    for (record in records.take(500)) {
        val campaign = record as? JsonObject ?: continue
        val campaignId = campaign.identifier() ?: continue
        val groups = readings.getOrPut(campaignId) { mutableMapOf() }
        for (element in (campaign["rewardGroups"] as? JsonArray).orEmpty().take(50)) {
            val group = element as? JsonObject ?: continue
            val id = group.identifier() ?: continue
            val count = (group["self"] as? JsonObject)?.get("grantCount") as? JsonPrimitive
            val confirmed = count?.takeUnless { it.isString }?.intOrNull?.takeIf { it >= 0 && id !in groups }
            groups[id] = RewardGroup(id, group.rewardNames(), confirmed)
        }
    }
    return copy(campaigns = campaigns.map { campaign ->
        val groups = readings[campaign.id].orEmpty()
        // Older dashboards can supply names without group IDs. In that case the authenticated
        // reading supplies both the group's names and its count, never a position-based match.
        val displayGroups = if (campaign.rewardGroups.isEmpty()) {
            groups.values.filter { it.rewardNames.isNotEmpty() }.take(50)
        } else campaign.rewardGroups.map { group -> group.copy(timesEarned = groups[group.id]?.timesEarned) }
        campaign.copy(rewardGroups = displayGroups)
    })
}

private fun JsonObject.identifier(): String? =
    (this["id"] as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() && it.content.length <= 200 }?.content

private fun JsonObject.rewardNames(): List<String> =
    (this["rewards"] as? JsonArray).orEmpty().asSequence()
        .mapNotNull { (it as? JsonObject)?.text("name") }.distinct().take(50).toList()

private fun JsonObject.text(key: String, limit: Int = 300): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }?.take(limit)
