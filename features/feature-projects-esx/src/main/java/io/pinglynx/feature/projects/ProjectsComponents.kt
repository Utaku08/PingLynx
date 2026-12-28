package io.pinglynx.feature.projects

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.FileUpload
import androidx.compose.material.icons.rounded.Map
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.wiprober.ui.theme.MonoNumericStyle
import com.example.wiprober.ui.theme.PingLynxThemeTokens
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Project summary card showing origin/calibration badges, KPIs, and survey/ESX actions. */
@Composable
fun ProjectCard(
    project: ProjectCardModel,
    busy: Boolean,
    onOpen: () -> Unit,
    onExport: () -> Unit,
    onVerifyIntegrity: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors
    val dateStr = remember(project.lastOpenedAt) {
        SimpleDateFormat("dd/MM/yy HH:mm", Locale.FRANCE).format(Date(project.lastOpenedAt))
    }

    Surface(
        color = cs.surfaceContainer,
        shape = PingLynxThemeTokens.shapes.medium,
        border = BorderStroke(0.8.dp, ext.hudBorder),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    project.title,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                PillBadge(
                    label = if (project.origin == ProjectOrigin.IMPORTED_ESX) "IMPORTED_ESX" else "NEW",
                    color = if (project.origin == ProjectOrigin.IMPORTED_ESX) ext.accentCyan else ext.accentEmerald
                )
                PillBadge(
                    label = if (project.isCalibrated) "Calibré" else "Échelle auto",
                    color = if (project.isCalibrated) ext.statusOk else ext.statusWarn
                )
            }
            Text(
                "${project.activeFloorName} · $dateStr",
                style = MaterialTheme.typography.labelSmall,
                color = cs.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                KpiCell("Étages", "${project.floorCount}", Modifier.weight(1f))
                KpiCell("APs", "${project.apCount}", Modifier.weight(1f))
                KpiCell("Mesures", "${project.measurementCount}", Modifier.weight(1f))
                KpiCell("Couv. ≥-67", project.coveragePct?.let { "$it%" } ?: "—", Modifier.weight(1f))
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                FilledTonalButton(onClick = onOpen, enabled = !busy, modifier = Modifier.weight(1f).height(40.dp)) {
                    Icon(Icons.Rounded.Map, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Ouvrir", maxLines = 1, style = MaterialTheme.typography.labelMedium)
                }
                OutlinedButton(onClick = onExport, enabled = !busy, modifier = Modifier.weight(1f).height(40.dp)) {
                    Icon(Icons.Rounded.FileUpload, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Exporter", maxLines = 1, style = MaterialTheme.typography.labelMedium)
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                TextButton(onClick = onVerifyIntegrity, enabled = !busy) {
                    Icon(Icons.Rounded.VerifiedUser, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Intégrité", maxLines = 1, style = MaterialTheme.typography.labelMedium)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onRename, enabled = !busy, modifier = Modifier.size(40.dp)) {
                        Icon(Icons.Rounded.Edit, contentDescription = "Renommer", modifier = Modifier.size(18.dp))
                    }
                    IconButton(onClick = onDelete, enabled = !busy, modifier = Modifier.size(40.dp)) {
                        Icon(
                            Icons.Rounded.DeleteOutline,
                            contentDescription = "Supprimer",
                            tint = ext.statusError,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }
    }
}

/** Compact monospace KPI tile used inside [ProjectCard]. */
@Composable
fun KpiCell(label: String, value: String, modifier: Modifier = Modifier) {
    val cs = MaterialTheme.colorScheme
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(cs.surfaceContainerHigh)
            .padding(horizontal = 6.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(value, style = MonoNumericStyle.copy(fontSize = 13.sp, fontWeight = FontWeight.Bold), color = cs.onSurface)
        Text(label, style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp), color = cs.onSurfaceVariant, maxLines = 1)
    }
}

/** Compact bordered status/origin pill badge. */
@Composable
fun PillBadge(label: String, color: Color, modifier: Modifier = Modifier) {
    Surface(
        color = color.copy(alpha = 0.14f),
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(0.7.dp, color.copy(alpha = 0.6f)),
        modifier = modifier
    ) {
        Text(
            label,
            style = MonoNumericStyle.copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold),
            color = color,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
        )
    }
}

/** Dismissible inline feedback banner for status, warning, or error messages. */
@Composable
fun FeedbackBanner(
    message: String,
    color: Color,
    onDismiss: (() -> Unit)?,
    modifier: Modifier = Modifier
) {
    Surface(
        color = color.copy(alpha = 0.12f),
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(0.8.dp, color.copy(alpha = 0.55f)),
        modifier = modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
    ) {
        Row(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(message, style = MaterialTheme.typography.bodySmall, color = color, modifier = Modifier.weight(1f))
            if (onDismiss != null) {
                IconButton(onClick = onDismiss, modifier = Modifier.size(28.dp)) {
                    Icon(Icons.Rounded.Close, contentDescription = "Fermer", tint = color, modifier = Modifier.size(16.dp))
                }
            }
        }
    }
}
