package com.example.wiprober.mapper.engine.radio

import android.os.Build
import android.telephony.CellIdentityNr
import android.telephony.CellInfo
import android.telephony.CellInfoGsm
import android.telephony.CellInfoLte
import android.telephony.CellInfoNr
import android.telephony.CellInfoWcdma
import android.telephony.CellSignalStrengthNr
import android.telephony.TelephonyDisplayInfo
import android.telephony.TelephonyManager
import com.example.wiprober.mapper.engine.CellObservation
import com.example.wiprober.mapper.engine.CellTech
import cz.mroczis.netmonster.core.model.cell.CellGsm
import cz.mroczis.netmonster.core.model.cell.CellLte
import cz.mroczis.netmonster.core.model.cell.CellNr
import cz.mroczis.netmonster.core.model.cell.CellWcdma
import cz.mroczis.netmonster.core.model.cell.ICell
import cz.mroczis.netmonster.core.model.connection.PrimaryConnection
import cz.mroczis.netmonster.core.model.connection.SecondaryConnection

/** Cellular radio access technologies extracted by [CellularRadioEngine]. */
enum class CellularTech { LTE, NR_5G, WCDMA, GSM }

/** Connection role of a cell observation (serving primary, CA/NSA secondary, or neighbor). */
enum class CellularConnectionRole { PRIMARY, SECONDARY_CA, SECONDARY_NR_NSA, NEIGHBOR }

/** Resolved cellular radio mode including 4G+ CA and 5G NSA vs SA active states. */
enum class CellularRadioMode { UNKNOWN, GSM_2G, WCDMA_3G, LTE_4G, LTE_CA_4G_PLUS, NR_5G_NSA, NR_5G_SA }

/** Data source that produced a [CellularSnapshot]. */
enum class CellularTelemetrySource { NETMONSTER, TELEPHONY_FALLBACK }

/** Runtime availability state for cellular telemetry collection. */
enum class CellularAvailability {
    READY, DISABLED_BY_SETTINGS, PERMISSION_DENIED, NO_SIM, TELEPHONY_UNAVAILABLE, SECURITY_ERROR
}

/** Normalized serving or neighbor cell record across LTE, NR 5G, WCDMA, and GSM. */
data class CellRecord(
    val tech: CellularTech, val isServing: Boolean,
    val rsrpDbm: Int?, val rsrqDbm: Int?, val rssnrDb: Int?, val rssiDbm: Int?,
    val pci: Int?, val cellId: Long?, val tac: Int?, val operator: String,
    val earfcn: Int?, val nrarfcn: Int?, val arfcn: Int?,
    val mcc: String?, val mnc: String?, val timestampMs: Long,
    val connectionRole: CellularConnectionRole = if (isServing) CellularConnectionRole.PRIMARY else CellularConnectionRole.NEIGHBOR,
    val enbId: Int? = null, val gnbId: Long? = null, val sectorId: Int? = null,
    val cqi: Int? = null, val timingAdvance: Int? = null,
    val bandNumber: Int? = null, val bandName: String? = null, val bandwidthKhz: Int? = null
) {
    val primarySignalDbm: Int? get() = rsrpDbm ?: rssiDbm
    val sinrDb: Int? get() = rssnrDb
}

/** Resolved active radio state derived from serving cells, NetMonster, and TelephonyDisplayInfo. */
data class CellularRadioState(
    val radioMode: CellularRadioMode, val carrierAggregationActive: Boolean,
    val caComponentCount: Int, val is5gNsaActive: Boolean, val is5gSaActive: Boolean
)

/** Synchronized cellular snapshot containing serving, secondary (CA/NSA), and neighbor cells. */
data class CellularSnapshot(
    val timestampMs: Long, val elapsedRealtimeMs: Long, val availability: CellularAvailability,
    val servingCells: List<CellRecord>, val neighborCells: List<CellRecord>, val operatorName: String,
    val radioMode: CellularRadioMode = CellularRadioMode.UNKNOWN,
    val carrierAggregationActive: Boolean = false, val caComponentCount: Int = 0,
    val is5gNsaActive: Boolean = false, val is5gSaActive: Boolean = false,
    val telemetrySource: CellularTelemetrySource = CellularTelemetrySource.TELEPHONY_FALLBACK,
    val secondaryCells: List<CellRecord> = emptyList()
) {
    /** Converts to [CellObservation] list compatible with [RfSample] / [SurveySessionStore]. */
    fun toCellObservations(): List<CellObservation> = (servingCells + neighborCells).map { c ->
        CellObservation(
            tech = when (c.tech) {
                CellularTech.LTE -> CellTech.LTE_4G
                CellularTech.NR_5G -> CellTech.NR_5G
                CellularTech.WCDMA, CellularTech.GSM -> CellTech.GSM
            },
            rsrpDbm = c.rsrpDbm, rsrqDbm = c.rsrqDbm, rssnrDb = c.rssnrDb, rssiDbm = c.rssiDbm,
            cellId = c.cellId, pci = c.pci, operator = c.operator,
            isRegistered = c.isServing, timestampMs = c.timestampMs
        )
    }
}

/** Pure mapping, ID extraction, radio-state resolution, and sorting helpers. */
object CellularMapper {
    const val DEFAULT_GNB_ID_BITS = 22
    private const val MAX_LTE_ECI = 0x0FFFFFFF
    private const val MAX_NR_NCI = 0xFFFFFFFFFL

    fun extractEnbId(eci: Int): Int? = eci.takeIf { it in 0..MAX_LTE_ECI }?.ushr(8)
    fun extractLteSectorId(eci: Int): Int? = eci.takeIf { it in 0..MAX_LTE_ECI }?.and(0xFF)

    fun extractGnbId(nci: Long, gnbIdBits: Int = DEFAULT_GNB_ID_BITS): Long? {
        if (nci !in 0L..MAX_NR_NCI || gnbIdBits !in 22..32) return null
        return nci ushr (36 - gnbIdBits)
    }

    fun extractNrSectorId(nci: Long, gnbIdBits: Int = DEFAULT_GNB_ID_BITS): Int? {
        if (nci !in 0L..MAX_NR_NCI || gnbIdBits !in 22..32) return null
        val shift = 36 - gnbIdBits
        return (nci and ((1L shl shift) - 1L)).toInt()
    }

    fun mapCellInfo(info: CellInfo, fallbackOperator: String): CellRecord? = when (info) {
        is CellInfoLte -> {
            val id = info.cellIdentity; val ss = info.cellSignalStrength; val eci = id.ci.validNonNeg()
            val role = if (info.isRegistered) CellularConnectionRole.PRIMARY else CellularConnectionRole.NEIGHBOR
            CellRecord(
                CellularTech.LTE, info.isRegistered, ss.rsrp.validMetric(), ss.rsrq.validMetric(), ss.rssnr.validMetric(),
                ss.rssi.validMetric(), id.pci.validNonNeg(), eci?.toLong(), id.tac.validNonNeg(),
                op(id.operatorAlphaLong, id.operatorAlphaShort, fallbackOperator), id.earfcn.validNonNeg(), null, null,
                id.mccString, id.mncString, info.timestampMillis, role, eci?.let(::extractEnbId), null,
                eci?.let(::extractLteSectorId), ss.cqi.validNonNeg()?.takeIf { it <= 15 }, ss.timingAdvance.validNonNeg(),
                bandwidthKhz = id.bandwidth.validNonNeg()
            )
        }
        is CellInfoNr -> {
            val id = info.cellIdentity as? CellIdentityNr ?: return null
            val ss = info.cellSignalStrength as? CellSignalStrengthNr ?: return null
            val nci = id.nci.takeIf { it != CellInfo.UNAVAILABLE_LONG && it >= 0L }
            val cqi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) runCatching { ss.csiCqiReport.firstOrNull { it in 0..15 } }.getOrNull() else null
            val ta = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) runCatching { ss.timingAdvanceMicros.validNonNeg() }.getOrNull() else null
            val role = if (info.isRegistered) CellularConnectionRole.PRIMARY else CellularConnectionRole.NEIGHBOR
            CellRecord(
                CellularTech.NR_5G, info.isRegistered, ss.ssRsrp.validMetric() ?: ss.csiRsrp.validMetric(),
                ss.ssRsrq.validMetric() ?: ss.csiRsrq.validMetric(), ss.ssSinr.validMetric() ?: ss.csiSinr.validMetric(),
                null, id.pci.validNonNeg(), nci, id.tac.validNonNeg(),
                op(id.operatorAlphaLong, id.operatorAlphaShort, fallbackOperator), null, id.nrarfcn.validNonNeg(), null,
                id.mccString, id.mncString, info.timestampMillis, role, null, nci?.let { extractGnbId(it) },
                nci?.let { extractNrSectorId(it) }, cqi, ta
            )
        }
        is CellInfoWcdma -> {
            val id = info.cellIdentity; val ss = info.cellSignalStrength
            CellRecord(
                CellularTech.WCDMA, info.isRegistered, null, null, null, ss.dbm.takeIf { it in -140..0 },
                id.psc.validNonNeg(), id.cid.validNonNeg()?.toLong(), id.lac.validNonNeg(),
                op(id.operatorAlphaLong, id.operatorAlphaShort, fallbackOperator), null, null, id.uarfcn.validNonNeg(),
                id.mccString, id.mncString, info.timestampMillis
            )
        }
        is CellInfoGsm -> {
            val id = info.cellIdentity; val ss = info.cellSignalStrength
            CellRecord(
                CellularTech.GSM, info.isRegistered, null, null, null, ss.rssi.validMetric() ?: ss.dbm.takeIf { it in -140..0 },
                id.bsic.validNonNeg(), id.cid.validNonNeg()?.toLong(), id.lac.validNonNeg(),
                op(id.operatorAlphaLong, id.operatorAlphaShort, fallbackOperator), null, null, id.arfcn.validNonNeg(),
                id.mccString, id.mncString, info.timestampMillis, timingAdvance = ss.timingAdvance.validNonNeg()
            )
        }
        else -> null
    }

    fun mapNetMonsterCell(cell: ICell, fallbackOperator: String, fallbackTimestampMs: Long): CellRecord? {
        val status = cell.connectionStatus
        val isPrimary = status is PrimaryConnection; val isSecondary = status is SecondaryConnection
        val isServing = isPrimary || isSecondary
        val mcc = cell.network?.mcc; val mnc = cell.network?.mnc; val ts = cell.timestamp ?: fallbackTimestampMs
        return when (cell) {
            is CellLte -> {
                val eci = cell.eci; val sig = cell.signal
                val role = when {
                    isPrimary -> CellularConnectionRole.PRIMARY
                    isSecondary -> CellularConnectionRole.SECONDARY_CA
                    else -> CellularConnectionRole.NEIGHBOR
                }
                CellRecord(
                    CellularTech.LTE, isServing, sig.rsrp?.toInt(), sig.rsrq?.toInt(), sig.snr?.toInt(), sig.rssi,
                    cell.pci, eci?.toLong(), cell.tac, fallbackOperator, cell.band?.channelNumber, null, null, mcc, mnc, ts,
                    role, eci?.let(::extractEnbId), null, eci?.let(::extractLteSectorId), sig.cqi?.takeIf { it in 0..15 },
                    sig.timingAdvance, cell.band?.number, cell.band?.name, cell.bandwidth
                )
            }
            is CellNr -> {
                val nci = cell.nci; val sig = cell.signal
                val role = when {
                    isPrimary -> CellularConnectionRole.PRIMARY
                    isSecondary -> CellularConnectionRole.SECONDARY_NR_NSA
                    else -> CellularConnectionRole.NEIGHBOR
                }
                CellRecord(
                    CellularTech.NR_5G, isServing, sig.ssRsrp ?: sig.csiRsrp, sig.ssRsrq ?: sig.csiRsrq, sig.ssSinr ?: sig.csiSinr,
                    null, cell.pci, nci, cell.tac, fallbackOperator, null, cell.band?.channelNumber, null, mcc, mnc, ts,
                    role, null, nci?.let { extractGnbId(it) }, nci?.let { extractNrSectorId(it) },
                    bandNumber = cell.band?.number, bandName = cell.band?.name
                )
            }
            is CellWcdma -> CellRecord(
                CellularTech.WCDMA, isServing, null, null, null, cell.signal.rssi ?: cell.signal.dbm,
                cell.psc, cell.ci?.toLong(), cell.lac, fallbackOperator, null, null, cell.band?.channelNumber, mcc, mnc, ts,
                if (isServing) CellularConnectionRole.PRIMARY else CellularConnectionRole.NEIGHBOR,
                bandNumber = cell.band?.number, bandName = cell.band?.name
            )
            is CellGsm -> CellRecord(
                CellularTech.GSM, isServing, null, null, null, cell.signal.rssi ?: cell.signal.dbm,
                cell.bsic, cell.cid?.toLong(), cell.lac, fallbackOperator, null, null, cell.band?.channelNumber, mcc, mnc, ts,
                if (isServing) CellularConnectionRole.PRIMARY else CellularConnectionRole.NEIGHBOR,
                timingAdvance = cell.signal.timingAdvance, bandNumber = cell.band?.number, bandName = cell.band?.name
            )
            else -> null
        }
    }

    /** Enriches NetMonster NR records with stock `CellInfoNr` TA/CQI when available. */
    fun mergeStockNrMetrics(records: List<CellRecord>, stockRecords: List<CellRecord>): List<CellRecord> {
        val stockNr = stockRecords.filter { it.tech == CellularTech.NR_5G && (it.timingAdvance != null || it.cqi != null) }
        if (stockNr.isEmpty()) return records
        return records.map { rec ->
            if (rec.tech != CellularTech.NR_5G || (rec.timingAdvance != null && rec.cqi != null)) return@map rec
            val match = stockNr.firstOrNull { it.pci == rec.pci && (rec.nrarfcn == null || it.nrarfcn == rec.nrarfcn) }
                ?: return@map rec
            rec.copy(timingAdvance = rec.timingAdvance ?: match.timingAdvance, cqi = rec.cqi ?: match.cqi)
        }
    }

    fun resolveRadioState(
        servingCells: List<CellRecord>,
        netMonsterTypeName: String?,
        displayOverrideType: Int,
        dataNetworkType: Int
    ): CellularRadioState {
        val nm = netMonsterTypeName?.uppercase().orEmpty()
        val hasLtePrimary = servingCells.any { it.tech == CellularTech.LTE && it.connectionRole == CellularConnectionRole.PRIMARY }
        val lteCaSecondaries = servingCells.count { it.tech == CellularTech.LTE && it.connectionRole == CellularConnectionRole.SECONDARY_CA }
        val hasNrSecondary = servingCells.any { it.tech == CellularTech.NR_5G && it.connectionRole == CellularConnectionRole.SECONDARY_NR_NSA }
        val hasNrPrimary = servingCells.any { it.tech == CellularTech.NR_5G && it.connectionRole == CellularConnectionRole.PRIMARY }

        val displayCa = displayOverrideType == TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_LTE_CA ||
            displayOverrideType == TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_LTE_ADVANCED_PRO
        val displayNsa = displayOverrideType == TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_NSA ||
            displayOverrideType == TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_ADVANCED

        val caActive = lteCaSecondaries > 0 || displayCa || "LTECA" in nm || "LTE_CA" in nm
        val caCount = when {
            lteCaSecondaries > 0 -> lteCaSecondaries + if (hasLtePrimary) 1 else 0
            caActive -> 2
            else -> 0
        }
        val nrNsa = hasNrSecondary || ("NSA" in nm) || (displayNsa && !hasNrPrimary)
        val nrSa = !nrNsa && (hasNrPrimary || dataNetworkType == TelephonyManager.NETWORK_TYPE_NR ||
            ("NR" in nm && "SA" in nm && "NSA" !in nm))

        val mode = when {
            nrSa -> CellularRadioMode.NR_5G_SA
            nrNsa -> CellularRadioMode.NR_5G_NSA
            caActive -> CellularRadioMode.LTE_CA_4G_PLUS
            hasLtePrimary || dataNetworkType == TelephonyManager.NETWORK_TYPE_LTE || "LTE" in nm -> CellularRadioMode.LTE_4G
            servingCells.any { it.tech == CellularTech.WCDMA } -> CellularRadioMode.WCDMA_3G
            servingCells.any { it.tech == CellularTech.GSM } -> CellularRadioMode.GSM_2G
            else -> CellularRadioMode.UNKNOWN
        }
        return CellularRadioState(mode, caActive, caCount, nrNsa, nrSa)
    }

    fun splitServingAndNeighbors(
        records: List<CellRecord>, includeNeighbors: Boolean
    ): Pair<List<CellRecord>, List<CellRecord>> {
        val signalDesc = compareByDescending<CellRecord> { it.primarySignalDbm ?: Int.MIN_VALUE }
        val servingOrder = compareBy<CellRecord> {
            if (it.connectionRole == CellularConnectionRole.PRIMARY) 0 else 1
        }.then(signalDesc)
        val serving = records.filter { it.isServing }.sortedWith(servingOrder)
        val neighbors = if (includeNeighbors) records.filterNot { it.isServing }.sortedWith(signalDesc) else emptyList()
        return serving to neighbors
    }

    private fun op(longName: CharSequence?, shortName: CharSequence?, fallback: String): String =
        longName?.toString()?.trim().takeUnless { it.isNullOrEmpty() }
            ?: shortName?.toString()?.trim().takeUnless { it.isNullOrEmpty() } ?: fallback
    private fun Int.validMetric(): Int? = takeIf { it != CellInfo.UNAVAILABLE }
    private fun Int.validNonNeg(): Int? = takeIf { it != CellInfo.UNAVAILABLE && it >= 0 }
}
