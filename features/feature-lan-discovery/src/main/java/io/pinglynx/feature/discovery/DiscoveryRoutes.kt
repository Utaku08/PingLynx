package io.pinglynx.feature.discovery

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.engine.RemediationAction
import com.example.wiprober.core.ui.SafeFeatureHost

const val LAN_DISCOVERY_FEATURE_ID = "feature-lan-discovery"
const val TOPOLOGY_FEATURE_ID = "feature-lan-discovery-topology"
const val NETWORK_GUARD_FEATURE_ID = "feature-lan-discovery-guard"
const val PORT_SCANNER_FEATURE_ID = "feature-lan-discovery-port-scanner"
const val UPNP_MDNS_FEATURE_ID = "feature-lan-discovery-upnp-mdns"
const val NETBIOS_LLMNR_FEATURE_ID = "feature-lan-discovery-netbios-llmnr"
const val IP_GEO_FEATURE_ID = "feature-lan-discovery-ip-geo"
const val MAC_OUI_FEATURE_ID = "feature-lan-discovery-mac-oui"
const val WOL_FEATURE_ID = "feature-lan-discovery-wol"

/** Hosted entry point for `/24` LAN Discovery wrapped in [SafeFeatureHost]. */
@Composable
fun LanDiscoveryRoute(
    viewModel: DiscoveryViewModel,
    navigation: DiscoveryNavigationCallbacks = DiscoveryNavigationCallbacks(),
    onOpenPortScanner: (ip: String) -> Unit = {},
    onOpenWol: (mac: String) -> Unit = {},
    onOpenSsh: (ip: String) -> Unit = {},
    onOpenSnmp: (ip: String) -> Unit = {},
    onOpenMacOui: (mac: String) -> Unit = {},
    onRemediation: ((RemediationAction) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    SafeFeatureHost(LAN_DISCOVERY_FEATURE_ID, state.engineState, onRetry = { viewModel.startScan(state.cidr) }, onRemediation = onRemediation, modifier = modifier) {
        LanDiscoveryScreen(
            state = state, onCidrChange = viewModel::updateCidr, onSearchChange = viewModel::updateSearch,
            onSelectCategory = viewModel::selectCategory, onSelectTag = viewModel::selectTag,
            onStartScan = { viewModel.startScan(state.cidr) }, onStopScan = viewModel::stopScan,
            onSelectHost = viewModel::selectHost, onOpenPing = navigation.onOpenPing,
            onOpenTraceroute = navigation.onOpenTraceroute, onOpenPortScanner = onOpenPortScanner,
            onOpenWol = onOpenWol, onOpenSsh = onOpenSsh, onOpenSnmp = onOpenSnmp, onOpenMacOui = onOpenMacOui
        )
    }
}

/** Hosted entry point for 2D Radial / 3D Orbit Topology Canvas wrapped in [SafeFeatureHost]. */
@Composable
fun TopologyRoute(
    viewModel: DiscoveryViewModel,
    navigation: DiscoveryNavigationCallbacks = DiscoveryNavigationCallbacks(),
    onSelectHost: (DiscoveredHostDto) -> Unit = { viewModel.selectHost(it) },
    onRemediation: ((RemediationAction) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    SafeFeatureHost(TOPOLOGY_FEATURE_ID, state.engineState, onRetry = { viewModel.startScan(state.cidr) }, onRemediation = onRemediation, modifier = modifier) {
        TopologyCanvasScreen(
            nodes = state.topologyNodes, mode = state.topologyMode, selectedIp = state.selectedHost?.ip,
            onModeChange = viewModel::setTopologyMode, onSelectHost = onSelectHost, onBack = navigation.onBack
        )
    }
}

/** Hosted entry point for Network Guard wrapped in [SafeFeatureHost]. */
@Composable
fun NetworkGuardRoute(
    viewModel: DiscoveryViewModel,
    navigation: DiscoveryNavigationCallbacks = DiscoveryNavigationCallbacks(),
    onInspectIp: (ip: String) -> Unit = {},
    onRemediation: ((RemediationAction) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val guardState by viewModel.guardState.collectAsStateWithLifecycle()
    SafeFeatureHost(NETWORK_GUARD_FEATURE_ID, guardState.engineState, onRetry = viewModel::refreshGuard, onRemediation = onRemediation, modifier = modifier) {
        NetworkGuardScreen(
            state = guardState, onRefresh = viewModel::refreshGuard, onSetTrust = viewModel::setDeviceTrust,
            onSetWatched = viewModel::setDeviceWatched, onRenameDevice = viewModel::renameDevice,
            onSetSchedule = viewModel::setGuardSchedule, onInspectIp = onInspectIp,
            onRemediation = onRemediation, onBack = navigation.onBack
        )
    }
}

/** Hosted entry point for 3-state TCP Port Scanner wrapped in [SafeFeatureHost]. */
@Composable
fun PortScannerRoute(
    viewModel: DiscoveryToolsViewModel,
    initialIp: String = "",
    navigation: DiscoveryNavigationCallbacks = DiscoveryNavigationCallbacks(),
    onRemediation: ((RemediationAction) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val engineState = if (state.isPortScanning) EngineState.Running else EngineState.Idle
    SafeFeatureHost(
        PORT_SCANNER_FEATURE_ID, engineState,
        onRetry = { state.portScanTarget.ifBlank { initialIp }.takeIf { it.isNotBlank() }?.let(viewModel::startPortScan) },
        onRemediation = onRemediation, modifier = modifier
    ) {
        PortScannerToolScreen(state, initialIp, viewModel::startPortScan, viewModel::stopPortScan, navigation.onBack)
    }
}

/** Hosted entry point for UPnP / mDNS discovery wrapped in [SafeFeatureHost]. */
@Composable
fun UpnpMdnsRoute(
    viewModel: DiscoveryToolsViewModel,
    navigation: DiscoveryNavigationCallbacks = DiscoveryNavigationCallbacks(),
    onRemediation: ((RemediationAction) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val engineState = if (state.isUpnpScanning) EngineState.Running else EngineState.Idle
    SafeFeatureHost(UPNP_MDNS_FEATURE_ID, engineState, onRetry = { viewModel.startUpnpMdns() }, onRemediation = onRemediation, modifier = modifier) {
        UpnpMdnsToolScreen(state, viewModel::startUpnpMdns, viewModel::stopUpnpMdns, navigation.onBack)
    }
}

/** Hosted entry point for NetBIOS / LLMNR discovery wrapped in [SafeFeatureHost]. */
@Composable
fun NetbiosLlmnrRoute(
    viewModel: DiscoveryToolsViewModel,
    defaultCidr: String = "192.168.1.0/24",
    navigation: DiscoveryNavigationCallbacks = DiscoveryNavigationCallbacks(),
    onRemediation: ((RemediationAction) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val engineState = if (state.isNetbiosScanning) EngineState.Running else EngineState.Idle
    SafeFeatureHost(NETBIOS_LLMNR_FEATURE_ID, engineState, onRetry = { viewModel.startNetbiosLlmnr(defaultCidr) }, onRemediation = onRemediation, modifier = modifier) {
        NetbiosLlmnrToolScreen(state, defaultCidr, viewModel::startNetbiosLlmnr, viewModel::stopNetbiosLlmnr, navigation.onBack)
    }
}

/** Hosted entry point for opt-in IP Geolocation & RDAP lookup wrapped in [SafeFeatureHost]. */
@Composable
fun IpGeoRoute(
    viewModel: DiscoveryToolsViewModel,
    initialQuery: String = "",
    navigation: DiscoveryNavigationCallbacks = DiscoveryNavigationCallbacks(),
    onRemediation: ((RemediationAction) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val engineState = if (state.isIpGeoLoading) EngineState.Running else EngineState.Idle
    SafeFeatureHost(IP_GEO_FEATURE_ID, engineState, onRetry = { viewModel.lookupIpGeo(state.ipGeoQuery, state.ipGeoOptIn) }, onRemediation = onRemediation, modifier = modifier) {
        IpGeoToolScreen(state, initialQuery, viewModel::updateIpGeoQuery, viewModel::setIpGeoOptIn, { viewModel.lookupIpGeo() }, navigation.onBack)
    }
}

/** Hosted entry point for offline MAC / OUI lookup wrapped in [SafeFeatureHost]. */
@Composable
fun MacOuiRoute(
    viewModel: DiscoveryToolsViewModel,
    initialMac: String = "",
    navigation: DiscoveryNavigationCallbacks = DiscoveryNavigationCallbacks(),
    onRemediation: ((RemediationAction) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val engineState = if (state.isOuiLoading) EngineState.Running else EngineState.Idle
    SafeFeatureHost(MAC_OUI_FEATURE_ID, engineState, onRetry = { viewModel.lookupMacOui(state.ouiQuery) }, onRemediation = onRemediation, modifier = modifier) {
        MacOuiToolScreen(state, initialMac, viewModel::updateOuiQuery, { viewModel.lookupMacOui() }, navigation.onBack)
    }
}

/** Hosted entry point for Wake-on-LAN wrapped in [SafeFeatureHost]. */
@Composable
fun WolRoute(
    viewModel: DiscoveryToolsViewModel,
    knownHosts: List<DiscoveredHostDto> = emptyList(),
    initialMac: String = "",
    navigation: DiscoveryNavigationCallbacks = DiscoveryNavigationCallbacks(),
    onRemediation: ((RemediationAction) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val engineState = if (state.isWolSending) EngineState.Running else EngineState.Idle
    SafeFeatureHost(WOL_FEATURE_ID, engineState, onRetry = { viewModel.sendWakeOnLan() }, onRemediation = onRemediation, modifier = modifier) {
        WolToolScreen(state, knownHosts, initialMac, viewModel::updateWolTarget, { viewModel.sendWakeOnLan() }, navigation.onBack)
    }
}
