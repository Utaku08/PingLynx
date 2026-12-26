package com.example.wiprober.ui.features.projects

import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.wiprober.FloorScalePolicy
import com.example.wiprober.ProjectSourceType
import com.example.wiprober.ui.theme.MonoNumericStyle
import com.example.wiprober.ui.theme.PingLynxThemeTokens
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Pending floorplan chosen via SAF picker awaiting project/first-floor names. */
data class PendingNewProjectPlan(val uri: Uri, val displayName: String)

/**
 * 100% Compose Material 3 Survey & `.esx` Projects hub styled with [PingLynxThemeTokens].
 * Preserves full schema-v3 `.esx` import/export, scale preflight, and confirmed deletion.
 */
@Composable
fun EsxProjectsScreen(
    state: EsxProjectsUiState,
    pendingNewPlan: PendingNewProjectPlan?,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onPickNewFloorplan: () -> Unit,
    onConfirmCreateProject: (projectName: String, floorName: String) -> Unit,
    onDismissCreateProject: () -> Unit,
    onPickImportEsx: () -> Unit,
    onOpenMapper: (projectId: String) -> Unit,
    onRequestExportEsx: (projectId: String) -> Unit,
    onConfirmUncalibratedExport: () -> Unit,
    onDismissExportPreflight: () -> Unit,
    onRenameProject: (projectId: String, newTitle: String) -> Unit,
    onDeleteProject: (projectId: String) -> Unit,
    onDismissFeedback: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors
    var renameTarget by remember { mutableStateOf<EsxProjectCardModel?>(null) }
    var deleteTarget by remember { mutableStateOf<EsxProjectCardModel?>(null) }

    Column(Modifier.fillMaxSize().background(cs.background)) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            IconButton(onClick = onBack, modifier = Modifier.size(44.dp)) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Retour")
            }
            Column(Modifier.weight(1f)) {
                Text("Projets Survey & .esx", style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("Conteneur immuable Ekahau v3", style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
            }
            IconButton(onClick = onRefresh, modifier = Modifier.size(44.dp)) {
                Icon(Icons.Rounded.Refresh, contentDescription = "Actualiser")
            }
        }
        HorizontalDivider(color = ext.hudBorder, thickness = 0.6.dp)

        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = onPickNewFloorplan,
                enabled = state.busyMessage == null,
                modifier = Modifier.weight(1f).height(46.dp)
            ) {
                Icon(Icons.Rounded.AddPhotoAlternate, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Nouveau", maxLines = 1)
            }
            OutlinedButton(
                onClick = onPickImportEsx,
                enabled = state.busyMessage == null,
                modifier = Modifier.weight(1f).height(46.dp)
            ) {
                Icon(Icons.Rounded.FileOpen, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Importer .esx", maxLines = 1)
            }
        }

        state.busyMessage?.let { msg ->
            Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(msg, style = MaterialTheme.typography.labelSmall, color = cs.primary)
            }
        }

        state.errorMessage?.let { msg ->
            FeedbackBanner(msg, ext.statusError, onDismissFeedback)
        }
        state.statusMessage?.let { msg ->
            FeedbackBanner(msg, ext.statusOk, onDismissFeedback)
        }
        if (state.unavailableCount > 0) {
            FeedbackBanner("${state.unavailableCount} projet(s) illisible(s) masqué(s)", ext.statusWarn, onDismiss = null)
        }

        when {
            state.isLoading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = cs.primary)
            }
            state.projects.isEmpty() -> Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                Surface(
                    color = cs.surfaceContainer,
                    shape = PingLynxThemeTokens.shapes.medium,
                    border = BorderStroke(0.8.dp, ext.hudBorder)
                ) {
                    Column(Modifier.padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Rounded.Layers, null, tint = cs.primary, modifier = Modifier.size(36.dp))
                        Text("Aucun projet Survey", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "Créez un projet depuis un plan d'étage ou importez une archive Ekahau .esx.",
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant
                        )
                    }
                }
            }
            else -> LazyColumn(
                Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(state.projects, key = { it.id }) { project ->
                    EsxProjectCard(
                        project = project,
                        busy = state.busyMessage != null,
                        onOpenMapper = { onOpenMapper(project.id) },
                        onExport = { onRequestExportEsx(project.id) },
                        onRename = { renameTarget = project },
                        onDelete = { deleteTarget = project }
                    )
                }
            }
        }
    }

    pendingNewPlan?.let { plan ->
        val defaultTitle = remember(plan.uri) { plan.displayName.substringBeforeLast('.').ifBlank { "Nouveau site" } }
        var projectName by remember(plan.uri) { mutableStateOf(defaultTitle) }
        var floorName by remember(plan.uri) { mutableStateOf("Étage 1") }
        AlertDialog(
            onDismissRequest = onDismissCreateProject,
            title = { Text("Nouveau projet Survey") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(plan.displayName, style = MonoNumericStyle.copy(fontSize = 11.sp), color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    OutlinedTextField(projectName, { projectName = it }, label = { Text("Nom du projet") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(floorName, { floorName = it }, label = { Text("Nom du 1er étage") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                }
            },
            confirmButton = {
                Button(
                    onClick = { onConfirmCreateProject(projectName.ifBlank { defaultTitle }, floorName.ifBlank { "Étage 1" }) }
                ) { Text("Créer") }
            },
            dismissButton = { TextButton(onClick = onDismissCreateProject) { Text("Annuler") } }
        )
    }

    renameTarget?.let { target ->
        var title by remember(target.id) { mutableStateOf(target.title) }
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text("Renommer le projet") },
            text = {
                OutlinedTextField(title, { title = it }, label = { Text("Nouveau nom") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            },
            confirmButton = {
                Button(
                    enabled = title.isNotBlank(),
                    onClick = { onRenameProject(target.id, title); renameTarget = null }
                ) { Text("Enregistrer") }
            },
            dismissButton = { TextButton(onClick = { renameTarget = null }) { Text("Annuler") } }
        )
    }

    deleteTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("Supprimer « ${target.title} » ?") },
            text = {
                Text(
                    "Supprime définitivement ce projet local, ses ${target.floorCount} étage(s), ses mesures et l'archive source base.esx. Exportez une copie d'abord si nécessaire.",
                    style = MaterialTheme.typography.bodySmall
                )
            },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = ext.statusError),
                    onClick = { onDeleteProject(target.id); deleteTarget = null }
                ) { Text("Supprimer") }
            },
            dismissButton = { TextButton(onClick = { deleteTarget = null }) { Text("Annuler") } }
        )
    }

    state.pendingExportPreflight?.let { preflight ->
        AlertDialog(
            onDismissRequest = onDismissExportPreflight,
            title = { Text("Échelle non calibrée") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        "Étages sans échelle confirmée pour « ${preflight.projectTitle} » :",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        preflight.uncalibratedFloorNames.joinToString("\n") { "• $it" },
                        style = MonoNumericStyle.copy(fontSize = 11.sp),
                        color = ext.statusWarn
                    )
                    Text(
                        "Continuer applique ${FloorScalePolicy.ASSUMED_METERS_PER_PIXEL} m/px uniquement à cet export sans marquer les étages comme calibrés.",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                Button(onClick = onConfirmUncalibratedExport) { Text("Exporter quand même") }
            },
            dismissButton = { TextButton(onClick = onDismissExportPreflight) { Text("Annuler") } }
        )
    }
}

@Composable
private fun EsxProjectCard(
    project: EsxProjectCardModel,
    busy: Boolean,
    onOpenMapper: () -> Unit,
    onExport: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit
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
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    project.title,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                PillBadge(
                    label = if (project.sourceType == ProjectSourceType.IMPORTED_ESX) "ESX" else "LOCAL",
                    color = if (project.sourceType == ProjectSourceType.IMPORTED_ESX) ext.accentCyan else ext.accentEmerald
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
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilledTonalButton(onClick = onOpenMapper, enabled = !busy, modifier = Modifier.weight(1f).height(40.dp)) {
                    Icon(Icons.Rounded.Map, null, Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Mapper", maxLines = 1, style = MaterialTheme.typography.labelMedium)
                }
                OutlinedButton(onClick = onExport, enabled = !busy, modifier = Modifier.weight(1f).height(40.dp)) {
                    Icon(Icons.Rounded.FileUpload, null, Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Export .esx", maxLines = 1, style = MaterialTheme.typography.labelMedium)
                }
                IconButton(onClick = onRename, enabled = !busy, modifier = Modifier.size(40.dp)) {
                    Icon(Icons.Rounded.Edit, contentDescription = "Renommer", modifier = Modifier.size(18.dp))
                }
                IconButton(onClick = onDelete, enabled = !busy, modifier = Modifier.size(40.dp)) {
                    Icon(Icons.Rounded.DeleteOutline, contentDescription = "Supprimer", tint = ext.statusError, modifier = Modifier.size(18.dp))
                }
            }
        }
    }
}

@Composable
private fun KpiCell(label: String, value: String, modifier: Modifier = Modifier) {
    val cs = MaterialTheme.colorScheme
    Column(
        modifier.clip(RoundedCornerShape(8.dp)).background(cs.surfaceContainerHigh).padding(horizontal = 6.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(value, style = MonoNumericStyle.copy(fontSize = 13.sp, fontWeight = FontWeight.Bold), color = cs.onSurface)
        Text(label, style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp), color = cs.onSurfaceVariant, maxLines = 1)
    }
}

@Composable
private fun PillBadge(label: String, color: androidx.compose.ui.graphics.Color) {
    Surface(
        color = color.copy(alpha = 0.14f),
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(0.7.dp, color.copy(alpha = 0.6f))
    ) {
        Text(
            label,
            style = MonoNumericStyle.copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold),
            color = color,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
        )
    }
}

@Composable
private fun FeedbackBanner(message: String, color: androidx.compose.ui.graphics.Color, onDismiss: (() -> Unit)?) {
    Surface(
        color = color.copy(alpha = 0.12f),
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(0.8.dp, color.copy(alpha = 0.55f)),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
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
