package io.pinglynx.feature.privacy

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.engine.RemediationAction
import com.example.wiprober.core.ui.SafeFeatureHost

/** Feature route identifier for the 5-tab Privacy Shield suite. */
const val PRIVACY_SHIELD_FEATURE_ID = "feature-privacy-shield"

/** Feature route identifier for the passive Wi-Fi RF security audit screen. */
const val RF_SECURITY_AUDIT_FEATURE_ID = "feature-privacy-shield-rf-audit"

/**
 * Hosted entry point for the 5-tab Privacy Shield suite wrapped in [SafeFeatureHost].
 * Per-tab degraded states (`bleDegraded`, `emfDegraded`, `irDegraded`) are surfaced locally inside
 * their respective tabs so the user can always switch freely between tools.
 */
@Composable
fun PrivacyRoute(
    viewModel: PrivacyViewModel,
    navigation: PrivacyNavigationCallbacks = PrivacyNavigationCallbacks(),
    onRemediation: ((RemediationAction) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val state by viewModel.state.collectAsStateWithLifecycle()

    SafeFeatureHost(
        featureId = PRIVACY_SHIELD_FEATURE_ID,
        engineState = EngineState.Running,
        onRetry = {
            when (state.activeTab) {
                PrivacyTab.CAMERAS -> viewModel.startCameraSweep(state.activeCidr)
                PrivacyTab.TRACKERS, PrivacyTab.RADAR -> viewModel.startBleWatch()
                PrivacyTab.EMF -> viewModel.startEmf()
                PrivacyTab.IR_CAMERA -> viewModel.startIr()
            }
        },
        onRemediation = onRemediation,
        modifier = modifier
    ) {
        PrivacyShieldScreen(
            state = state,
            navigation = navigation,
            onSelectTab = viewModel::selectTab,
            onUpdateCidr = viewModel::updateActiveCidr,
            onStartCameraSweep = { viewModel.startCameraSweep(state.activeCidr) },
            onStopCameraSweep = viewModel::stopCameraSweep,
            onStartBleWatch = viewModel::startBleWatch,
            onStopBleWatch = viewModel::stopBleWatch,
            onSelectTracker = { trackerKey ->
                viewModel.selectTracker(trackerKey)
                viewModel.selectTab(PrivacyTab.RADAR)
            },
            onStartEmf = viewModel::startEmf,
            onStopEmf = viewModel::stopEmf,
            onZeroEmfBaseline = viewModel::zeroEmfBaseline,
            onResetEmfPeak = viewModel::resetEmfPeak,
            onStartIr = viewModel::startIr,
            onStopIr = viewModel::stopIr,
            onToggleChecklistItem = viewModel::toggleChecklistItem,
            onRemediation = onRemediation
        )
    }
}

/**
 * Hosted entry point for the passive Wi-Fi RF security audit screen wrapped in [SafeFeatureHost].
 */
@Composable
fun RfSecurityAuditRoute(
    viewModel: PrivacyViewModel,
    navigation: PrivacyNavigationCallbacks = PrivacyNavigationCallbacks(),
    onRemediation: ((RemediationAction) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val state by viewModel.state.collectAsStateWithLifecycle()

    SafeFeatureHost(
        featureId = RF_SECURITY_AUDIT_FEATURE_ID,
        engineState = EngineState.Running,
        onRetry = { viewModel.runRfAudit(state.rfAuditBand) },
        onRemediation = onRemediation,
        modifier = modifier
    ) {
        RfSecurityAuditScreen(
            report = state.rfAuditReport,
            selectedBand = state.rfAuditBand,
            isAuditing = state.isAuditingRf,
            error = state.rfAuditError,
            onSelectBand = { band ->
                viewModel.selectAuditBand(band)
                viewModel.runRfAudit(band)
            },
            onRunAudit = { viewModel.runRfAudit(state.rfAuditBand) },
            onBack = navigation.onBack
        )
    }
}
