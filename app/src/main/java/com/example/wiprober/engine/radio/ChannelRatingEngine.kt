package com.example.wiprober.engine.radio

import com.example.wiprober.mapper.engine.RfBand
import com.example.wiprober.mapper.engine.radio.ScannedAp
import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Lightweight AP spectrum observation consumed by [ChannelRatingEngine]. */
data class ChannelApObservation(
    val bssid: String,
    val ssid: String = "",
    val band: RfBand,
    val primaryChannel: Int,
    val centerFreqMhz: Int,
    val channelWidthMhz: Int = 20,
    val rssiDbm: Int
) {
    companion object {
        fun fromScannedAp(ap: ScannedAp): ChannelApObservation = ChannelApObservation(
            bssid = ap.bssid,
            ssid = ap.ssid,
            band = ap.band,
            primaryChannel = ap.channel ?: 0,
            centerFreqMhz = ap.centerFreqMhz,
            channelWidthMhz = ap.channelWidthMhz.coerceAtLeast(20),
            rssiDbm = ap.rssiDbm
        )
    }
}

/** 1–5 star channel quality rating combining co-channel and adjacent-channel overlap. */
data class ChannelRating(
    val band: RfBand,
    val channel: Int,
    val centerFreqMhz: Int,
    val isDfs: Boolean,
    val isPsc: Boolean,
    val isNonOverlapping24: Boolean,
    val coChannelCount: Int,
    val adjacentChannelCount: Int,
    val qualityScore: Float,
    val stars: Float,
    val wholeStars: Int,
    val interferencePenalty: Float,
    val recommendedWidthMhz: Int
)

data class BandChannelReport(
    val band: RfBand,
    val ratings: List<ChannelRating>,
    val bestChannel: ChannelRating?,
    val bestNonDfsChannel: ChannelRating?
)

/**
 * Pure-MIT 1–5 star Wi-Fi channel quality scorer (2.4 / 5 / 6 GHz).
 * Factors co-channel contention, partial/adjacent-channel spectral overlap, and ETSI Belgium rules.
 */
object ChannelRatingEngine {
    private const val NOISE_FLOOR_DBM = -95
    private const val ACI_MULTIPLIER_24 = 1.35f
    private const val ACI_MULTIPLIER_5_6 = 1.15f
    private const val SIDELOBE_FACTOR = 0.12f
    private const val DECAY_CONSTANT = 45f

    private val NON_OVERLAP_24 = setOf(1, 6, 11)
    private val CHANNELS_24 = (1..13).toList()
    private val CHANNELS_5_NON_DFS = listOf(36, 40, 44, 48)
    private val CHANNELS_5_SRD = listOf(149, 153, 157, 161, 165)
    private val CHANNELS_5_DFS_ETSI = listOf(52, 56, 60, 64, 100, 104, 108, 112, 116, 120, 124, 128, 132, 136, 140)
    private val DFS_5_SET = (CHANNELS_5_DFS_ETSI + 144).toSet()
    private val CHANNELS_6_PSC_ETSI = listOf(5, 21, 37, 53, 69, 85)
    private val CHANNELS_6_PSC_ALL = listOf(5, 21, 37, 53, 69, 85, 101, 117, 133, 149, 165, 181, 197, 213, 229)

    fun rateBand(
        band: RfBand,
        observations: List<ChannelApObservation>,
        targetWidthMhz: Int = 20,
        etsiBelgiumOnly: Boolean = true,
        excludeBssid: String? = null
    ): BandChannelReport {
        val candidates = candidateChannels(band, etsiBelgiumOnly)
        if (candidates.isEmpty()) return BandChannelReport(band, emptyList(), null, null)

        val excluded = excludeBssid?.trim()?.uppercase(Locale.ROOT)?.replace('-', ':')
        val evalWidth = when (band) {
            RfBand.GHZ_2_4 -> if (targetWidthMhz <= 20) 22f else 40f
            else -> targetWidthMhz.coerceAtLeast(20).toFloat()
        }
        val halfEval = evalWidth * 0.5f
        val ratings = ArrayList<ChannelRating>(candidates.size)

        for (ci in candidates.indices) {
            val ch = candidates[ci]
            val center = centerFreqMhz(band, ch)
            val cStart = center - halfEval
            val cEnd = center + halfEval
            val isDfs = band == RfBand.GHZ_5 && ch in DFS_5_SET
            val isPsc = band == RfBand.GHZ_6 && ch in CHANNELS_6_PSC_ALL
            val isNonOv24 = band == RfBand.GHZ_2_4 && ch in NON_OVERLAP_24

            var coCount = 0
            var adjCount = 0
            var penalty = 0f

            for (i in observations.indices) {
                val ap = observations[i]
                if (ap.band != band || ap.rssiDbm < NOISE_FLOOR_DBM) continue
                if (excluded != null && ap.bssid.trim().uppercase(Locale.ROOT).replace('-', ':') == excluded) continue

                val apWidth = if (band == RfBand.GHZ_2_4 && ap.channelWidthMhz <= 20) 22f else ap.channelWidthMhz.coerceAtLeast(20).toFloat()
                val apHalf = apWidth * 0.5f
                val apCenter = if (ap.centerFreqMhz > 0) ap.centerFreqMhz.toFloat() else centerFreqMhz(band, ap.primaryChannel).toFloat()
                val overlapMhz = (min(cEnd, apCenter + apHalf) - max(cStart, apCenter - apHalf)).coerceAtLeast(0f)

                val s = ((ap.rssiDbm + 95f) / 60f).coerceIn(0f, 1f)
                val baseWeight = s * (0.25f + 0.75f * s * s) * 24f

                if (overlapMhz > 0f) {
                    val overlapFrac = (overlapMhz / evalWidth).coerceIn(0f, 1f)
                    if (overlapFrac >= 0.99f || ap.primaryChannel == ch) {
                        coCount++
                        penalty += baseWeight * overlapFrac
                    } else {
                        adjCount++
                        val mult = if (band == RfBand.GHZ_2_4) ACI_MULTIPLIER_24 else ACI_MULTIPLIER_5_6
                        penalty += baseWeight * overlapFrac * mult
                    }
                } else if (band != RfBand.GHZ_2_4 && ap.rssiDbm > -70 && abs(center - apCenter) <= (halfEval + apHalf + 1f)) {
                    adjCount++
                    penalty += baseWeight * SIDELOBE_FACTOR
                }
            }

            if (isDfs) penalty += 3f
            if (band == RfBand.GHZ_5 && etsiBelgiumOnly && ch >= 149) penalty += 4f
            if (band == RfBand.GHZ_2_4 && !isNonOv24) penalty += 5f

            val score = (100f * exp(-penalty / DECAY_CONSTANT)).coerceIn(0f, 100f)
            val stars = (((1f + 4f * (score / 100f)) * 2f).roundToInt() / 2f).coerceIn(1f, 5f)
            val width = recommendedWidth(band, score, coCount + adjCount)

            ratings += ChannelRating(
                band = band,
                channel = ch,
                centerFreqMhz = center,
                isDfs = isDfs,
                isPsc = isPsc,
                isNonOverlapping24 = isNonOv24,
                coChannelCount = coCount,
                adjacentChannelCount = adjCount,
                qualityScore = score,
                stars = stars,
                wholeStars = stars.roundToInt().coerceIn(1, 5),
                interferencePenalty = penalty,
                recommendedWidthMhz = width
            )
        }

        val best = ratings.maxWithOrNull(compareBy<ChannelRating> { it.qualityScore }.thenBy { !it.isDfs }.thenBy { it.isNonOverlapping24 })
        val bestNonDfs = ratings.filterNot { it.isDfs }.maxByOrNull { it.qualityScore }
        return BandChannelReport(band, ratings, best, bestNonDfs)
    }

    fun rateAllBands(
        observations: List<ChannelApObservation>,
        enabledBands: Set<RfBand> = setOf(RfBand.GHZ_2_4, RfBand.GHZ_5, RfBand.GHZ_6),
        etsiBelgiumOnly: Boolean = true,
        excludeBssid: String? = null
    ): Map<RfBand, BandChannelReport> {
        val out = LinkedHashMap<RfBand, BandChannelReport>(enabledBands.size)
        for (band in listOf(RfBand.GHZ_2_4, RfBand.GHZ_5, RfBand.GHZ_6)) {
            if (band !in enabledBands) continue
            out[band] = rateBand(band, observations, etsiBelgiumOnly = etsiBelgiumOnly, excludeBssid = excludeBssid)
        }
        return out
    }

    private fun candidateChannels(band: RfBand, etsiBelgiumOnly: Boolean): List<Int> = when (band) {
        RfBand.GHZ_2_4 -> CHANNELS_24
        RfBand.GHZ_5 -> {
            val dfs = if (etsiBelgiumOnly) CHANNELS_5_DFS_ETSI else (CHANNELS_5_DFS_ETSI + 144)
            (CHANNELS_5_NON_DFS + dfs + CHANNELS_5_SRD).sorted()
        }
        RfBand.GHZ_6 -> if (etsiBelgiumOnly) CHANNELS_6_PSC_ETSI else CHANNELS_6_PSC_ALL
        RfBand.UNKNOWN -> emptyList()
    }

    private fun centerFreqMhz(band: RfBand, channel: Int): Int = when (band) {
        RfBand.GHZ_2_4 -> if (channel == 14) 2484 else 2407 + channel * 5
        RfBand.GHZ_5 -> 5000 + channel * 5
        RfBand.GHZ_6 -> if (channel == 2) 5935 else 5950 + channel * 5
        RfBand.UNKNOWN -> 0
    }

    private fun recommendedWidth(band: RfBand, score: Float, interferers: Int): Int = when (band) {
        RfBand.GHZ_2_4 -> if (interferers == 0 && score >= 95f) 40 else 20
        RfBand.GHZ_5 -> when {
            score >= 82f -> 80
            score >= 58f -> 40
            else -> 20
        }
        RfBand.GHZ_6 -> if (score >= 80f) 160 else 80
        RfBand.UNKNOWN -> 20
    }
}
