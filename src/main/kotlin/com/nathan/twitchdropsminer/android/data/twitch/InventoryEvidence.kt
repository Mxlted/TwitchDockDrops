package com.nathan.twitchdropsminer.android.data.twitch

import kotlinx.serialization.json.*

internal fun JsonElement?.inventoryId(): String? =
    (this as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf {
        it.isNotBlank() && it.length <= 2048 && it == it.trim() && it.none(Char::isISOControl)
    }

/** Convert response-local paths to stable identities before filtering, sorting or merging.
 * An error without a usable scope cannot safely be attributed to a particular account row. */
internal class InventoryEvidence {
    private val campaigns = mutableSetOf<String>()
    private val rejectedDrops = mutableSetOf<String>()
    val drops: Set<String> get() = rejectedDrops
    private val owners = mutableMapOf<String, String>()
    private val links = mutableMapOf<String, JsonElement>()
    private val states = mutableMapOf<String, JsonObject>()
    private val statusByCampaign = mutableMapOf<String, String>()
    private val gameByCampaign = mutableMapOf<String, String>()
    var unknownScope = false
        private set
    var awardsUsable = true
        private set
    var partial = false
        private set

    fun rejected(id: String) = unknownScope || id in campaigns

    private fun reject(id: String?) {
        partial = true
        if (id != null) campaigns += id
    }

    fun inspectErrors(response: JsonObject, rows: JsonArray, summaries: Boolean) {
        val path = if (summaries) listOf("currentUser", "dropCampaigns")
            else listOf("currentUser", "inventory", "dropCampaignsInProgress")
        for (error in (response["errors"] as? JsonArray).orEmpty()) {
            val parts = (error as? JsonObject)?.get("path") as? JsonArray
            val fields = parts.orEmpty().map { (it as? JsonPrimitive)?.takeIf { part -> part.isString }?.content }
            if (summaries && fields.firstOrNull() == "rewardCampaignsAvailableToUser") continue
            if (!summaries && fields.take(3) == listOf("currentUser", "inventory", "gameEventDrops")) {
                awardsUsable = false
                continue
            }
            val row = if (parts != null && fields.take(path.size) == path)
                rows.getOrNull(parts.indexAt(path.size)) as? JsonObject else null
            if (row == null || parts == null || row["id"].inventoryId() == null) {
                unknownScope = true
                awardsUsable = false
            } else rejectField(row, parts.drop(path.size + 1))
        }
    }

    fun inspect(response: JsonObject, rows: JsonArray, summaries: Boolean): List<JsonObject> {
        inspectErrors(response, rows, summaries)
        val seen = mutableSetOf<String>()
        return rows.mapNotNull { value ->
            val row = value as? JsonObject
            val id = row?.get("id").inventoryId()
            val status = row?.get("status")
            if (row == null || id == null || !seen.add(id) || (summaries && status == null)) {
                reject(id)
                null
            } else {
                observe(id, row)
                row.takeUnless { summaries && status == JsonPrimitive("EXPIRED") }
            }
        }
    }

    /** An in-progress projection can omit the prerequisite field returned by campaign details.
     * Never synthesize an empty prerequisite list just because the preferred projection won. */
    fun withPrerequisites(row: JsonObject): JsonObject {
        val rewards = row["timeBasedDrops"] as? JsonArray ?: return row
        val merged = rewards.map { element ->
            val drop = element as? JsonObject ?: return@map element
            if ("preconditionDrops" in drop) return@map drop
            val parents = states[drop["id"].inventoryId()]?.get("preconditionDrops") ?: return@map drop
            JsonObject(drop + ("preconditionDrops" to parents))
        }
        return JsonObject(row + ("timeBasedDrops" to JsonArray(merged)))
    }

    fun inspectDetail(id: String, response: JsonObject?): JsonObject? {
        val detail = ((response?.get("data") as? JsonObject)?.get("user") as? JsonObject)?.get("dropCampaign") as? JsonObject
        if (detail == null || detail["id"].inventoryId() != id) {
            reject(id)
            return null
        }
        for (error in (response["errors"] as? JsonArray).orEmpty()) {
            val path = (error as? JsonObject)?.get("path") as? JsonArray
            if (path?.take(2) == listOf(JsonPrimitive("user"), JsonPrimitive("dropCampaign")))
                rejectField(detail, path.drop(2))
            else reject(id)
        }
        observe(id, detail)
        return detail
    }

    private fun List<JsonElement>.indexAt(i: Int) =
        (getOrNull(i) as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull ?: -1

    private fun rejectField(row: JsonObject, path: List<JsonElement>) {
        partial = true
        val drop = (row["timeBasedDrops"] as? JsonArray)?.getOrNull(path.indexAt(1)) as? JsonObject
        val id = drop?.get("id").inventoryId()
        if (path.firstOrNull() == JsonPrimitive("timeBasedDrops") && id != null) rejectedDrops += id
        else reject(row["id"].inventoryId())
    }

    private fun observe(campaign: String, row: JsonObject) {
        val status = row["status"]
        if (status != null) {
            val value = status.inventoryId()
            if (value == null || value !in setOf("ACTIVE", "UPCOMING", "EXPIRED") ||
                statusByCampaign.getOrPut(campaign) { value } != value) reject(campaign)
        }
        val game = (row["game"] as? JsonObject)?.get("id")
        if (game != null && game != JsonNull) {
            val id = game.inventoryId()
            if (id == null || gameByCampaign.getOrPut(campaign) { id } != id) reject(campaign)
        }
        val account = row["self"]
        if (account != null && account != JsonNull && account !is JsonObject) reject(campaign)
        val link = (account as? JsonObject)?.get("isAccountConnected")
        if (link != null && link != JsonNull && (link !in listOf(JsonPrimitive(true), JsonPrimitive(false)) ||
                links.getOrPut(campaign) { link } != link)) reject(campaign)
        val seen = mutableSetOf<String>()
        for (value in (row["timeBasedDrops"] as? JsonArray).orEmpty()) {
            val drop = value as? JsonObject
            val id = drop?.get("id").inventoryId()
            if (drop == null || id == null) {
                partial = true
                continue
            }
            val self = drop["self"] as? JsonObject
            val instance = self?.get("dropInstanceID")
            val flag = self?.get("isClaimed")
            if ((drop["self"] != null && drop["self"] != JsonNull && self == null) ||
                (instance != null && instance != JsonNull && instance.inventoryId() == null) ||
                (flag != null && flag != JsonNull && flag !in listOf(JsonPrimitive(true), JsonPrimitive(false)))) {
                rejectedDrops += id
                partial = true
            }
            val state = buildJsonObject {
                for (field in listOf("isClaimed", "dropInstanceID")) self?.get(field)?.takeUnless { it == JsonNull }?.let { put(field, it) }
                for (field in listOf("preconditionDrops", "requiredMinutesWatched")) drop[field]?.let { put(field, it) }
            }
            val prior = states[id].orEmpty()
            if (!seen.add(id) || owners.getOrPut(id) { campaign } != campaign ||
                state.any { (key, evidence) -> key in prior && prior[key] != evidence }) {
                rejectedDrops += id
                partial = true
            }
            states[id] = JsonObject(prior + state)
        }
    }
}
