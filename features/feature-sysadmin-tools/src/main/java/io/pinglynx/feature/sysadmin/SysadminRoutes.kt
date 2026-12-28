package io.pinglynx.feature.sysadmin

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.wiprober.core.engine.RemediationAction
import com.example.wiprober.core.ui.SafeFeatureHost

const val TOOLS_HUB_FEATURE_ID = "feature-sysadmin-tools-hub"
const val SSH_TERMINAL_FEATURE_ID = "feature-sysadmin-tools-ssh"
const val SNMP_MIB_FEATURE_ID = "feature-sysadmin-tools-snmp"
const val WIFI_TRANSFER_FEATURE_ID = "feature-sysadmin-tools-transfer"
const val WIFI_VAULT_FEATURE_ID = "feature-sysadmin-tools-vault"
const val SYSADMIN_CALCULATORS_FEATURE_ID = "feature-sysadmin-tools-calculators"
const val WIFI_QR_FEATURE_ID = "feature-sysadmin-tools-qr"
const val ROUTER_GUIDE_FEATURE_ID = "feature-sysadmin-tools-router-guide"
const val PCAP_CAPTURE_FEATURE_ID = "feature-sysadmin-tools-pcap"

/** Hosted entry point for the 24-tool searchable Hub wrapped in [SafeFeatureHost]. */
@Composable
fun ToolsHubRoute(
    viewModel: SysadminUtilitiesViewModel,
    defaultHost: String = "",
    navigation: SysadminNavigationCallbacks = SysadminNavigationCallbacks(),
    onRemediation: ((RemediationAction) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    SafeFeatureHost(
        featureId = TOOLS_HUB_FEATURE_ID,
        engineState = state.engineState,
        onRetry = { viewModel.updateToolQuery(state.toolQuery) },
        onRemediation = onRemediation,
        modifier = modifier
    ) {
        ToolsHubScreen(
            state = state,
            defaultHost = defaultHost,
            onQueryChange = viewModel::updateToolQuery,
            onSelectSection = viewModel::selectToolSection,
            onOpenTool = navigation.onOpenTool
        )
    }
}

/** Hosted entry point for the SSH/Telnet terminal wrapped in [SafeFeatureHost]. */
@Composable
fun SshTerminalRoute(
    viewModel: SysadminSessionViewModel,
    initialHost: String = "",
    savedProfiles: List<SshConnectionRequest> = emptyList(),
    navigation: SysadminNavigationCallbacks = SysadminNavigationCallbacks(),
    onRemediation: ((RemediationAction) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    SafeFeatureHost(
        featureId = SSH_TERMINAL_FEATURE_ID,
        engineState = state.engineState,
        onRetry = {
            if (state.sshHost.isNotBlank() && state.sshUsername.isNotBlank()) {
                viewModel.connectSsh(
                    SshConnectionRequest(host = state.sshHost, port = state.sshPort, username = state.sshUsername)
                )
            }
        },
        onRemediation = onRemediation,
        modifier = modifier
    ) {
        SshTerminalScreen(
            state = state,
            initialHost = initialHost,
            savedProfiles = savedProfiles,
            onConnect = viewModel::connectSsh,
            onRespondHostKey = viewModel::respondSshHostKey,
            onSendCommand = viewModel::sendSshCommand,
            onDisconnect = { viewModel.disconnectSsh(clearBuffer = false) },
            onBack = navigation.onBack
        )
    }
}

/** Hosted entry point for SNMP v1/v2c/v3 & MIB browser wrapped in [SafeFeatureHost]. */
@Composable
fun SnmpMibRoute(
    viewModel: SysadminSessionViewModel,
    initialHost: String = "",
    navigation: SysadminNavigationCallbacks = SysadminNavigationCallbacks(),
    onRemediation: ((RemediationAction) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    SafeFeatureHost(
        featureId = SNMP_MIB_FEATURE_ID,
        engineState = state.engineState,
        onRetry = {},
        onRemediation = onRemediation,
        modifier = modifier
    ) {
        SnmpMibScreen(
            state = state,
            initialHost = initialHost,
            onGet = viewModel::snmpGet,
            onWalk = viewModel::snmpWalk,
            onBack = navigation.onBack
        )
    }
}

/** Hosted entry point for LAN HTTP Wi-Fi file transfer wrapped in [SafeFeatureHost]. */
@Composable
fun WifiFileTransferRoute(
    viewModel: SysadminSessionViewModel,
    defaultSharedPath: String = "",
    navigation: SysadminNavigationCallbacks = SysadminNavigationCallbacks(),
    onRemediation: ((RemediationAction) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    SafeFeatureHost(
        featureId = WIFI_TRANSFER_FEATURE_ID,
        engineState = state.engineState,
        onRetry = {
            if (defaultSharedPath.isNotBlank()) viewModel.startLanTransfer(defaultSharedPath)
        },
        onRemediation = onRemediation,
        modifier = modifier
    ) {
        WifiFileTransferScreen(
            state = state,
            defaultSharedPath = defaultSharedPath,
            onStart = viewModel::startLanTransfer,
            onStop = viewModel::stopLanTransfer,
            onRotatePin = viewModel::rotateLanPin,
            onBack = navigation.onBack
        )
    }
}

/** Hosted entry point for PIN-locked Keystore Wi-Fi Vault wrapped in [SafeFeatureHost]. */
@Composable
fun WifiVaultRoute(
    viewModel: SysadminSessionViewModel,
    navigation: SysadminNavigationCallbacks = SysadminNavigationCallbacks(),
    onRemediation: ((RemediationAction) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    SafeFeatureHost(
        featureId = WIFI_VAULT_FEATURE_ID,
        engineState = state.engineState,
        onRetry = viewModel::refreshVaultStatus,
        onRemediation = onRemediation,
        modifier = modifier
    ) {
        WifiVaultScreen(
            state = state,
            onRefresh = viewModel::refreshVaultStatus,
            onSetupPin = viewModel::setupVault,
            onUnlock = viewModel::unlockVault,
            onLock = viewModel::lockVault,
            onSaveEntry = viewModel::saveVaultEntry,
            onDeleteEntry = viewModel::deleteVaultEntry,
            onRevealSecret = viewModel::revealVaultSecret,
            onBack = navigation.onBack
        )
    }
}

/** Hosted entry point for VLSM / PoE / RF calculators wrapped in [SafeFeatureHost]. */
@Composable
fun SysadminCalculatorsRoute(
    viewModel: SysadminUtilitiesViewModel,
    navigation: SysadminNavigationCallbacks = SysadminNavigationCallbacks(),
    onRemediation: ((RemediationAction) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    SafeFeatureHost(
        featureId = SYSADMIN_CALCULATORS_FEATURE_ID,
        engineState = state.engineState,
        onRetry = { viewModel.selectCalcTab(state.calcTab) },
        onRemediation = onRemediation,
        modifier = modifier
    ) {
        SysadminCalculatorsScreen(
            state = state,
            onSelectTab = viewModel::selectCalcTab,
            onComputeVlsm = viewModel::calculateVlsm,
            onComputePoe = viewModel::calculatePoe,
            onComputeRf = viewModel::calculateRf,
            onBack = navigation.onBack
        )
    }
}

/** Hosted entry point for offline Wi-Fi QR generator/parser wrapped in [SafeFeatureHost]. */
@Composable
fun WifiQrRoute(
    viewModel: SysadminUtilitiesViewModel,
    initialSsid: String = "",
    cameraPreview: (@Composable (Modifier) -> Unit)? = null,
    navigation: SysadminNavigationCallbacks = SysadminNavigationCallbacks(),
    onRemediation: ((RemediationAction) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    SafeFeatureHost(
        featureId = WIFI_QR_FEATURE_ID,
        engineState = state.engineState,
        onRetry = viewModel::clearWifiQr,
        onRemediation = onRemediation,
        modifier = modifier
    ) {
        WifiQrScreen(
            state = state,
            initialSsid = initialSsid,
            cameraPreview = cameraPreview,
            onEncode = viewModel::encodeWifiQr,
            onParse = viewModel::parseWifiQr,
            onClear = viewModel::clearWifiQr,
            onBack = navigation.onBack
        )
    }
}

/** Hosted entry point for offline Router default-credentials guide wrapped in [SafeFeatureHost]. */
@Composable
fun RouterGuideRoute(
    viewModel: SysadminUtilitiesViewModel,
    navigation: SysadminNavigationCallbacks = SysadminNavigationCallbacks(),
    onRemediation: ((RemediationAction) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    SafeFeatureHost(
        featureId = ROUTER_GUIDE_FEATURE_ID,
        engineState = state.engineState,
        onRetry = { viewModel.searchRouters(state.routerQuery) },
        onRemediation = onRemediation,
        modifier = modifier
    ) {
        RouterGuideScreen(
            state = state,
            onQueryChange = viewModel::searchRouters,
            onBack = navigation.onBack
        )
    }
}

/** Hosted entry point for PCAPdroid capture bridge wrapped in [SafeFeatureHost]. */
@Composable
fun PcapCaptureRoute(
    viewModel: SysadminUtilitiesViewModel,
    safDestinationLabel: String = "Documents/PingLynx",
    onInstallPcapDroid: () -> Unit = {},
    navigation: SysadminNavigationCallbacks = SysadminNavigationCallbacks(),
    onRemediation: ((RemediationAction) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    SafeFeatureHost(
        featureId = PCAP_CAPTURE_FEATURE_ID,
        engineState = state.engineState,
        onRetry = viewModel::refreshPcapStatus,
        onRemediation = onRemediation,
        modifier = modifier
    ) {
        PcapCaptureScreen(
            state = state,
            safDestinationLabel = safDestinationLabel,
            onRefresh = viewModel::refreshPcapStatus,
            onLaunchCapture = viewModel::launchPcapCapture,
            onInstallClick = onInstallPcapDroid,
            onBack = navigation.onBack
        )
    }
}
