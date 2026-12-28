package com.example.wiprober.core.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.example.wiprober.core.diagnostics.CrashAndLogManager
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.engine.RemediationAction
import com.example.wiprober.core.system.SafeIntentLauncher
import com.example.wiprober.ui.theme.PingLynxThemeTokens
import kotlinx.coroutines.flow.Flow

/** Snapshot of an async error captured from a [SafeCoroutineScope] error stream. */
data class FeatureErrorBanner(
    val featureId: String,
    val message: String,
    val recoverable: Boolean = true,
    val timestampMs: Long = System.currentTimeMillis()
)

/**
 * Mandatory Compose M3 recovery boundary wrapping every feature route (`F1..F10`).
 *
 * Renders:
 * - Full-bleed fallback card for non-recoverable [EngineState.Degraded] states.
 * - Compact top warning banner with 1-tap remediation & retry for recoverable [EngineState.Degraded].
 * - Dismissible fallback error card when [errorFlow] emits an async failure.
 */
@Composable
fun SafeFeatureHost(
    featureId: String,
    engineState: EngineState = EngineState.Running,
    errorFlow: Flow<Throwable>? = null,
    onRetry: (() -> Unit)? = null,
    onRemediation: ((RemediationAction) -> Unit)? = null,
    onDismissError: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit
) {
    val context = LocalContext.current
    var lastError by remember(featureId) { mutableStateOf<FeatureErrorBanner?>(null) }

    LaunchedEffect(featureId, errorFlow) {
        errorFlow?.collect { error ->
            CrashAndLogManager.e("SafeFeatureHost:$featureId", "Captured feature error", error)
            lastError = FeatureErrorBanner(
                featureId = featureId,
                message = error.message?.takeIf { it.isNotBlank() } ?: error::class.java.simpleName.orEmpty(),
                recoverable = true
            )
        }
    }

    val handleRemediation: (RemediationAction) -> Unit = { action ->
        if (onRemediation != null) {
            onRemediation(action)
        } else {
            SafeIntentLauncher.launchRemediation(context, action)
        }
    }

    val degraded = engineState as? EngineState.Degraded
    if (degraded != null && !degraded.recoverable) {
        DegradedFallbackCard(
            featureId = featureId,
            degraded = degraded,
            onRemediation = degraded.remediation?.let { act -> { handleRemediation(act) } },
            onRetry = onRetry,
            modifier = modifier.fillMaxSize()
        )
        return
    }

    Column(modifier = modifier.fillMaxSize()) {
        if (degraded != null) {
            DegradedBanner(
                degraded = degraded,
                onRemediation = degraded.remediation?.let { act -> { handleRemediation(act) } },
                onRetry = onRetry,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)
            )
        }
        lastError?.let { err ->
            ErrorRecoveryCard(
                error = err,
                onRetry = {
                    lastError = null
                    onRetry?.invoke()
                },
                onDismiss = {
                    lastError = null
                    onDismissError?.invoke()
                },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)
            )
        }
        Box(modifier = Modifier.weight(1f).fillMaxWidth(), content = content)
    }
}

@Composable
private fun DegradedBanner(
    degraded: EngineState.Degraded,
    onRemediation: (() -> Unit)?,
    onRetry: (() -> Unit)?,
    modifier: Modifier = Modifier
) {
    val tokens = PingLynxThemeTokens.colors
    Surface(
        modifier = modifier,
        shape = PingLynxThemeTokens.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, tokens.statusWarn)
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.WarningAmber, contentDescription = null, tint = tokens.statusWarn, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    text = degraded.reason,
                    style = PingLynxThemeTokens.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f)
                )
            }
            if (onRemediation != null || onRetry != null) {
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (onRemediation != null) {
                        Button(onClick = onRemediation) {
                            Text(remediationLabel(degraded.remediation))
                        }
                    }
                    if (onRetry != null) {
                        OutlinedButton(onClick = onRetry) {
                            Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Retry")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DegradedFallbackCard(
    featureId: String,
    degraded: EngineState.Degraded,
    onRemediation: (() -> Unit)?,
    onRetry: (() -> Unit)?,
    modifier: Modifier = Modifier
) {
    val tokens = PingLynxThemeTokens.colors
    Box(modifier = modifier.padding(24.dp), contentAlignment = Alignment.Center) {
        Surface(
            shape = PingLynxThemeTokens.shapes.large,
            color = MaterialTheme.colorScheme.surfaceContainer,
            border = BorderStroke(1.dp, tokens.statusError)
        ) {
            Column(
                modifier = Modifier.padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(Icons.Rounded.ErrorOutline, contentDescription = null, tint = tokens.statusError, modifier = Modifier.size(36.dp))
                Text(text = featureId, style = PingLynxThemeTokens.typography.titleMedium)
                Text(text = degraded.code.name, style = PingLynxThemeTokens.typography.labelSmall, color = tokens.statusError)
                Text(text = degraded.reason, style = PingLynxThemeTokens.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (onRemediation != null) {
                        Button(onClick = onRemediation) { Text(remediationLabel(degraded.remediation)) }
                    }
                    if (onRetry != null) {
                        OutlinedButton(onClick = onRetry) { Text("Retry") }
                    }
                }
            }
        }
    }
}

@Composable
private fun ErrorRecoveryCard(
    error: FeatureErrorBanner,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val tokens = PingLynxThemeTokens.colors
    Surface(
        modifier = modifier,
        shape = PingLynxThemeTokens.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, tokens.statusError)
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.ErrorOutline, contentDescription = null, tint = tokens.statusError, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    text = error.message.ifBlank { "Unexpected feature error" },
                    style = PingLynxThemeTokens.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f)
                )
            }
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onRetry) { Text("Retry") }
                TextButton(onClick = onDismiss) { Text("Dismiss") }
            }
        }
    }
}

private fun remediationLabel(action: RemediationAction?): String = when (action) {
    is RemediationAction.RequestPermissions -> "Grant access"
    RemediationAction.OpenWifiSettings -> "Enable Wi-Fi"
    RemediationAction.OpenLocationSettings -> "Enable Location"
    RemediationAction.OpenBluetoothSettings -> "Enable Bluetooth"
    RemediationAction.OpenDeveloperOptions -> "Dev Options"
    RemediationAction.OpenDeviceInfoSettings -> "Enable Dev Mode"
    RemediationAction.OpenAppSettings -> "App Settings"
    RemediationAction.OpenUsageAccessSettings -> "Usage Access"
    RemediationAction.OpenOverlaySettings -> "Overlay Access"
    RemediationAction.OpenBatterySettings -> "Battery Settings"
    null -> "Fix"
}
