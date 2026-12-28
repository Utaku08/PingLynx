package io.pinglynx.feature.ai

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.wiprober.core.engine.RemediationAction
import com.example.wiprober.core.ui.SafeFeatureHost

const val SMART_DIAGNOSE_FEATURE_ID = "feature-ai-smart-diagnose"
const val PINGLYNX_AI_CHAT_FEATURE_ID = "feature-ai-assistant-chat"

/** Hosted entry point for Smart Diagnose wrapped in [SafeFeatureHost]; cancels active streams on exit. */
@Composable
fun SmartDiagnoseRoute(
    viewModel: AiAssistantViewModel,
    autoRunIfEmpty: Boolean = false,
    navigation: AiAssistantNavigationCallbacks = AiAssistantNavigationCallbacks(),
    onRemediation: ((RemediationAction) -> Unit)? = null,
    onAskAi: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val state by viewModel.state.collectAsStateWithLifecycle()

    LaunchedEffect(autoRunIfEmpty) {
        if (autoRunIfEmpty && state.lastDiagnoseReport == null && !state.isRunning) {
            viewModel.runSmartDiagnose()
        }
    }

    DisposableEffect(viewModel) {
        onDispose { viewModel.stop() }
    }

    SafeFeatureHost(
        featureId = SMART_DIAGNOSE_FEATURE_ID,
        engineState = state.engineState,
        onRetry = viewModel::runSmartDiagnose,
        onRemediation = onRemediation,
        modifier = modifier
    ) {
        SmartDiagnoseScreen(
            state = state,
            onBack = navigation.onBack,
            onRunDiagnose = viewModel::runSmartDiagnose,
            onStop = viewModel::stop,
            onExportMarkdown = viewModel::exportLastDiagnoseMarkdown,
            onAskAi = onAskAi,
            onOpenRecommendedTool = { tool -> viewModel.openRecommendedTool(tool, navigation) }
        )
    }
}

/** Hosted entry point for PingLynx AI Chat wrapped in [SafeFeatureHost]; cancels active streams on exit. */
@Composable
fun PingLynxAiRoute(
    viewModel: AiAssistantViewModel,
    navigation: AiAssistantNavigationCallbacks = AiAssistantNavigationCallbacks(),
    onRemediation: ((RemediationAction) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val state by viewModel.state.collectAsStateWithLifecycle()

    DisposableEffect(viewModel) {
        onDispose { viewModel.stop() }
    }

    SafeFeatureHost(
        featureId = PINGLYNX_AI_CHAT_FEATURE_ID,
        engineState = state.engineState,
        onRetry = {
            if (state.inputText.isNotBlank()) viewModel.sendQuery(state.inputText)
        },
        onRemediation = onRemediation,
        modifier = modifier
    ) {
        PingLynxAiScreen(
            state = state,
            onBack = navigation.onBack,
            onInputChange = viewModel::onInputChange,
            onSend = viewModel::sendQuery,
            onStop = viewModel::stop,
            onToggleAnonymize = viewModel::toggleAnonymizeIdentifiers,
            onClearHistory = viewModel::clearHistory,
            onOpenRecommendedTool = { tool -> viewModel.openRecommendedTool(tool, navigation) }
        )
    }
}
