package com.nathan.twitchdropsminer.android.data.model

import java.time.Instant

private val TwitchOnlyRewardTypes = setOf("BADGE", "EMOTE")

enum class LoginState {
    Unknown,
    LoggedOut,
    LoginRequired,
    Verifying,
    Renewing,
    LoggedIn,
    Expired,
}

data class LoginSession(
    val state: LoginState = LoginState.Unknown,
    val statusText: String = "Unknown",
    val userId: String? = null,
    val oauthUrl: String? = null,
    val oauthCode: String? = null,
    val deviceCode: String? = null,
    val expiresAt: Instant? = null,
    val method: String = "device",
    val username: String? = null,
    val capabilities: SessionCapabilities? = null,
    val browserRenewalNotice: BrowserRenewalNotice? = null,
    val browserProofExpired: Boolean = false,
    val browserRetryAt: Instant? = null,
    val reconnectRequired: Boolean = false,
) {
    val isAuthenticated: Boolean
        get() = state == LoginState.LoggedIn

    val isActionRequired: Boolean
        get() = state == LoginState.LoginRequired || oauthCode != null

    val tvAccessPaused: Boolean
        get() = method == "android_tv" && (state == LoginState.Renewing || state == LoginState.Expired)
}

data class StoredTwitchSession(
    val accessToken: String,
    val userId: String,
    val deviceId: String,
    val savedAt: Instant,
    val browserContext: BrowserSessionContext? = null,
    val username: String? = null,
    val clientId: String? = null,
    val refreshToken: String? = null,
    val tokenExpiresAt: Instant? = null,
    val renewedAt: Instant? = null,
)

data class MinerStatus(
    val statusText: String,
    val login: LoginSession,
    val manualMode: Boolean = false,
    val manualGame: String? = null,
    val manualChannel: String? = null,
    val dropsClaimedThisSession: Int = 0,
)

data class DropReward(
    val name: String,
    val type: String,
    val imageUrl: String? = null,
    val id: String? = null,
)

data class CampaignDrop(
    val id: String,
    val name: String,
    val currentMinutes: Int,
    val requiredMinutes: Int,
    val progress: Float,
    val isClaimed: Boolean,
    val canClaim: Boolean,
    val rewards: List<DropReward>,
    val startsAt: Instant? = null,
    val endsAt: Instant? = null,
    val claimId: String? = null,
    val preconditionDropIds: List<String> = emptyList(),
    val blockedReason: String? = null,
    val eligibleByFilter: Boolean = true,
    val claimEvidenceKnown: Boolean = false,
    val progressKnown: Boolean = true,
    val stale: Boolean = false,
) {
    val watchedMinutes: Int
        get() = if (requiredMinutes > 0) {
            currentMinutes.coerceIn(0, requiredMinutes)
        } else {
            currentMinutes.coerceAtLeast(0)
        }

    val remainingMinutes: Int
        get() = (requiredMinutes - watchedMinutes).coerceAtLeast(0)

    val progressFraction: Float
        get() = when {
            isClaimed -> 1f
            requiredMinutes > 0 -> watchedMinutes.toFloat() / requiredMinutes.toFloat()
            else -> progress.coerceIn(0f, 1f)
        }

    val hasCompletedProgress: Boolean
        get() = progressKnown && requiredMinutes > 0 && currentMinutes >= requiredMinutes
}

enum class TvCampaignSource(val wireName: String) {
    AccountInventory("account_inventory"), PublicCatalog("public_catalog"), Retained("retained");
}

/** Public liveness hints can order existing participants. They never grant eligibility. */
data class TvParticipantHints(val readAt: Instant, val loginsById: Map<Long, String>) {
    fun recent(now: Instant) = readAt >= now.minusSeconds(600) && readAt <= now.plusSeconds(60)
}

data class Campaign(
    val id: String,
    val name: String,
    val gameName: String,
    val gameBoxArtUrl: String? = null,
    val campaignUrl: String? = null,
    val linkUrl: String? = null,
    val startsAt: Instant? = null,
    val endsAt: Instant? = null,
    val linked: Boolean = false,
    val linkStatusKnown: Boolean = true,
    val active: Boolean = false,
    val upcoming: Boolean = false,
    val expired: Boolean = false,
    val claimedDrops: Int = 0,
    val totalDrops: Int = 0,
    val drops: List<CampaignDrop> = emptyList(),
    val allowedChannels: List<Channel> = emptyList(),
    val selected: Boolean = false,
    val gameId: String? = null,
    val publicCatalog: Boolean = false,
    val accountStateUsable: Boolean = true,
    val stale: Boolean = false,
    val previouslyUnlinked: Boolean = false,
    val tvSource: TvCampaignSource? = null,
    val tvParticipantHints: TvParticipantHints? = null,
) {
    // Public discovery permits a supervised attempt, never an assertion of linkage.
    val canProbeAccount: Boolean
        get() = accountStateUsable && (linked || (publicCatalog && !linkStatusKnown))
    fun permitsCrossCategoryChannel(channel: Channel): Boolean =
        gameId in setOf("509663", "509672") && allowedChannels.any {
            it.id > 0 && it.id == channel.id && it.login.equals(channel.login, ignoreCase = true)
        }

    fun matchesStreamCategory(channel: Channel): Boolean =
        if (gameId != null && channel.gameId != null) gameId == channel.gameId
        else gameName.equals(channel.game, ignoreCase = true)

    fun includesStream(channel: Channel): Boolean =
        if (!matchesStreamCategory(channel)) permitsCrossCategoryChannel(channel)
        else allowedChannels.isEmpty() || allowedChannels.any {
            (it.id <= 0 || it.id == channel.id) && it.login.equals(channel.login, ignoreCase = true)
        }

    val progress: Float
        get() = drops.watchProgressFraction()

    val statusLabel: String
        get() = when {
            active -> "Active"
            upcoming -> "Upcoming"
            expired -> "Expired"
            else -> "Unknown"
        }

    val remainingMinutes: Int
        get() = drops.sumOf { it.remainingMinutes }

    val hasEarnableDrops: Boolean
        get() = hasEarnableDropsAt(Instant.now())

    val unlinkedForClaims: Boolean
        get() = !linked && (linkStatusKnown || previouslyUnlinked)

    fun claimRequiresAccountLink(drop: CampaignDrop): Boolean =
        unlinkedForClaims && (drop.rewards.isEmpty() || drop.rewards.any { it.filterType() !in TwitchOnlyRewardTypes })

    fun awaitsAccountLink(drop: CampaignDrop): Boolean =
        !drop.isClaimed && (drop.canClaim || drop.hasCompletedProgress) && claimRequiresAccountLink(drop)

    fun hasEarnableDropsAt(now: Instant): Boolean = drops.any {
            !it.stale && !it.isClaimed && !awaitsAccountLink(it) &&
                (
                    (it.remainingMinutes > 0 && it.isWatchableAt(now)) ||
                        it.canClaim ||
                        it.hasCompletedProgress
                    )
        }

    fun isActiveAt(now: Instant): Boolean {
        if (expired || (endsAt != null && !now.isBefore(endsAt))) {
            return false
        }
        if (startsAt != null && now.isBefore(startsAt)) {
            return false
        }
        return active || (startsAt != null && !now.isBefore(startsAt))
    }

    fun isWatchableAt(now: Instant): Boolean =
        isActiveAt(now) && drops.any { drop ->
            !drop.isClaimed &&
                drop.requiredMinutes > 0 &&
                drop.remainingMinutes > 0 &&
                !drop.hasCompletedProgress &&
                drop.isWatchableAt(now)
        }

    val isKnownUnlinked: Boolean
        get() = !linked && (linkStatusKnown || (!publicCatalog && linkUrl != null))

    val canEarnLocally: Boolean
        get() = canEarnLocallyAt(Instant.now())

    fun canEarnLocallyAt(now: Instant): Boolean =
        isActiveAt(now) && canProbeAccount && hasEarnableDropsAt(now)

    val canTryUnlinkedLocally: Boolean
        get() = canTryUnlinkedLocallyAt(Instant.now())

    fun canTryUnlinkedLocallyAt(now: Instant): Boolean =
        isActiveAt(now) && accountStateUsable && isKnownUnlinked && hasEarnableDropsAt(now)

    fun watchableDrop(
        preferredDropId: String? = null,
        now: Instant = Instant.now(),
    ): CampaignDrop? {
        if (stale || !accountStateUsable || !isActiveAt(now)) return null
        val orderedDrops = drops.inEarningOrder()
        val knownDropIds = drops.mapTo(mutableSetOf()) { drop -> drop.id }
        val claimedDropIds = drops
            .asSequence()
            .filter { drop -> drop.isClaimed && !drop.stale }
            .map { drop -> drop.id }
            .toSet()
        val farmableDrops = orderedDrops.filter { drop ->
            !drop.stale && !drop.isClaimed && !awaitsAccountLink(drop) &&
                drop.requiredMinutes > 0 &&
                drop.remainingMinutes > 0 &&
                !drop.hasCompletedProgress &&
                drop.isWatchableAt(now) &&
                drop.hasSatisfiedPrerequisites(knownDropIds, claimedDropIds)
        }
        return farmableDrops.firstOrNull { drop -> drop.id == preferredDropId }
            ?: farmableDrops.firstOrNull { drop -> drop.watchedMinutes > 0 }
            ?: farmableDrops.firstOrNull()
    }

    fun activeDrop(
        preferredDropId: String? = null,
        now: Instant = Instant.now(),
    ): CampaignDrop? {
        val orderedDrops = drops.inEarningOrder()
        val knownDropIds = drops.mapTo(mutableSetOf()) { drop -> drop.id }
        val claimedDropIds = drops
            .asSequence()
            .filter { drop -> drop.isClaimed && !drop.stale }
            .map { drop -> drop.id }
            .toSet()
        val preferredDrop = preferredDropId?.let { id ->
            drops.firstOrNull { drop ->
                drop.id == id &&
                    !drop.stale && !drop.isClaimed && !awaitsAccountLink(drop) &&
                    (
                        (
                            drop.requiredMinutes > 0 &&
                                !drop.hasCompletedProgress &&
                                drop.isWatchableAt(now)
                            ) ||
                            drop.canClaim ||
                            drop.hasCompletedProgress
                        ) &&
                    drop.hasSatisfiedPrerequisites(knownDropIds, claimedDropIds)
            }
        }
        if (preferredDrop != null) {
            return preferredDrop
        }
        return watchableDrop(preferredDropId, now)
            ?: orderedDrops.firstOrNull { drop ->
                !drop.stale && !drop.isClaimed && !awaitsAccountLink(drop) &&
                    (drop.canClaim || drop.hasCompletedProgress) &&
                    drop.hasSatisfiedPrerequisites(knownDropIds, claimedDropIds)
            }
    }

    fun isDropUnlocked(drop: CampaignDrop): Boolean {
        val knownDropIds = drops.mapTo(mutableSetOf()) { candidate -> candidate.id }
        val claimedDropIds = drops
            .asSequence()
            .filter { candidate -> candidate.isClaimed && !candidate.stale }
            .map { candidate -> candidate.id }
            .toSet()
        return drop.hasSatisfiedPrerequisites(knownDropIds, claimedDropIds)
    }

    fun claimableDropsInEarningOrder(): List<CampaignDrop> {
        val knownDropIds = drops.mapTo(mutableSetOf()) { candidate -> candidate.id }
        val claimedDropIds = drops
            .asSequence()
            .filter { candidate -> candidate.isClaimed && !candidate.stale }
            .map { candidate -> candidate.id }
            .toSet()
        if (stale || !accountStateUsable) return emptyList()
        return drops.inEarningOrder().filter { drop ->
            !drop.stale && !drop.isClaimed && drop.eligibleByFilter && !awaitsAccountLink(drop) &&
                (drop.canClaim || drop.hasCompletedProgress) &&
                drop.hasSatisfiedPrerequisites(knownDropIds, claimedDropIds)
        }
    }
}

fun CampaignDrop.isWatchableAt(now: Instant): Boolean =
    !stale && eligibleByFilter && blockedReason == null && (startsAt == null || !now.isBefore(startsAt)) &&
        (endsAt == null || now.isBefore(endsAt))

private fun CampaignDrop.hasSatisfiedPrerequisites(
    knownDropIds: Set<String>,
    claimedDropIds: Set<String>,
): Boolean = preconditionDropIds.none { prerequisiteId ->
    prerequisiteId !in claimedDropIds
}

fun List<CampaignDrop>.inEarningOrder(): List<CampaignDrop> {
    if (size < 2) {
        return this
    }

    data class IndexedDrop(val index: Int, val drop: CampaignDrop)

    val remaining = mapIndexed(::IndexedDrop).toMutableList()
    val knownDropIds = map { drop -> drop.id }.toSet()
    val emittedDropIds = mutableSetOf<String>()
    val ordered = ArrayList<CampaignDrop>(size)
    val byRequiredTime = compareBy<IndexedDrop> { indexed ->
        indexed.drop.requiredMinutes.takeIf { minutes -> minutes > 0 } ?: Int.MAX_VALUE
    }.thenBy { indexed -> indexed.index }

    while (remaining.isNotEmpty()) {
        val ready = remaining.filter { indexed ->
            indexed.drop.preconditionDropIds.none { prerequisiteId ->
                prerequisiteId in knownDropIds && prerequisiteId !in emittedDropIds
            }
        }
        val next = (ready.ifEmpty { remaining }).minWithOrNull(byRequiredTime) ?: break
        ordered += next.drop
        emittedDropIds += next.drop.id
        remaining.remove(next)
    }
    return ordered
}

fun List<CampaignDrop>.watchProgressFraction(): Float {
    val requiredMinutes = sumOf { drop -> drop.requiredMinutes.coerceAtLeast(0) }
    if (requiredMinutes <= 0) {
        return 0f
    }
    val watchedMinutes = sumOf { drop ->
        if (drop.requiredMinutes > 0) drop.watchedMinutes else 0
    }
    return watchedMinutes.toFloat() / requiredMinutes.toFloat()
}

data class Channel(
    val id: Long,
    val name: String,
    val game: String? = null,
    val viewers: Int? = null,
    val online: Boolean = false,
    val dropsEnabled: Boolean = false,
    val aclBased: Boolean = false,
    val watching: Boolean = false,
    val broadcastId: String? = null,
    val gameId: String? = null,
    val title: String? = null,
    val login: String = name,
    val followed: Boolean = false,
) {
    val statusLabel: String
        get() = when {
            watching -> "Watching"
            online && dropsEnabled -> "Drops enabled"
            online -> "Online"
            else -> "Offline"
        }
}

data class BackendConsole(
    val lines: List<String> = emptyList(),
)
