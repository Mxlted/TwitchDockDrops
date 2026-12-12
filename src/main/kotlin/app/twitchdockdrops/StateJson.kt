package app.twitchdockdrops

import app.twitchdockdrops.security.SafeText
import com.nathan.twitchdropsminer.android.data.model.AppSettings
import com.nathan.twitchdropsminer.android.data.model.Campaign
import com.nathan.twitchdropsminer.android.data.model.CampaignDrop
import com.nathan.twitchdropsminer.android.data.model.Channel
import com.nathan.twitchdropsminer.android.data.model.DropReward
import com.nathan.twitchdropsminer.android.data.model.LocalLogEntry
import com.nathan.twitchdropsminer.android.data.model.LoginSession
import com.nathan.twitchdropsminer.android.data.model.LoginState
import com.nathan.twitchdropsminer.android.data.model.RuntimeActivity
import com.nathan.twitchdropsminer.android.data.model.RuntimeSnapshot
import com.nathan.twitchdropsminer.android.data.twitch.CategorySearchRequest
import com.nathan.twitchdropsminer.android.data.twitch.TwitchCategoryPage
import com.nathan.twitchdropsminer.android.runtime.CampaignPrioritySelector
import com.nathan.twitchdropsminer.android.data.model.withRewardEligibility
import com.nathan.twitchdropsminer.android.data.model.expiredAt
import com.nathan.twitchdropsminer.android.data.model.upcomingAt
import com.nathan.twitchdropsminer.android.data.model.hasClaimedDropProgress
import com.nathan.twitchdropsminer.android.data.model.hasViewingProgress
import com.nathan.twitchdropsminer.android.data.model.timing
import java.time.Duration
import java.time.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class StateJson(
    private val startedAt: Instant = Instant.now(),
) {
    private val json = Json { explicitNulls = true }

    fun encodeCategories(request: CategorySearchRequest, page: TwitchCategoryPage): String = buildJsonObject {
        put("query", request.query)
        put("categories", page.categories.take(request.limit).toJsonArray { category ->
            buildJsonObject { put("id", category.id); put("name", category.name) }
        })
        put("nextCursor", if (request.supportsPagination) page.nextCursor else null)
    }.toString()

    fun encode(
        snapshot: RuntimeSnapshot,
        settings: AppSettings,
        logs: List<LocalLogEntry>,
        discord: DiscordStatus = DiscordStatus(),
    ): String {
        val now = Instant.now()
        return json.encodeToString(
            JsonObject.serializer(),
            buildJsonObject {
                putJson("server") {
                    put("version", "0.1.0")
                    putJson("discord") {
                        put("configured", discord.configured)
                        put("delivery", discord.delivery.name.lowercase())
                    }
                    put("now", now.toString())
                    put("uptimeSeconds", Duration.between(startedAt, now).seconds.coerceAtLeast(0))
                }
                put("settings", settings.toJson())
                put("snapshot", snapshot.toJson(settings, now))
                put("logs", logs.tailToJsonArray(250, LocalLogEntry::toJson))
            },
        )
    }
}

private fun AppSettings.toJson(): JsonObject = buildJsonObject {
    put("watchIntervalSeconds", watchIntervalSeconds)
    put("inventoryRefreshMinutes", inventoryRefreshMinutes)
    put("fallbackToOtherGames", fallbackToOtherGames)
    put("preferFollowedChannels", preferFollowedChannels)
    put("deadlineAware", deadlineAware)
    put("operationalAlerts", operationalAlerts)
    put("upgradeRetainedBrowser", upgradeRetainedBrowser)
    put("debugLogging", debugLogging)
    put("allowedRewardTypes", allowedRewardTypes.sorted().toJsonArray { buildStringJson(it) })
    put("excludedRewardNames", excludedRewardNames.toJsonArray { buildStringJson(it) })
    put("selectedGamePriority", selectedGamePriority.toJsonArray { buildStringJson(it) })
    put("excludedCampaignIds", excludedCampaignIds.sorted().toJsonArray { buildStringJson(it) })
    put(
        "autoModePriorityOrder",
        autoModePriorityOrder.toJsonArray { option ->
            buildJsonObject {
                put("key", option.storageKey)
                put("title", option.title)
                put("description", option.description)
            }
        },
    )
}

private fun RuntimeSnapshot.toJson(settings: AppSettings, now: Instant): JsonObject = buildJsonObject {
    put("phase", phase.name.lowercase())
    put("currentTask", SafeText.diagnostic(currentTask))
    put("progressSummary", SafeText.diagnostic(progressSummary))
    putInstant("lastUpdate", lastUpdate)
    put("account", account.toJson())
    put("loginAttempt", loginAttempt)
    put("miningRequested", miningRequested)
    put("claimRevision", claimRevision)
    putNullable("claimIssue", claimIssue)
    putJson("sessionHealth") {
        put("renewalMode", health.renewalMode)
        put("restartCapable", health.restartCapable)
        putInstant("validatedAt", health.validatedAt)
        putInstant("renewedAt", health.renewedAt)
        putInstant("nextValidationAt", health.nextValidationAt)
        putInstant("nextRenewalAt", health.nextRenewalAt)
        putInstant("oauthExpiresAt", health.oauthExpiresAt)
        putInstant("proofExpiresAt", health.proofExpiresAt)
        putNullable("validationIssue", health.validationIssue)
        put("renewing", health.renewing)
    }
    val queue = CampaignPrioritySelector.orderedCandidates(settings, campaigns, now)
        .filter { it.id != activeCampaign?.id }.take(5)
    val nextDrops = queue.associate { it.id to it.watchableDrop(now = now)?.id }
    put("campaigns", campaigns.toJsonArray { it.toJson(settings, now, nextDrops[it.id]) })
    put("rewardCampaignsAvailable", rewardCampaignsAvailable)
    put("rewardCampaignsStatus", rewardCampaignsStatus)
    put("inventorySource", inventorySource)
    put("inventoryComplete", inventoryComplete)
    putNullable("inventoryStatus", inventoryStatus?.let { SafeText.diagnostic(it) })
    putInstant("catalogUpdatedAt", catalogUpdatedAt)
    putInstant("rewardCatalogUpdatedAt", rewardCatalogUpdatedAt)
    put("progressStatus", progressStatus)
    putNullable("progressStatusDetail", progressStatusDetail?.let { SafeText.diagnostic(it) })
    put("rewardCampaigns", rewardCampaigns.toJsonArray { campaign ->
        buildJsonObject {
            put("id", campaign.id)
            put("name", campaign.name)
            putNullable("brand", campaign.brand)
            putNullable("gameName", campaign.gameName)
            putNullable("summary", campaign.summary)
            putInstant("startsAt", campaign.startsAt)
            putInstant("endsAt", campaign.endsAt)
            put("rewardNames", campaign.rewardNames.toJsonArray { buildStringJson(it) })
            put("rewardGroups", campaign.rewardGroups.toJsonArray { group -> buildJsonObject {
                put("rewardNames", group.rewardNames.toJsonArray { buildStringJson(it) })
                put("timesEarned", group.timesEarned)
            } })
        }
    })
    put("selectionPreview", queue.toJsonArray { buildStringJson(it.id) })
    put("channels", channels.toJsonArray(Channel::toJson))
    put("activity", activity.tailToJsonArray(100, RuntimeActivity::toJson))
    put("currentChannel", currentChannel?.toJson() ?: JsonNull)
    put("activeCampaign", activeCampaign?.toJson(settings, now) ?: JsonNull)
    put("activeDrop", activeDrop?.let { it.toJson(activeCampaign?.awaitsAccountLink(it) == true) } ?: JsonNull)
    put("dropsClaimedThisSession", dropsClaimedThisSession)
    put("miningActive", miningActive)
    put("channelSearchInProgress", channelSearchInProgress)
    putNullable("error", error?.let { SafeText.diagnostic(it) })
    put("activeCampaignCount", campaigns.count { it.isActiveAt(now) })
}

private fun LoginSession.toJson(): JsonObject = buildJsonObject {
    put("capabilities", capabilities?.let { policy -> buildJsonObject {
        put("method", policy.method)
        put("discovery", if (policy.publicCatalog) "twitch_public_catalog" else "twitch")
        put("openRewardCampaigns", policy.openRewardCampaigns)
        put("currentSession", true)
        put("accountInventory", true)
        put("automaticClaims", true)
        put("renewal", policy.renewal)
    } } ?: JsonNull)
    put("method", method)
    put("state", state.name.lowercase())
    put("reconnectRequired", reconnectRequired || browserRenewalNotice?.reconnect == true || state == LoginState.Expired)
    put("statusText", SafeText.diagnostic(statusText))
    put("browserRenewal", browserRenewalNotice?.let { notice -> buildJsonObject {
        put("message", notice.message)
        put("proofExpired", browserProofExpired)
        putInstant("retryAt", browserRetryAt)
    } } ?: JsonNull)
    putNullable("userId", userId)
    putNullable("username", username.takeIf { isAuthenticated })
    putNullable("oauthUrl", oauthUrl?.takeIf(::isExpectedTwitchActivationUrl))
    putNullable("oauthCode", oauthCode)
    putInstant("expiresAt", expiresAt)
    putInstant("verificationExpiresAt", verificationExpiresAt)
    put("authenticated", isAuthenticated)
    put("actionRequired", isActionRequired)
}

private fun Campaign.toJson(settings: AppSettings, now: Instant, nextDropId: String? = null): JsonObject = buildJsonObject {
    put("id", id)
    put("name", name)
    put("gameName", gameName)
    putNullable("gameBoxArtUrl", gameBoxArtUrl)
    putNullable("campaignUrl", campaignUrl)
    putNullable("linkUrl", linkUrl)
    putInstant("startsAt", startsAt)
    putInstant("endsAt", endsAt)
    put("linked", linked)
    put("linkStatusKnown", linkStatusKnown)
    put("publicCatalog", publicCatalog)
    putNullable("discoverySource", tvSource?.wireName)
    put("accountStateUsable", accountStateUsable)
    put("active", isActiveAt(now))
    put("upcoming", upcomingAt(now))
    put("expired", expiredAt(now))
    put("stale", stale)
    put("claimedDrops", claimedDrops)
    put("totalDrops", totalDrops)
    put("remainingMinutes", remainingMinutes)
    put("progress", progress.toDouble())
    put("selected", settings.isCampaignSelected(this@toJson))
    put("excluded", settings.isCampaignExcluded(this@toJson))
    put("priorityIndex", settings.gamePriorityIndex(gameName) ?: -1)
    val filtered = withRewardEligibility(settings, now)
    put("earnable", filtered.canEarnLocallyAt(now))
    if (nextDropId != null) {
        val timing = filtered.timing(now)
        putJson("queueEstimate") {
            put("minutes", timing.minutes)
            put("marginSeconds", timing.marginSeconds)
            putInstant("deadline", timing.deadline)
            put("pendingPrerequisite", timing.pendingPrerequisite)
            put("reason", settings.gamePriorityIndex(gameName)?.let { "Priority ${it + 1}" } ?: when {
                !linked && linkStatusKnown -> "Unlinked trial"
                filtered.hasClaimedDropProgress -> "Previous claims"
                filtered.hasViewingProgress(now) -> "In progress"
                else -> "Auto Mode"
            })
        }
    }
    putNullable("nextDropId", nextDropId)
    put("drops", filtered.drops.toJsonArray { it.toJson(awaitsAccountLink(it)) })
}

private fun CampaignDrop.toJson(awaitingAccountLink: Boolean): JsonObject = buildJsonObject {
    put("id", id)
    put("name", name)
    put("currentMinutes", currentMinutes)
    put("progressKnown", progressKnown)
    put("stale", stale)
    put("requiredMinutes", requiredMinutes)
    put("remainingMinutes", remainingMinutes)
    put("progress", progressFraction.toDouble())
    put("claimed", isClaimed)
    put("canClaim", canClaim && !awaitingAccountLink)
    put("awaitingAccountLink", awaitingAccountLink)
    putNullable("blockedReason", blockedReason)
    put("eligibleByFilter", eligibleByFilter)
    put("preconditionDropIds", preconditionDropIds.toJsonArray { buildStringJson(it) })
    put("completed", hasCompletedProgress)
    putInstant("startsAt", startsAt)
    putInstant("endsAt", endsAt)
    put("rewards", rewards.toJsonArray(DropReward::toJson))
}

private fun DropReward.toJson(): JsonObject = buildJsonObject {
    put("name", name)
    put("type", type)
    putNullable("imageUrl", imageUrl)
}

private fun Channel.toJson(): JsonObject = buildJsonObject {
    put("id", id)
    put("name", name)
    put("login", login)
    putNullable("game", game)
    viewers?.let { put("viewers", it) } ?: put("viewers", JsonNull)
    put("online", online)
    put("dropsEnabled", dropsEnabled)
    put("aclBased", aclBased)
    put("watching", watching)
    putNullable("title", title)
    put("statusLabel", statusLabel)
}

private fun RuntimeActivity.toJson(): JsonObject = buildJsonObject {
    put("timestamp", timestamp.toString())
    put("state", state.name.lowercase())
    put("title", SafeText.diagnostic(title))
    putNullable("detail", detail?.let { SafeText.diagnostic(it) })
}

private fun LocalLogEntry.toJson(): JsonObject = buildJsonObject {
    put("timestamp", timestamp.toString())
    put("level", level)
    put("message", SafeText.diagnostic(message, 1_024))
}

private inline fun JsonObjectBuilder.putJson(name: String, block: JsonObjectBuilder.() -> Unit) {
    put(name, buildJsonObject(block))
}

private fun JsonObjectBuilder.putNullable(name: String, value: String?) {
    if (value == null) put(name, JsonNull) else put(name, value)
}

private fun JsonObjectBuilder.putInstant(name: String, value: Instant?) {
    putNullable(name, value?.toString())
}

private fun buildStringJson(value: String) = kotlinx.serialization.json.JsonPrimitive(value)

private inline fun <T> Iterable<T>.toJsonArray(transform: (T) -> kotlinx.serialization.json.JsonElement): JsonArray =
    buildJsonArray { forEach { add(transform(it)) } }

private inline fun <T> List<T>.tailToJsonArray(
    maximumSize: Int,
    transform: (T) -> kotlinx.serialization.json.JsonElement,
): JsonArray = buildJsonArray {
    val firstIndex = (this@tailToJsonArray.size - maximumSize).coerceAtLeast(0)
    for (index in firstIndex until this@tailToJsonArray.size) {
        add(transform(this@tailToJsonArray[index]))
    }
}

private fun isExpectedTwitchActivationUrl(value: String): Boolean {
    val uri = runCatching { java.net.URI(value) }.getOrNull() ?: return false
    return uri.scheme.equals("https", ignoreCase = true) &&
        uri.host?.lowercase() in setOf("www.twitch.tv", "twitch.tv") &&
        uri.path.orEmpty().trimEnd('/') == "/activate" &&
        uri.rawUserInfo == null
}
