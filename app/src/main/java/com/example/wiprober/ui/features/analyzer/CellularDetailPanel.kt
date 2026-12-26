package com.example.wiprober.ui.features.analyzer

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.wiprober.mapper.engine.radio.CellRecord
import com.example.wiprober.mapper.engine.radio.CellularAvailability
import com.example.wiprober.mapper.engine.radio.CellularConnectionRole
import com.example.wiprober.mapper.engine.radio.CellularRadioMode
import com.example.wiprober.mapper.engine.radio.CellularSnapshot
import com.example.wiprober.mapper.engine.radio.CellularTelemetrySource
import com.example.wiprober.ui.overlay.FloatingRfHudService

private val BgCard = Color(0xFF141B24)
private val BorderSubtle = Color(0xFF24303F)
private val AccentCyan = Color(0xFF00E5FF)
private val OkEmerald = Color(0xFF00E676)
private val WarnAmber = Color(0xFFFBBF24)
private val ErrCoral = Color(0xFFF87171)
private val TextPrimary = Color(0xFFE2E8F0)
private val TextMuted = Color(0xFF94A3B8)

/** Pure formatting helpers shared by Compose and legacy analyzer views. */
object CellularDetailFormatter {
    fun radioBadgeLabel(mode: CellularRadioMode): String = when (mode) {
        CellularRadioMode.NR_5G_SA -> "5G SA"
        CellularRadioMode.NR_5G_NSA -> "5G NSA"
        CellularRadioMode.LTE_CA_4G_PLUS -> "4G+ CA"
        CellularRadioMode.LTE_4G -> "4G LTE"
        CellularRadioMode.WCDMA_3G -> "3G"
        CellularRadioMode.GSM_2G -> "2G"
        CellularRadioMode.UNKNOWN -> "UNKNOWN"
    }

    fun normalizeSinr(sinrDb: Int?): Float =
        if (sinrDb == null) 0f else ((sinrDb + 10f) / 40f).coerceIn(0f, 1f)

    fun normalizeCqi(cqi: Int?): Float =
        if (cqi == null) 0f else (cqi / 15f).coerceIn(0f, 1f)

    fun caChipLabel(cell: CellRecord): String {
        val band = cell.bandNumber?.let { "B$it" } ?: cell.earfcn?.let { "E$it" } ?: cell.nrarfcn?.let { "N$it" } ?: cell.tech.name
        val bw = cell.bandwidthKhz?.takeIf { it > 0 }?.let { " ${it / 1000}MHz" }.orEmpty()
        val rsrp = cell.rsrpDbm?.let { " ${it}dBm" }.orEmpty()
        val prefix = if (cell.connectionRole == CellularConnectionRole.PRIMARY) "PCC " else "SCC "
        return "$prefix$band$bw$rsrp"
    }
}

/**
 * Compose M3 Cellular Detail Panel: 4G+ CA component chips, 5G NSA/SA badge,
 * `eNB`/`gNB` identity, `SINR`/`CQI` gauges, and 1-tap opt-in Floating HUD switch.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CellularDetailPanel(
    snapshot: CellularSnapshot?,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var hudEnabled by remember { mutableStateOf(FloatingRfHudService.isRunning) }

    Surface(
        modifier = modifier.fillMaxWidth(),
        color = BgCard,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, BorderSubtle)
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            // Header row: 5G NSA/SA badge + NetMonster/Fallback chip
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "CELLULAIRE PRO",
                    color = AccentCyan,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    val mode = snapshot?.radioMode ?: CellularRadioMode.UNKNOWN
                    val badgeColor = when (mode) {
                        CellularRadioMode.NR_5G_SA, CellularRadioMode.NR_5G_NSA -> OkEmerald
                        CellularRadioMode.LTE_CA_4G_PLUS -> AccentCyan
                        CellularRadioMode.LTE_4G -> WarnAmber
                        else -> TextMuted
                    }
                    StatusPill(CellularDetailFormatter.radioBadgeLabel(mode), badgeColor)
                    if (snapshot != null && snapshot.availability == CellularAvailability.READY) {
                        val srcLabel = if (snapshot.telemetrySource == CellularTelemetrySource.NETMONSTER) "NetMonster" else "Fallback"
                        StatusPill(srcLabel, TextMuted)
                    }
                }
            }

            if (snapshot == null || snapshot.availability != CellularAvailability.READY) {
                Text(
                    text = "Télémétrie cellulaire indisponible (${snapshot?.availability?.name ?: "En attente"})",
                    color = TextMuted,
                    fontSize = 12.sp
                )
            } else {
                val primary = snapshot.servingCells.firstOrNull()
                if (primary != null) {
                    // Identity summary: eNB / gNB / Sector / PCI / TAC / TA
                    val nodeLabel = when {
                        primary.gnbId != null -> "gNB ${primary.gnbId}"
                        primary.enbId != null -> "eNB ${primary.enbId}"
                        else -> "CID ${primary.cellId ?: "—"}"
                    }
                    Text(
                        text = "$nodeLabel · Sec ${primary.sectorId ?: "—"} · PCI ${primary.pci ?: "—"} · TAC ${primary.tac ?: "—"} · TA ${primary.timingAdvance ?: "—"}",
                        color = TextPrimary,
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace
                    )

                    // SINR & CQI Gauges
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        MetricGauge(
                            label = "SINR",
                            valueText = primary.sinrDb?.let { "$it dB" } ?: "—",
                            progress = CellularDetailFormatter.normalizeSinr(primary.sinrDb),
                            color = when {
                                (primary.sinrDb ?: -20) >= 13 -> OkEmerald
                                (primary.sinrDb ?: -20) >= 5 -> AccentCyan
                                (primary.sinrDb ?: -20) >= 0 -> WarnAmber
                                else -> ErrCoral
                            },
                            modifier = Modifier.weight(1f)
                        )
                        MetricGauge(
                            label = "CQI",
                            valueText = primary.cqi?.let { "$it / 15" } ?: "—",
                            progress = CellularDetailFormatter.normalizeCqi(primary.cqi),
                            color = when {
                                (primary.cqi ?: 0) >= 10 -> OkEmerald
                                (primary.cqi ?: 0) >= 6 -> AccentCyan
                                else -> WarnAmber
                            },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                // 4G+ CA & 5G NSA Secondary component chips
                val carriers = snapshot.servingCells
                if (carriers.isNotEmpty() || snapshot.carrierAggregationActive) {
                    Text(
                        text = if (snapshot.carrierAggregationActive) {
                            "PORTEUSES (${snapshot.caComponentCount}x CA)"
                        } else {
                            "PORTEUSES ACTIVES (${carriers.size})"
                        },
                        color = TextMuted,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        carriers.forEach { cell ->
                            val chipColor = when (cell.connectionRole) {
                                CellularConnectionRole.PRIMARY -> OkEmerald
                                CellularConnectionRole.SECONDARY_NR_NSA -> AccentCyan
                                CellularConnectionRole.SECONDARY_CA -> WarnAmber
                                CellularConnectionRole.NEIGHBOR -> TextMuted
                            }
                            StatusPill(CellularDetailFormatter.caChipLabel(cell), chipColor)
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(2.dp))

            // 1-tap opt-in Floating RF HUD switch
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xFF0B0F14))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("HUD RF Flottant", color = TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    Text(
                        text = if (Settings.canDrawOverlays(context)) "Pilule déplaçable (OFF par défaut)" else "Autorisation overlay requise",
                        color = TextMuted,
                        fontSize = 10.sp
                    )
                }
                Switch(
                    checked = hudEnabled,
                    onCheckedChange = { wantOn ->
                        if (wantOn) {
                            if (Settings.canDrawOverlays(context)) {
                                hudEnabled = FloatingRfHudService.start(context)
                            } else {
                                hudEnabled = false
                                val req = Intent(
                                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:${context.packageName}")
                                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                runCatching { context.startActivity(req) }
                            }
                        } else {
                            FloatingRfHudService.stop(context)
                            hudEnabled = false
                        }
                    },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Color.Black,
                        checkedTrackColor = AccentCyan,
                        uncheckedThumbColor = TextMuted,
                        uncheckedTrackColor = BorderSubtle
                    )
                )
            }
        }
    }
}

@Composable
private fun MetricGauge(
    label: String,
    valueText: String,
    progress: Float,
    color: Color,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, color = TextMuted, fontSize = 10.sp, fontWeight = FontWeight.Bold)
            Text(valueText, color = color, fontSize = 11.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
        }
        LinearProgressIndicator(
            progress = { progress },
            modifier = Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(RoundedCornerShape(3.dp)),
            color = color,
            trackColor = Color(0xFF0B0F14)
        )
    }
}

@Composable
private fun StatusPill(text: String, color: Color) {
    Surface(
        color = color.copy(alpha = 0.14f),
        shape = RoundedCornerShape(6.dp),
        border = BorderStroke(1.dp, color.copy(alpha = 0.6f))
    ) {
        Text(
            text = text,
            color = color,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
        )
    }
}
