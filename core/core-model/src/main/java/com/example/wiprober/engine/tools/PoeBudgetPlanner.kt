package com.example.wiprober.engine.tools

import com.example.wiprober.engine.predictive.ApCatalog
import com.example.wiprober.engine.predictive.ApProfile
import com.example.wiprober.engine.predictive.PlacedAp
import com.example.wiprober.engine.predictive.PoeStandard
import kotlin.math.ceil

data class PoeSwitchSpec(val modelLabel: String, val poePorts: Int, val totalBudgetWatts: Float, val maxStandard: PoeStandard)

data class PoeBomLine(
    val profileId: String,
    val modelName: String,
    val vendor: String,
    val quantity: Int,
    val poeStandard: PoeStandard,
    val unitMaxWatts: Float,
    val lineMaxWatts: Float,
    val standardCeilingWatts: Float
)

data class SwitchRecommendation(val spec: PoeSwitchSpec, val switchCount: Int, val totalCapacityWatts: Float, val loadPercent: Float)

data class PoeBudgetPlan(
    val lines: List<PoeBomLine>,
    val totalPorts: Int,
    val portsByStandard: Map<PoeStandard, Int>,
    val totalDrawWatts: Float,
    val headroomPercent: Float,
    val headroomWatts: Float,
    val requiredBudgetWatts: Float,
    val highestStandard: PoeStandard?,
    val recommendedSwitch: SwitchRecommendation?,
    val warnings: List<String>
)

object PoeBudgetPlanner {
    val DEFAULT_SWITCHES: List<PoeSwitchSpec> = listOf(
        PoeSwitchSpec("8-Port PoE+ (60W)", 8, 60f, PoeStandard.POE_PLUS_802_3AT),
        PoeSwitchSpec("8-Port PoE+ (120W)", 8, 120f, PoeStandard.POE_PLUS_802_3AT),
        PoeSwitchSpec("16-Port PoE+ (180W)", 16, 180f, PoeStandard.POE_PLUS_802_3AT),
        PoeSwitchSpec("24-Port PoE+ (250W)", 24, 250f, PoeStandard.POE_PLUS_802_3AT),
        PoeSwitchSpec("24-Port PoE++ (400W)", 24, 400f, PoeStandard.POE_PLUS_PLUS_802_3BT),
        PoeSwitchSpec("48-Port PoE++ (720W)", 48, 720f, PoeStandard.POE_PLUS_PLUS_802_3BT)
    )

    fun fromPlacedAps(
        placedAps: List<PlacedAp>,
        headroomPercent: Float = 20f,
        switchSpecs: List<PoeSwitchSpec> = DEFAULT_SWITCHES
    ): PoeBudgetPlan {
        val grouped = placedAps.filter { it.enabled }.groupBy { it.profile.id }
        return plan(grouped.values.map { it.first().profile to it.size }, headroomPercent, switchSpecs)
    }

    fun fromCatalogQuantities(
        catalog: ApCatalog,
        quantities: Map<String, Int>,
        headroomPercent: Float = 20f,
        switchSpecs: List<PoeSwitchSpec> = DEFAULT_SWITCHES
    ): PoeBudgetPlan =
        plan(quantities.mapNotNull { (id, qty) -> if (qty <= 0) null else catalog.findById(id)?.let { it to qty } }, headroomPercent, switchSpecs)

    fun plan(
        profilesWithQty: List<Pair<ApProfile, Int>>,
        headroomPercent: Float = 20f,
        switchSpecs: List<PoeSwitchSpec> = DEFAULT_SWITCHES
    ): PoeBudgetPlan {
        require(headroomPercent.isFinite() && headroomPercent in 0f..100f) { "headroomPercent must be finite and in 0..100" }
        val lines = ArrayList<PoeBomLine>()
        val portsByStd = linkedMapOf<PoeStandard, Int>()
        val warnings = ArrayList<String>()
        var totalPorts = 0; var totalDraw = 0f; var highestStd: PoeStandard? = null

        for ((profile, qty) in profilesWithQty) {
            if (qty <= 0) continue
            val lineWatts = profile.maxPoeWatts * qty
            lines += PoeBomLine(profile.id, profile.name, profile.vendor, qty, profile.poeStandard, profile.maxPoeWatts, lineWatts, profile.poeStandard.maxPortWatts * qty)
            totalPorts += qty; totalDraw += lineWatts
            portsByStd[profile.poeStandard] = (portsByStd[profile.poeStandard] ?: 0) + qty
            if (highestStd == null || profile.poeStandard.ordinal > highestStd.ordinal) highestStd = profile.poeStandard
            if (profile.maxPoeWatts > profile.poeStandard.maxPortWatts) warnings += "${profile.name}: ${profile.maxPoeWatts}W dépasse ${profile.poeStandard.label} (${profile.poeStandard.maxPortWatts}W/port)"
            if (profile.poeStandard == PoeStandard.POE_PLUS_PLUS_802_3BT) warnings += "${profile.name}: requiert un switch compatible 802.3bt (PoE++)"
        }

        val headroomWatts = totalDraw * (headroomPercent / 100f)
        val requiredBudget = totalDraw + headroomWatts
        val recommendation = if (totalPorts > 0 && highestStd != null && switchSpecs.isNotEmpty()) {
            switchSpecs.filter { it.maxStandard.ordinal >= highestStd.ordinal && it.poePorts > 0 && it.totalBudgetWatts > 0f }
                .map { spec ->
                    val count = maxOf(1, ceil(totalPorts.toDouble() / spec.poePorts).toInt(), ceil(requiredBudget.toDouble() / spec.totalBudgetWatts).toInt())
                    val capacity = count * spec.totalBudgetWatts
                    SwitchRecommendation(spec, count, capacity, (totalDraw / capacity) * 100f)
                }.minWithOrNull(compareBy<SwitchRecommendation> { it.switchCount }.thenBy { it.totalCapacityWatts })
        } else null
        if (totalPorts > 0 && recommendation == null) warnings += "Aucun switch compatible trouvé pour ${highestStd?.label ?: "PoE"} (${requiredBudget}W requis)"
        return PoeBudgetPlan(lines.sortedBy { it.modelName }, totalPorts, portsByStd, totalDraw, headroomPercent, headroomWatts, requiredBudget, highestStd, recommendation, warnings)
    }
}
