package io.pinglynx.feature.analyzer

import com.example.wiprober.engine.radio.BandChannelReport
import com.example.wiprober.engine.radio.ChannelRating
import com.example.wiprober.mapper.engine.RfBand
import com.example.wiprober.mapper.engine.radio.CellRecord
import com.example.wiprober.mapper.engine.radio.CellularConnectionRole
import com.example.wiprober.mapper.engine.radio.CellularRadioMode
import com.example.wiprober.mapper.engine.radio.CellularTech
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToInt

class AnalyzerHelpersTest {

    @Test
    fun radioBadgeLabelCoversAllModes() {
        assertEquals("5G SA", CellularDetailFormatter.radioBadgeLabel(CellularRadioMode.NR_5G_SA))
        assertEquals("5G NSA", CellularDetailFormatter.radioBadgeLabel(CellularRadioMode.NR_5G_NSA))
        assertEquals("4G+ CA", CellularDetailFormatter.radioBadgeLabel(CellularRadioMode.LTE_CA_4G_PLUS))
        assertEquals("4G LTE", CellularDetailFormatter.radioBadgeLabel(CellularRadioMode.LTE_4G))
        assertEquals("3G", CellularDetailFormatter.radioBadgeLabel(CellularRadioMode.WCDMA_3G))
        assertEquals("2G", CellularDetailFormatter.radioBadgeLabel(CellularRadioMode.GSM_2G))
        assertEquals("UNKNOWN", CellularDetailFormatter.radioBadgeLabel(CellularRadioMode.UNKNOWN))
    }

    @Test
    fun normalizeSinrAndCqiClampBoundsAndNulls() {
        assertEquals(0f, CellularDetailFormatter.normalizeSinr(null), 0.0001f)
        assertEquals(0f, CellularDetailFormatter.normalizeSinr(-25), 0.0001f)
        assertEquals(0.5f, CellularDetailFormatter.normalizeSinr(10), 0.0001f)
        assertEquals(1f, CellularDetailFormatter.normalizeSinr(50), 0.0001f)

        assertEquals(0f, CellularDetailFormatter.normalizeCqi(null), 0.0001f)
        assertEquals(0f, CellularDetailFormatter.normalizeCqi(-2), 0.0001f)
        assertEquals(1f, CellularDetailFormatter.normalizeCqi(20), 0.0001f)
        assertEquals(10f / 15f, CellularDetailFormatter.normalizeCqi(10), 0.0001f)
    }

    @Test
    fun caChipLabelFormatsPrimaryAndSecondaryCarriers() {
        val primary = cell(
            tech = CellularTech.LTE,
            isServing = true,
            bandNumber = 3,
            bandwidthKhz = 20_000,
            rsrpDbm = -85,
            role = CellularConnectionRole.PRIMARY
        )
        assertEquals("PCC B3 20MHz -85dBm", CellularDetailFormatter.caChipLabel(primary))

        val secondaryNr = cell(
            tech = CellularTech.NR_5G,
            isServing = true,
            nrarfcn = 630000,
            bandwidthKhz = 100_000,
            rsrpDbm = -92,
            role = CellularConnectionRole.SECONDARY_NR_NSA
        )
        assertEquals("SCC N630000 100MHz -92dBm", CellularDetailFormatter.caChipLabel(secondaryNr))

        val fallback = cell(
            tech = CellularTech.WCDMA,
            isServing = false,
            operator = "Orange",
            earfcn = 1300,
            role = CellularConnectionRole.NEIGHBOR
        )
        assertEquals("SCC E1300", CellularDetailFormatter.caChipLabel(fallback))
    }

    @Test
    fun channelRatingHelpersFormatStarsAndTiers() {
        assertEquals("★★★★★ 4.8", ChannelRatingHelpers.formatStars(4.8f))
        assertEquals("★★★☆☆ 3.2", ChannelRatingHelpers.formatStars(3.2f))
        assertEquals("☆☆☆☆☆ 0.0", ChannelRatingHelpers.formatStars(-1f))
        assertEquals("★★★★★ 5.0", ChannelRatingHelpers.formatStars(9f))

        assertEquals(ChannelQualityTier.GOOD, ChannelRatingHelpers.qualityTier(4.0f))
        assertEquals(ChannelQualityTier.WARN, ChannelRatingHelpers.qualityTier(2.5f))
        assertEquals(ChannelQualityTier.POOR, ChannelRatingHelpers.qualityTier(2.4f))

        assertEquals(SecurityRiskTier.LOW, ChannelRatingHelpers.riskTier(10))
        assertEquals(SecurityRiskTier.MODERATE, ChannelRatingHelpers.riskTier(25))
        assertEquals(SecurityRiskTier.HIGH, ChannelRatingHelpers.riskTier(50))
        assertEquals(SecurityRiskTier.CRITICAL, ChannelRatingHelpers.riskTier(85))
    }

    @Test
    fun selectDisplayRatingsHandles24And5And6GhzBands() {
        val ratings24 = listOf(
            rating(RfBand.GHZ_2_4, 1, 80f, 4.2f, nonOverlap = true),
            rating(RfBand.GHZ_2_4, 2, 40f, 2.0f, nonOverlap = false),
            rating(RfBand.GHZ_2_4, 6, 90f, 4.6f, nonOverlap = true),
            rating(RfBand.GHZ_2_4, 11, 70f, 3.8f, nonOverlap = true)
        )
        val report24 = BandChannelReport(RfBand.GHZ_2_4, ratings24, ratings24[2], ratings24[2])
        assertEquals(listOf(1, 6, 11), ChannelRatingHelpers.selectDisplayRatings(report24).map { it.channel })

        val ratings5 = (1..10).map { i ->
            rating(RfBand.GHZ_5, 36 + i * 4, i * 10f, (i / 2f).coerceAtMost(5f), nonOverlap = false)
        }
        val report5 = BandChannelReport(RfBand.GHZ_5, ratings5, ratings5.last(), ratings5.last())
        val selected5 = ChannelRatingHelpers.selectDisplayRatings(report5)
        assertEquals(8, selected5.size)
        assertTrue(selected5.first().qualityScore >= selected5.last().qualityScore)

        val ratings6 = listOf(
            rating(RfBand.GHZ_6, 5, 60f, 3.0f, nonOverlap = false),
            rating(RfBand.GHZ_6, 37, 95f, 4.8f, nonOverlap = false)
        )
        val report6 = BandChannelReport(RfBand.GHZ_6, ratings6, ratings6[1], ratings6[1])
        assertEquals(listOf(37, 5), ChannelRatingHelpers.selectDisplayRatings(report6).map { it.channel })
    }

    @Test
    fun spectrumProjectionComputesFreqBoundsTicksAndCoordinates() {
        assertEquals(2395f to 2498f, SpectrumProjection.freqBoundsMhz(RfBand.GHZ_2_4))
        assertEquals(5160f to 5845f, SpectrumProjection.freqBoundsMhz(RfBand.GHZ_5))
        assertEquals(5935f to 7115f, SpectrumProjection.freqBoundsMhz(RfBand.GHZ_6))

        assertEquals(2412f, SpectrumProjection.channelFreqMhz(RfBand.GHZ_2_4, 1), 0.01f)
        assertEquals(2484f, SpectrumProjection.channelFreqMhz(RfBand.GHZ_2_4, 14), 0.01f)
        assertEquals(5180f, SpectrumProjection.channelFreqMhz(RfBand.GHZ_5, 36), 0.01f)
        assertEquals(5935f, SpectrumProjection.channelFreqMhz(RfBand.GHZ_6, 2), 0.01f)
        assertEquals(5975f, SpectrumProjection.channelFreqMhz(RfBand.GHZ_6, 5), 0.01f)

        val xMin = SpectrumProjection.projectFreqToX(2000f, 2395f, 2498f, 34f, 200f)
        val xMax = SpectrumProjection.projectFreqToX(3000f, 2395f, 2498f, 34f, 200f)
        assertEquals(34f, xMin, 0.01f)
        assertEquals(234f, xMax, 0.01f)

        val yBottom = SpectrumProjection.projectDbmToY(-100f, -100f, -30f, 16f, 140f)
        val yTop = SpectrumProjection.projectDbmToY(-30f, -100f, -30f, 16f, 140f)
        val yMid = SpectrumProjection.projectDbmToY(-65f, -100f, -30f, 16f, 140f)
        assertEquals(156f, yBottom, 0.01f)
        assertEquals(16f, yTop, 0.01f)
        assertEquals(86f, yMid, 0.01f)

        assertEquals(34f, SpectrumProjection.projectSampleIndexToX(0, 1, 34f, 200f), 0.01f)
        assertEquals(134f, SpectrumProjection.projectSampleIndexToX(1, 3, 34f, 200f), 0.01f)
        assertEquals(234f, SpectrumProjection.projectSampleIndexToX(2, 3, 34f, 200f), 0.01f)
    }

    private fun cell(
        tech: CellularTech,
        isServing: Boolean,
        operator: String = "Proximus",
        rsrpDbm: Int? = null,
        earfcn: Int? = null,
        nrarfcn: Int? = null,
        bandNumber: Int? = null,
        bandwidthKhz: Int? = null,
        role: CellularConnectionRole
    ): CellRecord = CellRecord(
        tech = tech,
        isServing = isServing,
        rsrpDbm = rsrpDbm,
        rsrqDbm = null,
        rssnrDb = null,
        rssiDbm = null,
        pci = null,
        cellId = null,
        tac = null,
        operator = operator,
        earfcn = earfcn,
        nrarfcn = nrarfcn,
        arfcn = null,
        mcc = null,
        mnc = null,
        timestampMs = 0L,
        connectionRole = role,
        bandNumber = bandNumber,
        bandwidthKhz = bandwidthKhz
    )

    private fun rating(
        band: RfBand,
        channel: Int,
        score: Float,
        stars: Float,
        nonOverlap: Boolean
    ): ChannelRating = ChannelRating(
        band = band,
        channel = channel,
        centerFreqMhz = SpectrumProjection.channelFreqMhz(band, channel).roundToInt(),
        isDfs = false,
        isPsc = band == RfBand.GHZ_6 && (channel - 5) % 16 == 0,
        isNonOverlapping24 = nonOverlap,
        coChannelCount = 0,
        adjacentChannelCount = 0,
        qualityScore = score,
        stars = stars,
        wholeStars = stars.roundToInt(),
        interferencePenalty = 0f,
        recommendedWidthMhz = 20
    )
}
