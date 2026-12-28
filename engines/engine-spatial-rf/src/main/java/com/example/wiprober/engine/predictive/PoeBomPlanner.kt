package com.example.wiprober.engine.predictive

import com.example.wiprober.JsonModel

/** One hardware model line in a predictive RF Bill of Materials (PoE budget). */
@JsonModel
data class PoeBomEntry(
    val profileId: String,
    val profileName: String,
    val vendor: String,
    val poeStandard: PoeStandard,
    val unitWatts: Float,
    val quantity: Int,
    val subtotalWatts: Float
)

/** Aggregate PoE switch power budget & port breakdown for active [PlacedAp] deployments. */
@JsonModel
data class PoeBomSummary(
    val entries: List<PoeBomEntry> = emptyList(),
    val totalActiveAps: Int = 0,
    val totalPoeWatts: Float = 0f,
    val headroomPercent: Float = 20f,
    val recommendedSwitchBudgetWatts: Float = 0f,
    val portsByStandard: Map<PoeStandard, Int> = emptyMap()
)

/** Pure-JVM PoE BOM calculator with configurable safety headroom. */
object PoeBomPlanner {
    fun compute(aps: List<PlacedAp>, headroomPercent: Float = 20f): PoeBomSummary {
        val safeHeadroom = if (headroomPercent.isFinite()) headroomPercent.coerceIn(0f, 100f) else 20f
        val active = aps.filter { it.enabled }
        if (active.isEmpty()) {
            return PoeBomSummary(headroomPercent = safeHeadroom)
        }
        val grouped = LinkedHashMap<String, MutableList<PlacedAp>>()
        val ports = LinkedHashMap<PoeStandard, Int>()
        var totalWatts = 0f
        for (ap in active) {
            grouped.getOrPut(ap.profile.id) { mutableListOf() } += ap
            ports[ap.profile.poeStandard] = (ports[ap.profile.poeStandard] ?: 0) + 1
            totalWatts += ap.profile.maxPoeWatts
        }
        val entries = grouped.values.map { list ->
            val p = list.first().profile
            PoeBomEntry(
                profileId = p.id,
                profileName = p.name,
                vendor = p.vendor,
                poeStandard = p.poeStandard,
                unitWatts = p.maxPoeWatts,
                quantity = list.size,
                subtotalWatts = p.maxPoeWatts * list.size
            )
        }.sortedByDescending { it.subtotalWatts }
        val recommended = totalWatts * (1f + safeHeadroom / 100f)
        return PoeBomSummary(
            entries = entries,
            totalActiveAps = active.size,
            totalPoeWatts = totalWatts,
            headroomPercent = safeHeadroom,
            recommendedSwitchBudgetWatts = recommended,
            portsByStandard = ports
        )
    }
}
