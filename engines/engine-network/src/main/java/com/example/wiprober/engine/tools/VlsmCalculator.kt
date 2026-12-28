package com.example.wiprober.engine.tools

import java.math.BigInteger
import java.math.RoundingMode
import java.net.Inet6Address
import java.net.InetAddress
import kotlin.math.ceil
import kotlin.math.ln

data class Ipv4SubnetRequest(val name: String, val hostsRequired: Int) {
    init {
        require(name.isNotBlank()) { "Subnet name must not be blank" }
        require(hostsRequired >= 1) { "hostsRequired must be >= 1" }
    }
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
    init {
        require(name.isNotBlank()) { "Subnet name must not be blank" }
        require(targetPrefix in 1..128) { "targetPrefix must be in 1..128" }
    }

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

/** Descending zero-overlap IPv4 & IPv6 VLSM subnet calculator. */
object VlsmCalculator {
    private const val IPV4_MAX = 0xFFFF_FFFFL
    private val IPV6_MAX = BigInteger.ONE.shiftLeft(128).subtract(BigInteger.ONE)

    fun allocateIpv4(
        baseCidr: String, requests: List<Ipv4SubnetRequest>, allowRfc3021P2p: Boolean = false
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
            ranges += aligned..end
            allocatedTotal += blockSize
            cursor = end + 1L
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
            ranges += aligned to end
            allocatedTotal = allocatedTotal.add(blockSize)
            cursor = end.add(BigInteger.ONE)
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
