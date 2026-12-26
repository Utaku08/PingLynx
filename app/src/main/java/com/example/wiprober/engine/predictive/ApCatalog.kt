package com.example.wiprober.engine.predictive

import com.example.wiprober.mapper.engine.RfBand
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.min

/**
 * ETSI Belgium (BE) maximum EIRP regulatory limits (dBm) for Wi-Fi bands.
 * - 2.4 GHz (ETSI EN 300 328): 100 mW (20 dBm)
 * - 5 GHz (ETSI EN 301 893): 200 mW (23 dBm) UNII-1/2A, 1 W (30 dBm) UNII-2C DFS+TPC, 25 mW (14 dBm) SRD
 * - 6 GHz (ETSI EN 303 687 LPI indoor): 200 mW (23 dBm)
 */
object EtsiBelgiumLimits {
    const val MAX_EIRP_24_GHZ_DBM: Float = 20.0f
    const val MAX_EIRP_5_GHZ_LOW_DBM: Float = 23.0f
    const val MAX_EIRP_5_GHZ_DFS_DBM: Float = 30.0f
    const val MAX_EIRP_5_GHZ_SRD_DBM: Float = 14.0f
    const val MAX_EIRP_6_GHZ_LPI_DBM: Float = 23.0f

    fun maxEirpDbm(band: RfBand, channel: Int? = null): Float = when (band) {
        RfBand.GHZ_2_4 -> MAX_EIRP_24_GHZ_DBM
        RfBand.GHZ_5 -> when {
            channel == null -> MAX_EIRP_5_GHZ_LOW_DBM
            channel in 100..140 -> MAX_EIRP_5_GHZ_DFS_DBM
            channel in 149..165 -> MAX_EIRP_5_GHZ_SRD_DBM
            else -> MAX_EIRP_5_GHZ_LOW_DBM
        }
        RfBand.GHZ_6 -> MAX_EIRP_6_GHZ_LPI_DBM
        RfBand.UNKNOWN -> MAX_EIRP_24_GHZ_DBM
    }
}

enum class AntennaPattern { OMNI, DIRECTIONAL }

enum class PoeStandard(val label: String, val maxPortWatts: Float) {
    POE_802_3AF("802.3af (PoE)", 15.4f),
    POE_PLUS_802_3AT("802.3at (PoE+)", 30.0f),
    POE_PLUS_PLUS_802_3BT("802.3bt (PoE++)", 60.0f)
}

/** Per-band RF radio specification for an access point profile. */
data class BandRadioSpec(
    val supported: Boolean,
    val defaultTxPowerDbm: Float,
    val antennaGainDbi: Float,
    val horizontalBeamwidthDeg: Float = 360f,
    val verticalBeamwidthDeg: Float = 180f
) {
    init {
        require(defaultTxPowerDbm.isFinite() && defaultTxPowerDbm in -10f..40f) {
            "defaultTxPowerDbm must be finite and in -10..40"
        }
        require(antennaGainDbi.isFinite() && antennaGainDbi in -5f..30f) {
            "antennaGainDbi must be finite and in -5..30"
        }
        require(horizontalBeamwidthDeg.isFinite() && horizontalBeamwidthDeg in 5f..360f) {
            "horizontalBeamwidthDeg must be finite and in 5..360"
        }
        require(verticalBeamwidthDeg.isFinite() && verticalBeamwidthDeg in 5f..360f) {
            "verticalBeamwidthDeg must be finite and in 5..360"
        }
    }

    companion object {
        val UNSUPPORTED = BandRadioSpec(
            supported = false,
            defaultTxPowerDbm = 0f,
            antennaGainDbi = 0f,
            horizontalBeamwidthDeg = 360f,
            verticalBeamwidthDeg = 180f
        )
    }
}

/** Editable hardware profile for predictive RF coverage and PoE budget simulation. */
data class ApProfile(
    val id: String,
    val name: String,
    val vendor: String,
    val ipRating: String,
    val pattern: AntennaPattern,
    val poeStandard: PoeStandard,
    val maxPoeWatts: Float,
    val radio24: BandRadioSpec,
    val radio5: BandRadioSpec,
    val radio6: BandRadioSpec,
    val frontToBackRatioDb: Float = 0f,
    val isCustom: Boolean = false
) {
    init {
        require(id.isNotBlank() && id.length <= 64) { "id must be non-blank and <= 64 chars" }
        require(name.isNotBlank()) { "name must be non-blank" }
        require(maxPoeWatts.isFinite() && maxPoeWatts in 0f..90f) { "maxPoeWatts must be finite and in 0..90" }
        require(frontToBackRatioDb.isFinite() && frontToBackRatioDb in 0f..40f) {
            "frontToBackRatioDb must be finite and in 0..40"
        }
    }

    fun radioFor(band: RfBand): BandRadioSpec? = when (band) {
        RfBand.GHZ_2_4 -> radio24.takeIf { it.supported }
        RfBand.GHZ_5 -> radio5.takeIf { it.supported }
        RfBand.GHZ_6 -> radio6.takeIf { it.supported }
        RfBand.UNKNOWN -> null
    }

    fun effectiveEirpDbm(
        band: RfBand,
        enforceEtsiBelgium: Boolean = true,
        channel: Int? = null,
        txPowerOverrideDbm: Float? = null
    ): Float? {
        val spec = radioFor(band) ?: return null
        val tx = txPowerOverrideDbm ?: spec.defaultTxPowerDbm
        require(tx.isFinite()) { "txPowerOverrideDbm must be finite" }
        val rawEirp = tx + spec.antennaGainDbi
        return if (enforceEtsiBelgium) min(rawEirp, EtsiBelgiumLimits.maxEirpDbm(band, channel)) else rawEirp
    }
}

/** Thread-safe editable RF AP catalog pre-seeded with ETSI Belgium presets. */
class ApCatalog(initialProfiles: List<ApProfile> = BUILTIN_PROFILES) {
    private val lock = Any()
    private val _profiles = MutableStateFlow(initialProfiles.toList())
    val profiles: StateFlow<List<ApProfile>> = _profiles.asStateFlow()

    fun findById(id: String): ApProfile? = _profiles.value.firstOrNull { it.id == id }

    fun upsert(profile: ApProfile) {
        synchronized(lock) {
            val current = _profiles.value
            val idx = current.indexOfFirst { it.id == profile.id }
            val normalized = if (idx < 0 && profile.id !in BUILTIN_IDS) profile.copy(isCustom = true) else profile
            _profiles.value = if (idx >= 0) {
                current.toMutableList().also { it[idx] = normalized }
            } else {
                current + normalized
            }
        }
    }

    fun createCustom(
        id: String,
        name: String,
        vendor: String = "Custom",
        ipRating: String = "Indoor",
        pattern: AntennaPattern = AntennaPattern.OMNI,
        poeStandard: PoeStandard = PoeStandard.POE_PLUS_802_3AT,
        maxPoeWatts: Float = 15.0f,
        radio24: BandRadioSpec = BandRadioSpec(true, 16.0f, 4.0f),
        radio5: BandRadioSpec = BandRadioSpec(true, 17.0f, 6.0f),
        radio6: BandRadioSpec = BandRadioSpec.UNSUPPORTED,
        frontToBackRatioDb: Float = if (pattern == AntennaPattern.DIRECTIONAL) 18.0f else 0f
    ): ApProfile = ApProfile(
        id = id.trim(),
        name = name.trim(),
        vendor = vendor.trim().ifEmpty { "Custom" },
        ipRating = ipRating.trim().ifEmpty { "Indoor" },
        pattern = pattern,
        poeStandard = poeStandard,
        maxPoeWatts = maxPoeWatts,
        radio24 = radio24,
        radio5 = radio5,
        radio6 = radio6,
        frontToBackRatioDb = frontToBackRatioDb,
        isCustom = true
    ).also(::upsert)

    fun remove(id: String): Boolean = synchronized(lock) {
        val current = _profiles.value
        val next = current.filterNot { it.id == id }
        if (next.size == current.size) return false
        _profiles.value = next
        true
    }

    fun resetDefaults() {
        synchronized(lock) { _profiles.value = BUILTIN_PROFILES }
    }

    fun totalPoeWatts(profileIds: Iterable<String>): Float {
        val byId = _profiles.value.associateBy { it.id }
        var sum = 0f
        for (id in profileIds) sum += byId[id]?.maxPoeWatts ?: 0f
        return sum
    }

    companion object {
        val U7_LR = ApProfile(
            id = "u7-lr",
            name = "U7-LR",
            vendor = "Ubiquiti",
            ipRating = "Indoor",
            pattern = AntennaPattern.OMNI,
            poeStandard = PoeStandard.POE_802_3AF,
            maxPoeWatts = 14.0f,
            radio24 = BandRadioSpec(true, defaultTxPowerDbm = 16.0f, antennaGainDbi = 4.0f),
            radio5 = BandRadioSpec(true, defaultTxPowerDbm = 17.0f, antennaGainDbi = 6.0f),
            radio6 = BandRadioSpec.UNSUPPORTED
        )

        val U7_OUTDOOR = ApProfile(
            id = "u7-outdoor",
            name = "U7-Outdoor",
            vendor = "Ubiquiti",
            ipRating = "IP66",
            pattern = AntennaPattern.DIRECTIONAL,
            poeStandard = PoeStandard.POE_PLUS_802_3AT,
            maxPoeWatts = 19.0f,
            radio24 = BandRadioSpec(true, defaultTxPowerDbm = 12.0f, antennaGainDbi = 8.0f, 90f, 45f),
            radio5 = BandRadioSpec(true, defaultTxPowerDbm = 10.5f, antennaGainDbi = 12.5f, 45f, 45f),
            radio6 = BandRadioSpec.UNSUPPORTED,
            frontToBackRatioDb = 20.0f
        )

        val U6_LR = ApProfile(
            id = "u6-lr",
            name = "U6-LR",
            vendor = "Ubiquiti",
            ipRating = "IP54",
            pattern = AntennaPattern.OMNI,
            poeStandard = PoeStandard.POE_PLUS_802_3AT,
            maxPoeWatts = 16.5f,
            radio24 = BandRadioSpec(true, defaultTxPowerDbm = 16.0f, antennaGainDbi = 4.0f),
            radio5 = BandRadioSpec(true, defaultTxPowerDbm = 17.5f, antennaGainDbi = 5.5f),
            radio6 = BandRadioSpec.UNSUPPORTED
        )

        val U7_PRO = ApProfile(
            id = "u7-pro",
            name = "U7-Pro",
            vendor = "Ubiquiti",
            ipRating = "Indoor",
            pattern = AntennaPattern.OMNI,
            poeStandard = PoeStandard.POE_PLUS_802_3AT,
            maxPoeWatts = 21.0f,
            radio24 = BandRadioSpec(true, defaultTxPowerDbm = 16.0f, antennaGainDbi = 4.0f),
            radio5 = BandRadioSpec(true, defaultTxPowerDbm = 17.0f, antennaGainDbi = 6.0f),
            radio6 = BandRadioSpec(true, defaultTxPowerDbm = 17.2f, antennaGainDbi = 5.8f)
        )

        val U7_INDUSTRIAL = ApProfile(
            id = "u7-industrial",
            name = "U7-Industrial",
            vendor = "Ubiquiti",
            ipRating = "IP67",
            pattern = AntennaPattern.OMNI,
            poeStandard = PoeStandard.POE_PLUS_802_3AT,
            maxPoeWatts = 21.0f,
            radio24 = BandRadioSpec(true, defaultTxPowerDbm = 15.0f, antennaGainDbi = 5.0f),
            radio5 = BandRadioSpec(true, defaultTxPowerDbm = 16.0f, antennaGainDbi = 7.0f),
            radio6 = BandRadioSpec(true, defaultTxPowerDbm = 17.0f, antennaGainDbi = 6.0f)
        )

        val BUILTIN_PROFILES: List<ApProfile> = listOf(U7_LR, U7_OUTDOOR, U6_LR, U7_PRO, U7_INDUSTRIAL)
        private val BUILTIN_IDS: Set<String> = BUILTIN_PROFILES.map { it.id }.toSet()
    }
}
