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

internal fun Campaign.timing(now: Instant): CampaignTiming {
    var finish = now
    var minimum: Long? = null
    var deadline: Instant? = null
    var minutes = 0L
    val remaining = drops.filter { it.eligibleByFilter && !it.isClaimed && !it.stale }
    val waiting = remaining.any { it.blockedReason == "Waiting for prerequisite claims" }
    for (drop in remaining.inEarningOrder()) {
        if (!drop.progressKnown && !drop.canClaim) return CampaignTiming(null, null, null, waiting)
        if (drop.canClaim || drop.hasCompletedProgress) continue
        finish = maxOf(finish, drop.startsAt ?: now, startsAt ?: now).plusSeconds(drop.remainingMinutes * 60L)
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
