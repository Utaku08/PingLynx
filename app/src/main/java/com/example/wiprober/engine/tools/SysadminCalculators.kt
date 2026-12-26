package com.example.wiprober.engine.tools

import com.example.wiprober.engine.predictive.ApCatalog
import com.example.wiprober.engine.predictive.ApProfile
import com.example.wiprober.engine.predictive.PlacedAp
import com.example.wiprober.engine.predictive.PoeStandard
import java.math.BigInteger
import java.math.RoundingMode
import java.net.Inet6Address
import java.net.InetAddress
import kotlin.math.ceil
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToLong
import kotlin.math.sqrt

// ── 1. VLSM IPv4 / IPv6 Subnetter (descending, zero overlap) ────────────────

data class Ipv4SubnetRequest(val name: String, val hostsRequired: Int) {
    init { require(name.isNotBlank()) { "Subnet name must not be blank" }; require(hostsRequired >= 1) { "hostsRequired must be >= 1" } }
}

data class Ipv4SubnetAllocation(
    val name: String, val network: String, val prefix: Int, val cidr: String,
    val subnetMask: String, val wildcardMask: String, val firstHost: String, val lastHost: String,
    val broadcast: String, val totalAddresses: Long, val usableHosts: Long,
    val requestedHosts: Int, val wastedHosts: Long
)

data class Ipv4VlsmResult(
    val baseCidr: String, val baseNetwork: String, val baseBroadcast: String,
    val allocations: List<Ipv4SubnetAllocation>, val freeBlocks: List<String>, val utilizationPct: Double
)

data class Ipv6SubnetRequest(val name: String, val targetPrefix: Int) {
    init { require(name.isNotBlank()) { "Subnet name must not be blank" }; require(targetPrefix in 1..128) { "targetPrefix must be in 1..128" } }
    companion object {
        fun forSubnetCount(name: String, countOf64s: Int): Ipv6SubnetRequest {
            require(countOf64s >= 1) { "countOf64s must be >= 1" }
            val extraBits = ceil(ln(countOf64s.toDouble()) / ln(2.0)).toInt()
            return Ipv6SubnetRequest(name, (64 - extraBits).coerceIn(1, 64))
        }
    }
}

data class Ipv6SubnetAllocation(
    val name: String, val network: String, val prefix: Int, val cidr: String,
    val firstAddress: String, val lastAddress: String, val addressCount: BigInteger
)

data class Ipv6VlsmResult(
    val baseCidr: String, val baseNetwork: String, val allocations: List<Ipv6SubnetAllocation>,
    val freeBlocks: List<String>, val utilizationPct: Double
)

object VlsmCalculator {
    private const val IPV4_MAX = 0xFFFF_FFFFL
    private val IPV6_MAX = BigInteger.ONE.shiftLeft(128).subtract(BigInteger.ONE)

    fun allocateIpv4(
        baseCidr: String,
        requests: List<Ipv4SubnetRequest>,
        allowRfc3021P2p: Boolean = false
    ): Result<Ipv4VlsmResult> = runCatching {
        val (rawBase, basePrefix) = parseIpv4Cidr(baseCidr)
        val baseNetwork = rawBase and ipv4Mask(basePrefix)
        val baseSize = 1L shl (32 - basePrefix)
        val baseBroadcast = baseNetwork + baseSize - 1L

        val indexed = requests.mapIndexed { idx, req ->
            val prefix = requiredIpv4Prefix(req.hostsRequired, allowRfc3021P2p)
            require(prefix >= basePrefix) { "Subnet '${req.name}' requires /$prefix which exceeds base /$basePrefix" }
            Triple(idx, req, prefix)
        }.sortedWith(compareBy<Triple<Int, Ipv4SubnetRequest, Int>> { it.third }.thenBy { it.first })

        var cursor = baseNetwork
        var allocatedTotal = 0L
        val allocations = ArrayList<Ipv4SubnetAllocation>(indexed.size)
        val ranges = ArrayList<LongRange>(indexed.size)

        for ((_, req, prefix) in indexed) {
            val blockSize = 1L shl (32 - prefix)
            val aligned = alignUpIpv4(cursor, blockSize)
            val end = aligned + blockSize - 1L
            require(end <= baseBroadcast) { "Insufficient space in ${formatIpv4(baseNetwork)}/$basePrefix for '${req.name}' (/$prefix)" }
            val mask = ipv4Mask(prefix)
            val (firstHost, lastHost, usable) = when (prefix) {
                32 -> Triple(aligned, aligned, 1L)
                31 -> Triple(aligned, end, 2L)
                else -> Triple(aligned + 1L, end - 1L, blockSize - 2L)
            }
            allocations += Ipv4SubnetAllocation(
                req.name.trim(), formatIpv4(aligned), prefix, "${formatIpv4(aligned)}/$prefix",
                formatIpv4(mask), formatIpv4(mask xor IPV4_MAX), formatIpv4(firstHost), formatIpv4(lastHost),
                formatIpv4(end), blockSize, usable, req.hostsRequired, (usable - req.hostsRequired.toLong()).coerceAtLeast(0L)
            )
            ranges += aligned..end; allocatedTotal += blockSize; cursor = end + 1L
        }

        for (i in 0 until ranges.size - 1) check(ranges[i].last < ranges[i + 1].first) { "VLSM IPv4 overlap invariant violated" }
        val freeBlocks = ArrayList<String>()
        var freeStart = baseNetwork
        for (r in ranges) {
            if (freeStart < r.first) freeBlocks += decomposeIpv4Range(freeStart, r.first - 1L)
            freeStart = r.last + 1L
        }
        if (freeStart <= baseBroadcast) freeBlocks += decomposeIpv4Range(freeStart, baseBroadcast)
        val util = if (baseSize > 0L) (allocatedTotal.toDouble() / baseSize.toDouble()) * 100.0 else 0.0
        Ipv4VlsmResult("${formatIpv4(baseNetwork)}/$basePrefix", formatIpv4(baseNetwork), formatIpv4(baseBroadcast), allocations, freeBlocks, util)
    }

    fun allocateIpv6(baseCidr: String, requests: List<Ipv6SubnetRequest>): Result<Ipv6VlsmResult> = runCatching {
        val (rawBase, basePrefix) = parseIpv6Cidr(baseCidr)
        val baseSize = BigInteger.ONE.shiftLeft(128 - basePrefix)
        val baseNetwork = rawBase.and(IPV6_MAX.subtract(baseSize.subtract(BigInteger.ONE)))
        val baseEnd = baseNetwork.add(baseSize).subtract(BigInteger.ONE)

        val indexed = requests.mapIndexed { idx, req ->
            require(req.targetPrefix >= basePrefix) { "Subnet '${req.name}' requires /${req.targetPrefix} which exceeds base /$basePrefix" }
            idx to req
        }.sortedWith(compareBy<Pair<Int, Ipv6SubnetRequest>> { it.second.targetPrefix }.thenBy { it.first })

        var cursor = baseNetwork
        var allocatedTotal = BigInteger.ZERO
        val allocations = ArrayList<Ipv6SubnetAllocation>(indexed.size)
        val ranges = ArrayList<Pair<BigInteger, BigInteger>>(indexed.size)

        for ((_, req) in indexed) {
            val blockSize = BigInteger.ONE.shiftLeft(128 - req.targetPrefix)
            val aligned = alignUpBig(cursor, blockSize)
            val end = aligned.add(blockSize).subtract(BigInteger.ONE)
            require(end <= baseEnd) { "Insufficient space in ${formatIpv6(baseNetwork)}/$basePrefix for '${req.name}' (/${req.targetPrefix})" }
            val netStr = formatIpv6(aligned)
            allocations += Ipv6SubnetAllocation(req.name.trim(), netStr, req.targetPrefix, "$netStr/${req.targetPrefix}", netStr, formatIpv6(end), blockSize)
            ranges += aligned to end; allocatedTotal = allocatedTotal.add(blockSize); cursor = end.add(BigInteger.ONE)
        }

        for (i in 0 until ranges.size - 1) check(ranges[i].second < ranges[i + 1].first) { "VLSM IPv6 overlap invariant violated" }
        val freeBlocks = ArrayList<String>()
        var freeStart = baseNetwork
        for ((s, e) in ranges) {
            if (freeStart < s) freeBlocks += decomposeIpv6Range(freeStart, s.subtract(BigInteger.ONE))
            freeStart = e.add(BigInteger.ONE)
        }
        if (freeStart <= baseEnd) freeBlocks += decomposeIpv6Range(freeStart, baseEnd)
        val util = if (baseSize.signum() > 0) allocatedTotal.toBigDecimal().divide(baseSize.toBigDecimal(), 6, RoundingMode.HALF_UP).toDouble() * 100.0 else 0.0
        Ipv6VlsmResult("${formatIpv6(baseNetwork)}/$basePrefix", formatIpv6(baseNetwork), allocations, freeBlocks, util)
    }

    private fun requiredIpv4Prefix(hosts: Int, allowRfc3021: Boolean): Int {
        if (hosts == 1) return 32
        if (allowRfc3021 && hosts == 2) return 31
        val needed = hosts.toLong() + 2L
        var bits = 0
        while ((1L shl bits) < needed) bits++
        return (32 - bits).coerceIn(0, 32)
    }

    private fun parseIpv4Cidr(cidr: String): Pair<Long, Int> {
        val parts = cidr.trim().split('/')
        require(parts.size == 2) { "Invalid IPv4 CIDR: $cidr" }
        val prefix = parts[1].toIntOrNull() ?: throw IllegalArgumentException("Invalid IPv4 prefix: ${parts[1]}")
        require(prefix in 0..32) { "IPv4 prefix must be in 0..32" }
        val octets = parts[0].split('.')
        require(octets.size == 4) { "Invalid IPv4 address: ${parts[0]}" }
        var value = 0L
        for (o in octets) {
            val n = o.toIntOrNull() ?: throw IllegalArgumentException("Invalid IPv4 octet: $o")
            require(n in 0..255) { "IPv4 octet out of range: $n" }
            value = (value shl 8) or n.toLong()
        }
        return value to prefix
    }

    private fun parseIpv6Cidr(cidr: String): Pair<BigInteger, Int> {
        val parts = cidr.trim().split('/')
        require(parts.size == 2) { "Invalid IPv6 CIDR: $cidr" }
        val prefix = parts[1].toIntOrNull() ?: throw IllegalArgumentException("Invalid IPv6 prefix: ${parts[1]}")
        require(prefix in 0..128) { "IPv6 prefix must be in 0..128" }
        require(':' in parts[0]) { "Not an IPv6 address: ${parts[0]}" }
        val addr = InetAddress.getByName(parts[0])
        require(addr is Inet6Address) { "Not an IPv6 address: ${parts[0]}" }
        return BigInteger(1, addr.address) to prefix
    }

    private fun ipv4Mask(prefix: Int): Long = if (prefix == 0) 0L else (IPV4_MAX shl (32 - prefix)) and IPV4_MAX
    private fun alignUpIpv4(value: Long, blockSize: Long): Long = ((value + blockSize - 1L) / blockSize) * blockSize
    private fun alignUpBig(value: BigInteger, blockSize: BigInteger): BigInteger {
        val rem = value.remainder(blockSize)
        return if (rem.signum() == 0) value else value.add(blockSize.subtract(rem))
    }

    private fun decomposeIpv4Range(start: Long, end: Long): List<String> {
        val out = ArrayList<String>(); var cur = start
        while (cur <= end) {
            var maxBlock = if (cur == 0L) (1L shl 32) else java.lang.Long.lowestOneBit(cur)
            val remaining = end - cur + 1L
            while (maxBlock > remaining) maxBlock = maxBlock ushr 1
            out += "${formatIpv4(cur)}/${32 - java.lang.Long.numberOfTrailingZeros(maxBlock)}"
            cur += maxBlock
        }
        return out
    }

    private fun decomposeIpv6Range(start: BigInteger, end: BigInteger): List<String> {
        val out = ArrayList<String>(); var cur = start
        while (cur <= end) {
            val maxAlign = if (cur.signum() == 0) 128 else cur.lowestSetBit.coerceAtMost(128)
            val remaining = end.subtract(cur).add(BigInteger.ONE)
            var bits = maxAlign
            while (bits > 0 && BigInteger.ONE.shiftLeft(bits) > remaining) bits--
            out += "${formatIpv6(cur)}/${128 - bits}"
            cur = cur.add(BigInteger.ONE.shiftLeft(bits))
        }
        return out
    }

    private fun formatIpv4(v: Long): String = "${(v ushr 24) and 0xFF}.${(v ushr 16) and 0xFF}.${(v ushr 8) and 0xFF}.${v and 0xFF}"

    private fun formatIpv6(v: BigInteger): String {
        val raw = v.toByteArray(); val fixed = ByteArray(16)
        val copyLen = minOf(raw.size, 16)
        System.arraycopy(raw, raw.size - copyLen, fixed, 16 - copyLen, copyLen)
        val groups = IntArray(8) { i -> ((fixed[i * 2].toInt() and 0xFF) shl 8) or (fixed[i * 2 + 1].toInt() and 0xFF) }
        var bestStart = -1; var bestLen = 0; var curStart = -1; var curLen = 0
        for (i in 0..7) {
            if (groups[i] == 0) {
                if (curStart < 0) { curStart = i; curLen = 1 } else curLen++
                if (curLen > bestLen) { bestStart = curStart; bestLen = curLen }
            } else { curStart = -1; curLen = 0 }
        }
        if (bestLen < 2) return groups.joinToString(":") { it.toString(16) }
        val left = (0 until bestStart).joinToString(":") { groups[it].toString(16) }
        val right = ((bestStart + bestLen)..7).joinToString(":") { groups[it].toString(16) }
        return "$left::$right"
    }
}

// ── 2. PoE Budget Planner (wired to ApCatalog / Sim BOM) ────────────────────

data class PoeSwitchSpec(val modelLabel: String, val poePorts: Int, val totalBudgetWatts: Float, val maxStandard: PoeStandard)
data class PoeBomLine(
    val profileId: String, val modelName: String, val vendor: String, val quantity: Int,
    val poeStandard: PoeStandard, val unitMaxWatts: Float, val lineMaxWatts: Float, val standardCeilingWatts: Float
)
data class SwitchRecommendation(val spec: PoeSwitchSpec, val switchCount: Int, val totalCapacityWatts: Float, val loadPercent: Float)
data class PoeBudgetPlan(
    val lines: List<PoeBomLine>, val totalPorts: Int, val portsByStandard: Map<PoeStandard, Int>,
    val totalDrawWatts: Float, val headroomPercent: Float, val headroomWatts: Float,
    val requiredBudgetWatts: Float, val highestStandard: PoeStandard?,
    val recommendedSwitch: SwitchRecommendation?, val warnings: List<String>
)

object PoeBudgetPlanner {
    val DEFAULT_SWITCHES: List<PoeSwitchSpec> = listOf(
        PoeSwitchSpec("8-Port PoE+ (60W)", 8, 60f, PoeStandard.POE_PLUS_802_3AT),
        PoeSwitchSpec("8-Port PoE+ (120W)", 8, 120f, PoeStandard.POE_PLUS_802_3AT),
        PoeSwitchSpec("16-Port PoE+ (180W)", 16, 180f, PoeStandard.POE_PLUS_802_3AT),
        PoeSwitchSpec("24-Port PoE+ (250W)", 24, 250f, PoeStandard.POE_PLUS_802_3AT),
        PoeSwitchSpec("24-Port PoE++ (400W)", 24, 400f, PoeStandard.POE_PLUS_PLUS_802_3BT),
        PoeSwitchSpec("48-Port PoE++ (720W)", 48, 720f, PoeStandard.POE_PLUS_PLUS_802_3BT)
    )

    fun fromPlacedAps(placedAps: List<PlacedAp>, headroomPercent: Float = 20f, switchSpecs: List<PoeSwitchSpec> = DEFAULT_SWITCHES): PoeBudgetPlan {
        val grouped = placedAps.filter { it.enabled }.groupBy { it.profile.id }
        return plan(grouped.values.map { it.first().profile to it.size }, headroomPercent, switchSpecs)
    }

    fun fromCatalogQuantities(catalog: ApCatalog, quantities: Map<String, Int>, headroomPercent: Float = 20f, switchSpecs: List<PoeSwitchSpec> = DEFAULT_SWITCHES): PoeBudgetPlan =
        plan(quantities.mapNotNull { (id, qty) -> if (qty <= 0) null else catalog.findById(id)?.let { it to qty } }, headroomPercent, switchSpecs)

    fun plan(profilesWithQty: List<Pair<ApProfile, Int>>, headroomPercent: Float = 20f, switchSpecs: List<PoeSwitchSpec> = DEFAULT_SWITCHES): PoeBudgetPlan {
        require(headroomPercent.isFinite() && headroomPercent in 0f..100f) { "headroomPercent must be finite and in 0..100" }
        val lines = ArrayList<PoeBomLine>(); val portsByStd = linkedMapOf<PoeStandard, Int>(); val warnings = ArrayList<String>()
        var totalPorts = 0; var totalDraw = 0f; var highestStd: PoeStandard? = null

        for ((profile, qty) in profilesWithQty) {
            if (qty <= 0) continue
            val lineWatts = profile.maxPoeWatts * qty
            lines += PoeBomLine(profile.id, profile.name, profile.vendor, qty, profile.poeStandard, profile.maxPoeWatts, lineWatts, profile.poeStandard.maxPortWatts * qty)
            totalPorts += qty; totalDraw += lineWatts
            portsByStd[profile.poeStandard] = (portsByStd[profile.poeStandard] ?: 0) + qty
            if (highestStd == null || profile.poeStandard.ordinal > highestStd.ordinal) highestStd = profile.poeStandard
            if (profile.maxPoeWatts > profile.poeStandard.maxPortWatts) warnings += "${profile.name}: ${profile.maxPoeWatts}W dépasse ${profile.poeStandard.label} (${profile.poeStandard.maxPortWatts}W/port)"
            if (profile.poeStandard == PoeStandard.POE_PLUS_PLUS_802_3BT) warnings += "${profile.name}: requiert un switch compatible 802.3bt (PoE++)"
        }

        val headroomWatts = totalDraw * (headroomPercent / 100f)
        val requiredBudget = totalDraw + headroomWatts
        val recommendation = if (totalPorts > 0 && highestStd != null && switchSpecs.isNotEmpty()) {
            switchSpecs.filter { it.maxStandard.ordinal >= highestStd.ordinal && it.poePorts > 0 && it.totalBudgetWatts > 0f }
                .map { spec ->
                    val count = maxOf(1, ceil(totalPorts.toDouble() / spec.poePorts).toInt(), ceil(requiredBudget.toDouble() / spec.totalBudgetWatts).toInt())
                    val capacity = count * spec.totalBudgetWatts
                    SwitchRecommendation(spec, count, capacity, (totalDraw / capacity) * 100f)
                }.minWithOrNull(compareBy<SwitchRecommendation> { it.switchCount }.thenBy { it.totalCapacityWatts })
        } else null
        if (totalPorts > 0 && recommendation == null) warnings += "Aucun switch compatible trouvé pour ${highestStd?.label ?: "PoE"} (${requiredBudget}W requis)"
        return PoeBudgetPlan(lines.sortedBy { it.modelName }, totalPorts, portsByStd, totalDraw, headroomPercent, headroomWatts, requiredBudget, highestStd, recommendation, warnings)
    }
}

// ── 3. RF Link Budget Calculator (dBm<->mW, FSPL, 1st Fresnel Zone) ────────

data class RfLinkBudgetInput(
    val txPowerDbm: Double, val txAntennaGainDbi: Double = 0.0, val txCableLossDb: Double = 0.0,
    val rxAntennaGainDbi: Double = 0.0, val rxCableLossDb: Double = 0.0, val rxSensitivityDbm: Double = -75.0,
    val distanceMeters: Double, val frequencyMhz: Double, val extraLossDb: Double = 0.0
)

data class RfLinkBudgetResult(
    val eirpDbm: Double, val eirpMw: Double, val fsplDb: Double, val totalPathLossDb: Double,
    val receivedRssiDbm: Double, val receivedPowerMw: Double, val fadeMarginDb: Double,
    val linkViable: Boolean, val fresnel1MidpointMeters: Double, val fresnel60PctClearanceMeters: Double
)

object RfLinkBudgetCalculator {
    private const val SPEED_OF_LIGHT_MPS = 299_792_458.0

    fun dbmToMw(dbm: Double): Double { require(dbm.isFinite()) { "dbm must be finite" }; return 10.0.pow(dbm / 10.0) }
    fun mwToDbm(mw: Double): Double { require(mw.isFinite() && mw > 0.0) { "mw must be finite and > 0" }; return 10.0 * log10(mw) }
    fun fsplDb(distanceMeters: Double, frequencyMhz: Double): Double {
        require(distanceMeters.isFinite() && distanceMeters > 0.0 && frequencyMhz.isFinite() && frequencyMhz > 0.0) { "distanceMeters and frequencyMhz must be > 0" }
        return 20.0 * log10((4.0 * Math.PI * distanceMeters * frequencyMhz * 1_000_000.0) / SPEED_OF_LIGHT_MPS)
    }
    fun fresnelZone1RadiusMeters(d1Meters: Double, d2Meters: Double, frequencyMhz: Double): Double {
        require(d1Meters.isFinite() && d1Meters >= 0.0 && d2Meters.isFinite() && d2Meters >= 0.0 && (d1Meters + d2Meters) > 0.0) { "Invalid Fresnel distances" }
        require(frequencyMhz.isFinite() && frequencyMhz > 0.0) { "frequencyMhz must be > 0" }
        return sqrt(((SPEED_OF_LIGHT_MPS / (frequencyMhz * 1_000_000.0)) * d1Meters * d2Meters) / (d1Meters + d2Meters))
    }
    fun fresnelZone1MidpointMeters(totalDistanceMeters: Double, frequencyMhz: Double): Double {
        require(totalDistanceMeters.isFinite() && totalDistanceMeters > 0.0) { "totalDistanceMeters must be > 0" }
        val half = totalDistanceMeters / 2.0
        return fresnelZone1RadiusMeters(half, half, frequencyMhz)
    }
    fun computeLinkBudget(input: RfLinkBudgetInput): RfLinkBudgetResult {
        val eirpDbm = input.txPowerDbm + input.txAntennaGainDbi - input.txCableLossDb
        val fspl = fsplDb(input.distanceMeters, input.frequencyMhz)
        val totalLoss = fspl + input.extraLossDb
        val rxDbm = eirpDbm - totalLoss + input.rxAntennaGainDbi - input.rxCableLossDb
        val margin = rxDbm - input.rxSensitivityDbm
        val f1 = fresnelZone1MidpointMeters(input.distanceMeters, input.frequencyMhz)
        return RfLinkBudgetResult(eirpDbm, dbmToMw(eirpDbm), fspl, totalLoss, rxDbm, dbmToMw(rxDbm), margin, margin >= 0.0, f1, f1 * 0.6)
    }
    fun round1(v: Double): Double = (v * 10.0).roundToLong() / 10.0
}

// ── 4. Wi-Fi QR Encoder / Parser (ZXing WIFI: schema) ───────────────────────

enum class WifiQrAuthType(val token: String) { WPA("WPA"), SAE("SAE"), WEP("WEP"), NOPASS("nopass") }

data class WifiQrConfig(
    val ssid: String, val authType: WifiQrAuthType = WifiQrAuthType.WPA,
    val password: String = "", val hidden: Boolean = false
) {
    override fun toString(): String = "WifiQrConfig(ssid='$ssid', authType=$authType, password=***, hidden=$hidden)"
}

object WifiQrCodec {
    fun encode(config: WifiQrConfig): String {
        require(config.ssid.isNotBlank()) { "SSID must not be blank" }
        require(config.ssid.toByteArray(Charsets.UTF_8).size <= 32) { "SSID exceeds 32 UTF-8 bytes" }
        require(!hasControlChars(config.ssid) && !hasControlChars(config.password)) { "Control chars not allowed" }
        if (config.authType != WifiQrAuthType.NOPASS) require(config.password.isNotEmpty()) { "Password required for ${config.authType}" }
        return buildString {
            append("WIFI:T:").append(config.authType.token).append(";S:").append(escape(config.ssid)).append(';')
            if (config.authType != WifiQrAuthType.NOPASS) append("P:").append(escape(config.password)).append(';')
            if (config.hidden) append("H:true;")
            append(';')
        }
    }

    fun parse(payload: String): WifiQrConfig? {
        val trimmed = payload.trim()
        if (!trimmed.startsWith("WIFI:", ignoreCase = true)) return null
        val body = trimmed.substring(5).removeSuffix(";;").removeSuffix(";")
        if (body.isEmpty()) return null
        val fields = LinkedHashMap<String, String>(); val token = StringBuilder(); var escaped = false
        for (ch in body) {
            if (escaped) { token.append('\\').append(ch); escaped = false }
            else when (ch) {
                '\\' -> escaped = true
                ';' -> { putField(fields, token.toString()); token.setLength(0) }
                else -> token.append(ch)
            }
        }
        if (escaped) return null
        if (token.isNotEmpty()) putField(fields, token.toString())
        val ssid = fields["S"] ?: return null
        if (ssid.isBlank() || hasControlChars(ssid)) return null
        val auth = when (fields["T"]?.uppercase()) {
            null, "", "NOPASS" -> WifiQrAuthType.NOPASS
            "WPA", "WPA2", "WPA/WPA2" -> WifiQrAuthType.WPA
            "SAE", "WPA3" -> WifiQrAuthType.SAE
            "WEP" -> WifiQrAuthType.WEP
            else -> return null
        }
        val password = fields["P"].orEmpty()
        if (hasControlChars(password) || (auth != WifiQrAuthType.NOPASS && password.isEmpty())) return null
        return WifiQrConfig(ssid, auth, password, fields["H"]?.equals("true", ignoreCase = true) == true)
    }

    private fun putField(map: MutableMap<String, String>, raw: String) {
        var esc = false; var sep = -1
        for (i in raw.indices) {
            if (esc) { esc = false; continue }
            if (raw[i] == '\\') esc = true else if (raw[i] == ':') { sep = i; break }
        }
        if (sep > 0) map[raw.substring(0, sep).uppercase()] = unescape(raw.substring(sep + 1))
    }

    private fun escape(raw: String): String = buildString(raw.length + 4) {
        for (ch in raw) { if (ch == '\\' || ch == ';' || ch == ',' || ch == '"' || ch == ':') append('\\'); append(ch) }
    }

    private fun unescape(raw: String): String = buildString(raw.length) {
        var esc = false
        for (ch in raw) { if (esc) { append(ch); esc = false } else if (ch == '\\') esc = true else append(ch) }
        if (esc) append('\\')
    }

    private fun hasControlChars(s: String): Boolean = s.any { it.code < 0x20 || it.code == 0x7F }
}
