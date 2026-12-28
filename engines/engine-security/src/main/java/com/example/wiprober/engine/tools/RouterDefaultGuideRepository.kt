package com.example.wiprober.engine.tools

import java.util.Locale

data class RouterDefaultEntry(
    val brand: String,
    val modelOrSeries: String,
    val defaultIp: String,
    val username: String,
    val passwordHint: String,
    val adminUrl: String,
    val resetTip: String,
    val regionTag: String = "GLOBAL"
)

/** Offline 55+ router default credentials & admin guide (BE/EU ISPs + Enterprise + Home). */
object RouterDefaultGuideRepository {
    val ENTRIES: List<RouterDefaultEntry> = listOf(
        // Belgium / EU ISPs
        RouterDefaultEntry("Proximus", "B-box 3 / 3V+", "192.168.1.1", "User", "Printed on back label", "http://192.168.1.1", "Hold Reset 15s", "BE"),
        RouterDefaultEntry("Proximus", "Internet Box (Wi-Fi 6)", "192.168.128.1", "MyProximus", "Managed via MyProximus app", "https://myproximus.be", "Reset pinhole 15s", "BE"),
        RouterDefaultEntry("VOO", "Netgear / Technicolor Modem", "192.168.0.1", "voo", "Label password (VOO)", "http://192.168.0.1", "Hold Reset 10s", "BE"),
        RouterDefaultEntry("Orange BE", "Siligence / Livebox", "192.168.1.1", "admin", "First 8 chars of Wi-Fi key", "http://192.168.1.1", "Hold Reset 10s", "BE"),
        RouterDefaultEntry("Telenet", "CH8568LG / Wi-Fi 6", "192.168.0.1", "Mijn Telenet", "Managed via Mijn Telenet", "https://www2.telenet.be", "Power cycle / reset", "BE"),
        RouterDefaultEntry("Scarlet", "O-box 3", "192.168.1.1", "User", "Printed on device sticker", "http://192.168.1.1", "Hold Reset 15s", "BE"),
        RouterDefaultEntry("EDPnet", "Fritz!Box 7530/7590", "192.168.178.1", "(blank)", "Device bottom sticker", "http://fritz.box", "Power cycle 10min reset", "BE"),
        RouterDefaultEntry("Free", "Freebox Pop / Delta / Ultra", "192.168.1.254", "freebox", "Set on mafreebox.freebox.fr", "http://mafreebox.freebox.fr", "Screen factory reset", "FR"),
        RouterDefaultEntry("SFR", "Box 7 / Box 8", "192.168.1.1", "admin", "Wi-Fi key on label", "http://192.168.1.1", "Hold Reset 10s", "FR"),
        RouterDefaultEntry("Bouygues", "Bbox Ultym / Must", "192.168.1.254", "(none)", "Set at first login", "https://mabbox.bytel.fr", "Hold Reset 10s", "FR"),
        RouterDefaultEntry("Swisscom", "Internet-Box 3 / 4", "192.168.1.1", "admin", "Set via My Swisscom", "http://192.168.1.1", "Paperclip Reset 10s", "CH"),
        // Ubiquiti / MikroTik / Enterprise
        RouterDefaultEntry("Ubiquiti", "UniFi Dream Machine / Cloud Gateway", "192.168.1.1", "root / ui-account", "Setup wizard password", "https://192.168.1.1", "Hold Reset 10s", "GLOBAL"),
        RouterDefaultEntry("Ubiquiti", "EdgeRouter X / Lite / 4", "192.168.1.1", "ubnt", "ubnt", "https://192.168.1.1", "Hold Reset 10s", "GLOBAL"),
        RouterDefaultEntry("Ubiquiti", "AirOS / NanoStation", "192.168.1.20", "ubnt", "ubnt", "https://192.168.1.20", "Hold Reset 10s", "GLOBAL"),
        RouterDefaultEntry("Ubiquiti", "UniFi AP (SSH)", "DHCP", "ubnt", "ubnt (or controller SSH)", "ssh://ubnt@<ip>", "Hold Reset 10s", "GLOBAL"),
        RouterDefaultEntry("MikroTik", "RouterBOARD / hEX / CCR", "192.168.88.1", "admin", "(blank) or sticker key", "http://192.168.88.1", "Hold Reset during boot", "GLOBAL"),
        RouterDefaultEntry("MikroTik", "cAP ax / hAP ax3", "192.168.88.1", "admin", "Printed on chassis label", "http://192.168.88.1", "Hold Reset 5s at boot", "GLOBAL"),
        RouterDefaultEntry("Cisco", "IOS / Catalyst WebUI", "192.168.1.1", "cisco", "cisco", "https://192.168.1.1", "Mode button 10s", "GLOBAL"),
        RouterDefaultEntry("Cisco", "RV340 / RV160 VPN", "192.168.1.1", "cisco", "cisco", "https://192.168.1.1", "Reset 10s", "GLOBAL"),
        RouterDefaultEntry("Cisco", "Meraki Local Status", "10.128.128.128", "serial number", "(blank) or dashboard creds", "http://setup.meraki.com", "Reset 15s", "GLOBAL"),
        RouterDefaultEntry("Aruba", "Instant On AP", "DHCP", "admin", "Set in Instant On portal", "https://portal.arubainstanton.com", "Reset 10s", "GLOBAL"),
        RouterDefaultEntry("Aruba", "Instant IAP", "192.168.1.1", "admin", "admin (or serial)", "https://instant.arubanetworks.com", "Reset 10s", "GLOBAL"),
        RouterDefaultEntry("Ruckus", "Unleashed / ZoneFlex", "192.168.0.1", "super", "sp-admin", "https://unleashed.ruckuswireless.com", "Reset 10s", "GLOBAL"),
        RouterDefaultEntry("Fortinet", "FortiGate", "192.168.1.99", "admin", "(blank)", "https://192.168.1.99", "CLI exec factoryreset", "GLOBAL"),
        RouterDefaultEntry("pfSense", "CE / Plus", "192.168.1.1", "admin", "pfsense", "https://192.168.1.1", "Console option 4", "GLOBAL"),
        RouterDefaultEntry("OPNsense", "Firewall", "192.168.1.1", "root", "opnsense", "https://192.168.1.1", "Console option 4", "GLOBAL"),
        RouterDefaultEntry("Juniper", "SRX / EX", "192.168.1.1", "root", "(blank)", "https://192.168.1.1", "Config reset pinhole", "GLOBAL"),
        RouterDefaultEntry("SonicWall", "TZ / NSa", "192.168.168.168", "admin", "password", "https://192.168.168.168", "SafeMode reset", "GLOBAL"),
        RouterDefaultEntry("WatchGuard", "Firebox", "10.0.1.1", "admin", "readwrite", "https://10.0.1.1:8080", "Hold reset at boot", "GLOBAL"),
        RouterDefaultEntry("DrayTek", "Vigor 2865 / 2927", "192.168.1.1", "admin", "admin", "https://192.168.1.1", "Reset 5s", "GLOBAL"),
        // Consumer / Prosumer / Mesh / Industrial
        RouterDefaultEntry("TP-Link", "Archer / TL-WR", "192.168.0.1", "admin", "admin (or create on setup)", "http://tplinkwifi.net", "Reset 10s", "GLOBAL"),
        RouterDefaultEntry("TP-Link", "Omada EAP / ER605", "192.168.0.1", "admin", "admin", "http://192.168.0.1", "Reset 8s", "GLOBAL"),
        RouterDefaultEntry("TP-Link", "Deco Mesh", "192.168.68.1", "TP-Link ID", "Deco app managed", "http://tplinkdeco.net", "Reset pinhole 1s", "GLOBAL"),
        RouterDefaultEntry("AVM Fritz!Box", "7590 / 7530 / 6690", "192.168.178.1", "(blank / fritz*)", "Bottom label password", "http://fritz.box", "Recovery tool / menu", "EU"),
        RouterDefaultEntry("Netgear", "Nighthawk / R7000", "192.168.1.1", "admin", "password", "http://routerlogin.net", "Reset 10s", "GLOBAL"),
        RouterDefaultEntry("Netgear", "Orbi Mesh", "192.168.1.1", "admin", "password", "http://orbilogin.net", "Reset 10s", "GLOBAL"),
        RouterDefaultEntry("Asus", "RT-AX / ZenWiFi", "192.168.50.1", "admin", "admin (or setup wizard)", "http://router.asus.com", "Reset 5s", "GLOBAL"),
        RouterDefaultEntry("Synology", "RT6600ax / RT2600ac", "192.168.1.1", "admin", "Set during SRM wizard", "http://router.synology.com", "Reset 10s", "GLOBAL"),
        RouterDefaultEntry("Linksys", "Velop / EA Series", "192.168.1.1", "admin", "admin (or recovery key)", "http://linksyssmartwifi.com", "Reset 10s", "GLOBAL"),
        RouterDefaultEntry("D-Link", "DIR / COVR", "192.168.0.1", "admin", "(blank) or label", "http://dlinkrouter.local", "Reset 10s", "GLOBAL"),
        RouterDefaultEntry("Zyxel", "VMG / DX3301 / Nebula", "192.168.1.1", "admin", "1234 or label", "http://192.168.1.1", "Reset 10s", "GLOBAL"),
        RouterDefaultEntry("Huawei", "AX3 / B535 / OptiXstar", "192.168.3.1", "admin", "Set on setup / sticker", "http://192.168.3.1", "Reset 3s", "GLOBAL"),
        RouterDefaultEntry("Xiaomi", "AX3000 / Mi Router", "192.168.31.1", "admin", "Set on first setup", "http://miwifi.com", "Reset 5s", "GLOBAL"),
        RouterDefaultEntry("GL.iNet", "Beryl / Slate / Flint", "192.168.8.1", "root", "Set on first login", "http://192.168.8.1", "Hold Reset 10s", "GLOBAL"),
        RouterDefaultEntry("Starlink", "Gen 2 / Gen 3 Router", "192.168.1.1", "app", "Starlink app managed", "http://192.168.100.1", "Power cycle 6x rapidly", "GLOBAL"),
        RouterDefaultEntry("Teltonika", "RUT240 / RUTX11 / RUTX50", "192.168.1.1", "admin", "admin01 or label", "https://192.168.1.1", "Hold Reset 12s", "GLOBAL"),
        RouterDefaultEntry("Peplink", "Balance / MAX BR1", "192.168.50.1", "admin", "admin", "https://192.168.50.1", "Reset 10s", "GLOBAL"),
        RouterDefaultEntry("Cradlepoint", "IBR900 / E300", "192.168.0.1", "admin", "Last 8 of MAC", "https://192.168.0.1", "Reset 10s", "GLOBAL"),
        RouterDefaultEntry("Cambium", "cnPilot / XV2-2", "192.168.0.1", "admin", "admin", "https://192.168.0.1", "Reset 10s", "GLOBAL"),
        RouterDefaultEntry("EnGenius", "EAP / EWS", "192.168.1.1", "admin", "admin", "https://192.168.1.1", "Reset 10s", "GLOBAL"),
        RouterDefaultEntry("QNAP", "QHora-301W", "192.168.100.1", "admin", "Cloud key / MAC", "https://192.168.100.1", "Reset 10s", "GLOBAL"),
        RouterDefaultEntry("Grandstream", "GWN7660 / GWN7002", "192.168.80.1", "admin", "Printed on label", "https://192.168.80.1", "Reset 7s", "GLOBAL"),
        RouterDefaultEntry("Eero", "eero Pro 6 / Max 7", "192.168.4.1", "eero app", "App-only management", "https://eero.com", "Hold Reset 15s", "GLOBAL"),
        RouterDefaultEntry("Google Nest", "Nest WiFi Pro", "192.168.86.1", "Google Home", "App-only management", "http://192.168.86.1/api/v1/status", "Reset button 10s", "GLOBAL"),
        RouterDefaultEntry("OpenWrt", "Generic OpenWrt", "192.168.1.1", "root", "(blank)", "http://192.168.1.1", "Failsafe / firstboot", "GLOBAL")
    )

    fun search(query: String, regionTag: String? = null): List<RouterDefaultEntry> {
        val q = query.trim().lowercase(Locale.ROOT)
        return ENTRIES.filter { e ->
            (regionTag == null || e.regionTag.equals(regionTag, true)) &&
                (q.isEmpty() || e.brand.lowercase(Locale.ROOT).contains(q) ||
                    e.modelOrSeries.lowercase(Locale.ROOT).contains(q) || e.defaultIp.contains(q))
        }
    }
}
