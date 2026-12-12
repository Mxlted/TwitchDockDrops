package com.nathan.twitchdropsminer.android.data.model

internal fun CampaignDrop.asStale() = copy(stale = true, claimId = null, claimEvidenceKnown = false,
    progressKnown = false, canClaim = false, eligibleByFilter = false, blockedReason = "Waiting for fresh inventory")

internal fun Campaign.asStale() = copy(stale = true, accountStateUsable = false, drops = drops.map { it.asStale() })

/** Resolve evidence before ordering, importing history or deriving a claim ID. A failed field
 * follows its identity through joins. A claimed descendant cannot launder a broken dependency. */
internal fun Campaign.quarantineDrops(rejected: Set<String>): Campaign {
    val invalid = mutableSetOf<String>()
    val dependents = mutableMapOf<String, MutableList<String>>()
    val ids = mutableSetOf<String>()
    for (drop in drops) {
        if (!ids.add(drop.id) || drop.stale || drop.id in rejected) invalid += drop.id
        for (parent in drop.preconditionDropIds) dependents.getOrPut(parent) { mutableListOf() }.add(drop.id)
    }
    invalid += dependents.keys - ids
    if (invalid.isEmpty()) return this
    val queue = ArrayDeque(invalid)
    while (queue.isNotEmpty()) {
        for (child in dependents[queue.removeFirst()].orEmpty()) if (invalid.add(child)) queue.add(child)
    }
    val safe = drops.distinctBy { it.id }.map {
        if (it.id in invalid) it.asStale().copy(isClaimed = false) else it
    }
    return copy(drops = safe, totalDrops = safe.size, claimedDrops = safe.count { it.isClaimed })
}

/** At the account boundary every campaign has one identity and every drop has one owner. */
internal fun List<Campaign>.uniqueEvidence(): List<Campaign> {
    val campaigns = groupingBy { it.id }.eachCount()
    val seen = mutableSetOf<String>()
    val duplicates = mutableSetOf<String>()
    for (campaign in this) for (drop in campaign.drops) if (!seen.add(drop.id)) duplicates += drop.id
    return mapNotNull { campaign ->
        if (campaigns[campaign.id] != 1) null else campaign.quarantineDrops(duplicates)
    }
}
