package com.nathan.twitchdropsminer.android.data.twitch

import com.nathan.twitchdropsminer.android.data.model.Channel
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

internal const val FollowedLiveQuery = """
    query FollowedLiveChannels {
        currentUser { id followedLiveUsers(first: 100) { edges { node {
            id login displayName stream { id viewersCount game { id displayName } }
        } } } }
    }
"""

private val loginPattern = Regex("[A-Za-z0-9_]{1,25}")

internal fun liveFollowedChannels(viewer: JsonObject?, userId: String): List<Channel> {
    if (viewer == null || viewer.string("id") != userId) return emptyList()
    val edges = (viewer["followedLiveUsers"] as? JsonObject)?.get("edges") as? JsonArray ?: return emptyList()
    return edges.take(100).mapNotNull { edge ->
        val user = (edge as? JsonObject)?.get("node") as? JsonObject ?: return@mapNotNull null
        val id = user.string("id")?.toLongOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
        val login = user.string("login")?.takeIf(loginPattern::matches) ?: return@mapNotNull null
        val stream = user["stream"] as? JsonObject ?: return@mapNotNull null
        val broadcastId = stream.string("id") ?: return@mapNotNull null
        val game = stream["game"] as? JsonObject
        Channel(id, user.string("displayName") ?: login, login = login, online = true,
            broadcastId = broadcastId, game = game?.string("displayName"), gameId = game?.string("id"),
            viewers = (stream["viewersCount"] as? JsonPrimitive)?.intOrNull, followed = true)
    }.distinctBy { it.id }
}

private fun JsonObject.string(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content

/** Null leaves a directory candidate at its ordinary rank when the optional check is inconclusive. */
internal fun channelOffersCampaign(response: JsonObject?, channelId: Long, campaignId: String): Boolean? {
    val channel = (response?.get("data") as? JsonObject)?.get("channel") as? JsonObject ?: return null
    if ("id" in channel && channel.string("id") != channelId.toString()) return null
    val listings = channel["viewerDropCampaigns"] ?: return null
    if (listings == JsonNull) return false
    val ids = (listings as? JsonArray)?.map { (it as? JsonObject)?.string("id") } ?: return null
    return when {
        campaignId in ids -> true
        null in ids -> null
        else -> false
    }
}
