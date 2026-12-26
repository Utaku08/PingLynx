package com.example.wiprober.ui.features.mapper

import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.wiprober.mapper.engine.ExportFormat
import com.example.wiprober.ui.theme.MonoNumericStyle
import com.example.wiprober.ui.theme.PingLynxThemeTokens

/** Scope selected in [ExportBundleSheet]: active floor only or complete multi-floor `.zip`. */
enum class ExportScope(val label: String) {
    SINGLE_FLOOR("Étage actif"),
    MULTI_FLOOR_ZIP("Projet multi-étages (.zip)")
}

/** Toggleable export artifacts in the unified SAF export modal. */
enum class BundleExportOption(val label: String, val mappedFormat: ExportFormat? = null) {
    HTML("HTML", ExportFormat.HTML),
    PDF_RECETTE("PDF Recette", null),
    JSON("JSON", ExportFormat.JSON),
    MD("MD", ExportFormat.MARKDOWN),
    GEOJSON("GeoJSON", ExportFormat.GEOJSON),
    ESX(".esx", ExportFormat.ESX),
    PCAP("PCAP", null)
}

/** Immutable selection payload emitted when the user confirms export in [ExportBundleSheet]. */
data class ExportBundleSelection(
    val scope: ExportScope,
    val options: Set<BundleExportOption>,
    val includePerFloorPdf: Boolean
) {
    val includePdf: Boolean get() = BundleExportOption.PDF_RECETTE in options
    val includePcap: Boolean get() = BundleExportOption.PCAP in options
    val structuredFormats: Set<ExportFormat>
        get() = options.mapNotNull { it.mappedFormat }.toSet()
}

/**
 * Unified SAF export bottom sheet supporting single-floor or full Multi-Floor Project `.zip`
 * with format toggles (`HTML`, `PDF Recette`, `JSON`, `MD`, `GeoJSON`, `.esx`, optional `PCAP`).
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ExportBundleSheet(
    state: MapperUiState,
    onToggleFormat: (ExportFormat) -> Unit,
    onRequestSafFolder: () -> Unit,
    onConfirmBundleExport: (ExportBundleSelection) -> Unit,
    onShareLastExport: () -> Unit,
    onDismiss: () -> Unit,
    hasPcapCapture: Boolean = false,
    onAttachPcap: (() -> Unit)? = null
) {
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors
    val hasProject = state.activeProject != null && state.floors.isNotEmpty()
    var scope by remember(hasProject) {
        mutableStateOf(if (hasProject && state.floors.size > 1) ExportScope.MULTI_FLOOR_ZIP else ExportScope.SINGLE_FLOOR)
    }
    var includePdf by remember { mutableStateOf(true) }
    var includePcap by remember(hasPcapCapture) { mutableStateOf(hasPcapCapture) }
    var includePerFloorPdf by remember { mutableStateOf(false) }

    val selectedOptions = remember(state.selectedExportFormats, includePdf, includePcap) {
        buildSet {
            BundleExportOption.entries.forEach { opt ->
                when (opt) {
                    BundleExportOption.PDF_RECETTE -> if (includePdf) add(opt)
                    BundleExportOption.PCAP -> if (includePcap) add(opt)
                    else -> if (opt.mappedFormat in state.selectedExportFormats) add(opt)
                }
            }
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                Text("Exporter (SAF offline)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text(
                    state.activeProject?.siteName?.take(24) ?: "Session active",
                    style = MaterialTheme.typography.labelSmall,
                    color = cs.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            // Scope toggle: single floor vs multi-floor project ZIP
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = scope == ExportScope.SINGLE_FLOOR,
                    onClick = { scope = ExportScope.SINGLE_FLOOR },
                    leadingIcon = { Icon(Icons.Rounded.Layers, null, Modifier.size(16.dp)) },
                    label = { Text(ExportScope.SINGLE_FLOOR.label, maxLines = 1) }
                )
                FilterChip(
                    selected = scope == ExportScope.MULTI_FLOOR_ZIP,
                    onClick = { scope = ExportScope.MULTI_FLOOR_ZIP },
                    enabled = hasProject,
                    leadingIcon = { Icon(Icons.Rounded.FolderZip, null, Modifier.size(16.dp)) },
                    label = {
                        val suffix = if (hasProject) " (${state.floors.size})" else ""
                        Text("Projet .zip$suffix", maxLines = 1)
                    }
                )
            }

            // SAF destination directory selector
            val folderLabel = state.safTreeUri?.let { Uri.parse(it).lastPathSegment ?: it }
                ?: "Documents/PingLynx (défaut)"
            Surface(color = cs.surfaceContainerHigh, shape = RoundedCornerShape(8.dp), modifier = Modifier.fillMaxWidth()) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
                    Arrangement.SpaceBetween,
                    Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Destination SAF", style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
                        Text(folderLabel, style = MonoNumericStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    TextButton(onClick = onRequestSafFolder) { Text("Choisir") }
                }
            }

            // Format toggles
            Text("Formats inclus", style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                BundleExportOption.entries.forEach { opt ->
                    val selected = opt in selectedOptions
                    FilterChip(
                        selected = selected,
                        onClick = {
                            when (opt) {
                                BundleExportOption.PDF_RECETTE -> includePdf = !includePdf
                                BundleExportOption.PCAP -> {
                                    if (!hasPcapCapture && onAttachPcap != null) onAttachPcap()
                                    else includePcap = !includePcap
                                }
                                else -> opt.mappedFormat?.let(onToggleFormat)
                            }
                        },
                        label = { Text(opt.label, maxLines = 1) }
                    )
                }
            }

            if (scope == ExportScope.MULTI_FLOOR_ZIP && includePdf) {
                Row(
                    Modifier.fillMaxWidth(),
                    Arrangement.SpaceBetween,
                    Alignment.CenterVertically
                ) {
                    Text("Générer un PDF par étage dans l'archive", style = MaterialTheme.typography.bodySmall)
                    Switch(checked = includePerFloorPdf, onCheckedChange = { includePerFloorPdf = it })
                }
            }

            if (includePcap && !hasPcapCapture) {
                Text(
                    "Aucune capture PCAP jointe (PCAPdroid Bridge optionnel).",
                    style = MaterialTheme.typography.labelSmall,
                    color = ext.statusWarn
                )
            }

            if (state.isExporting) {
                LinearProgressIndicator(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)))
            }
            state.exportMessage?.let { msg ->
                Text(msg, style = MaterialTheme.typography.bodySmall, color = cs.primary)
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        onConfirmBundleExport(ExportBundleSelection(scope, selectedOptions, includePerFloorPdf))
                    },
                    enabled = !state.isExporting && selectedOptions.isNotEmpty(),
                    modifier = Modifier.weight(1f).height(48.dp)
                ) {
                    Icon(
                        if (scope == ExportScope.MULTI_FLOOR_ZIP) Icons.Rounded.FolderZip else Icons.Rounded.IosShare,
                        null,
                        Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(if (state.isExporting) "Export…" else if (scope == ExportScope.MULTI_FLOOR_ZIP) "Exporter .zip" else "Exporter")
                }
                if (state.lastExportResult != null) {
                    OutlinedButton(onClick = onShareLastExport, modifier = Modifier.height(48.dp)) {
                        Icon(Icons.Rounded.Share, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Partager")
                    }
                }
            }
        }
    }
}
