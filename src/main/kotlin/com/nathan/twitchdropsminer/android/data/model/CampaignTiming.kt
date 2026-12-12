package com.nathan.twitchdropsminer.android.data.model

import java.time.Duration
import java.time.Instant

/** Estimate a single uninterrupted watch in earning order. Never infer unknown progress. */
internal data class CampaignTiming(
    val minutes: Long?,
    val marginSeconds: Long?,
    val deadline: Instant?,
    val pendingPrerequisite: Boolean,
) {
    val rank: Int get() = when {
        marginSeconds == null -> 1
        marginSeconds < 0 -> 2
        else -> 0
    }
}

internal val Campaign.hasClaimedDropProgress: Boolean
    get() = !stale && accountStateUsable && drops.any { !it.stale && it.eligibleByFilter && it.isClaimed }

internal fun Campaign.hasViewingProgress(now: Instant): Boolean =
    !stale && accountStateUsable && drops.any {
        it.isWatchableAt(now) && !it.isClaimed && it.progressKnown && it.watchedMinutes > 0 &&
            !it.hasCompletedProgress && isDropUnlocked(it)
    }

/** Both the selector and the estimate prefer a known partial reward in earning order. */
internal fun List<CampaignDrop>.nextWatch(preferred: String? = null) =
    firstOrNull { it.id == preferred } ?: firstOrNull { it.progressKnown && it.watchedMinutes > 0 } ?: firstOrNull()

internal fun Campaign.timing(now: Instant): CampaignTiming {
    var finish = maxOf(now, startsAt ?: now)
    var minimum: Long? = null
    var deadline: Instant? = null
    var minutes = 0L
    val remaining = drops.inEarningOrder().filter { it.eligibleByFilter && !it.isClaimed && !it.stale }.toMutableList()
    val done = drops.filter { it.isClaimed && !it.stale }.mapTo(mutableSetOf()) { it.id }
    val waiting = remaining.any { drop -> drop.preconditionDropIds.any { it !in done } }
    val unknown = CampaignTiming(null, null, null, waiting)
    if (stale || !accountStateUsable || remaining.any { (!it.progressKnown && !it.canClaim) || awaitsAccountLink(it) }) return unknown

    // Assume immediate successful claims for costing only. Actual selection still requires
    // confirmed claims. Finish each shared prerequisite once before unlocking its children.
    while (remaining.isNotEmpty()) {
        val unlocked = remaining.filter { done.containsAll(it.preconditionDropIds) }
        if (unlocked.isEmpty()) return unknown
        val ready = unlocked.filter { it.startsAt == null || it.startsAt <= finish }
        val claim = ready.firstOrNull { it.canClaim || it.hasCompletedProgress }
        val drop = claim ?: ready.nextWatch()
        if (drop == null) {
            finish = unlocked.mapNotNull { it.startsAt }.minOrNull() ?: return unknown
            continue
        }
        remaining.remove(drop)
        done += drop.id
        if (claim != null) continue
        finish = finish.plusSeconds(drop.remainingMinutes * 60L)
        minutes += drop.remainingMinutes
        val end = listOfNotNull(endsAt, drop.endsAt).minOrNull() ?: continue
        val margin = Duration.between(finish, end).seconds
        if (minimum == null || margin < minimum) {
            minimum = margin
            deadline = end
        }
    }
    return CampaignTiming(minutes, minimum, deadline, waiting)
}

internal fun Campaign.expiredAt(now: Instant) = expired || (endsAt != null && now >= endsAt)
internal fun Campaign.upcomingAt(now: Instant) = !expiredAt(now) && (startsAt?.let { it > now } ?: upcoming)

/** Local projection changes only. This timer never schedules upstream inventory work. */
internal fun RuntimeSnapshot.nextDisplayBoundary(now: Instant): Instant? {
    var next: Instant? = null
    fun consider(time: Instant?) {
        if (time != null && time > now && time < (next ?: Instant.MAX)) next = time
    }
    for (campaign in campaigns) {
        consider(campaign.startsAt)
        consider(campaign.endsAt)
        for (drop in campaign.drops) {
            consider(drop.startsAt)
            consider(drop.endsAt)
            val end = listOfNotNull(campaign.endsAt, drop.endsAt).minOrNull()
            if (end != null && !drop.isClaimed && drop.remainingMinutes > 0)
                consider(end.minusSeconds(drop.remainingMinutes * 60L).plusMillis(1))
        }
    }
    if (campaigns.any { it.isActiveAt(now) && it.drops.any { drop -> !drop.isClaimed } })
        consider(now.truncatedTo(java.time.temporal.ChronoUnit.MINUTES).plusSeconds(60))
    return next
}
