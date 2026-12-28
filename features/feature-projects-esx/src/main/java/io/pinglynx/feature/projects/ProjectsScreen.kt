package io.pinglynx.feature.projects

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.AddPhotoAlternate
import androidx.compose.material.icons.rounded.FileOpen
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.wiprober.ui.theme.MonoNumericStyle
import com.example.wiprober.ui.theme.PingLynxThemeTokens

private const val ASSUMED_METERS_PER_PIXEL = 0.025

/** Pure Compose Material 3 Projects & `.esx` hub screen. */
@Composable
fun ProjectsScreen(
    state: ProjectsUiState,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onPickNewFloorplan: () -> Unit,
    onConfirmCreateProject: (projectName: String, floorName: String) -> Unit,
    onDismissCreateProject: () -> Unit,
    onPickImportEsx: () -> Unit,
    onOpenProject: (projectId: String) -> Unit,
    onRequestExportEsx: (projectId: String) -> Unit,
    onConfirmUncalibratedExport: () -> Unit,
    onDismissExportPreflight: () -> Unit,
    onVerifyIntegrity: (projectId: String) -> Unit,
    onRenameProject: (projectId: String, newTitle: String) -> Unit,
    onDeleteProject: (projectId: String) -> Unit,
    onDismissFeedback: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors
    var renameTarget by remember { mutableStateOf<ProjectCardModel?>(null) }
    var deleteTarget by remember { mutableStateOf<ProjectCardModel?>(null) }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = cs.background
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(cs.background)
                .padding(innerPadding)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                IconButton(onClick = onBack, modifier = Modifier.size(44.dp)) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Retour")
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        "Projets Survey & .esx",
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        "Conteneur immuable Ekahau v3",
                        style = MaterialTheme.typography.labelSmall,
                        color = cs.onSurfaceVariant
                    )
                }
                IconButton(onClick = onRefresh, modifier = Modifier.size(44.dp)) {
                    Icon(Icons.Rounded.Refresh, contentDescription = "Actualiser")
                }
            }
            HorizontalDivider(color = ext.hudBorder, thickness = 0.6.dp)

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = onPickNewFloorplan,
                    enabled = state.busyMessage == null,
                    modifier = Modifier.weight(1f).height(46.dp)
                ) {
                    Icon(Icons.Rounded.AddPhotoAlternate, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Nouveau", maxLines = 1)
                }
                OutlinedButton(
                    onClick = onPickImportEsx,
                    enabled = state.busyMessage == null,
                    modifier = Modifier.weight(1f).height(46.dp)
                ) {
                    Icon(Icons.Rounded.FileOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Importer .esx", maxLines = 1)
                }
            }

            state.busyMessage?.let { msg ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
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
                state.projects.isEmpty() -> EmptyProjectsState()
                else -> LazyColumn(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(state.projects, key = { it.id }) { project ->
                        ProjectCard(
                            project = project,
                            busy = state.busyMessage != null,
                            onOpen = { onOpenProject(project.id) },
                            onExport = { onRequestExportEsx(project.id) },
                            onVerifyIntegrity = { onVerifyIntegrity(project.id) },
                            onRename = { renameTarget = project },
                            onDelete = { deleteTarget = project }
                        )
                    }
                }
            }
        }
    }

    state.pendingFloorplanSelection?.let { plan ->
        val defaultTitle = remember(plan.sourceRef) {
            plan.displayName.substringBeforeLast('.').ifBlank { "Nouveau site" }
        }
        var projectName by remember(plan.sourceRef) { mutableStateOf(defaultTitle) }
        var floorName by remember(plan.sourceRef) { mutableStateOf("Étage 1") }
        AlertDialog(
            onDismissRequest = onDismissCreateProject,
            title = { Text("Nouveau projet Survey") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        plan.displayName,
                        style = MonoNumericStyle.copy(fontSize = 11.sp),
                        color = cs.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    OutlinedTextField(projectName, { projectName = it }, label = { Text("Nom du projet") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(floorName, { floorName = it }, label = { Text("Nom du 1er étage") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                }
            },
            confirmButton = {
                Button(onClick = { onConfirmCreateProject(projectName.ifBlank { defaultTitle }, floorName.ifBlank { "Étage 1" }) }) {
                    Text("Créer")
                }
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
                Button(enabled = title.isNotBlank(), onClick = { onRenameProject(target.id, title); renameTarget = null }) {
                    Text("Enregistrer")
                }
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
                    Text("Étages sans échelle confirmée pour « ${preflight.projectTitle} » :", style = MaterialTheme.typography.bodySmall)
                    Text(preflight.uncalibratedFloorNames.joinToString("\n") { "• $it" }, style = MonoNumericStyle.copy(fontSize = 11.sp), color = ext.statusWarn)
                    Text(
                        "Continuer applique $ASSUMED_METERS_PER_PIXEL m/px uniquement à cet export sans marquer les étages comme calibrés.",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant
                    )
                }
            },
            confirmButton = { Button(onClick = onConfirmUncalibratedExport) { Text("Exporter quand même") } },
            dismissButton = { TextButton(onClick = onDismissExportPreflight) { Text("Annuler") } }
        )
    }
}

@Composable
private fun EmptyProjectsState() {
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors
    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Surface(color = cs.surfaceContainer, shape = PingLynxThemeTokens.shapes.medium, border = BorderStroke(0.8.dp, ext.hudBorder)) {
            Column(Modifier.padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Rounded.Layers, contentDescription = null, tint = cs.primary, modifier = Modifier.size(36.dp))
                Text("Aucun projet Survey", style = MaterialTheme.typography.titleSmall)
                Text(
                    "Créez un projet depuis un plan d'étage ou importez une archive Ekahau .esx.",
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant
                )
            }
        }
    }
}
