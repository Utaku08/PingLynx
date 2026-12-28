package com.example.wiprober

import com.example.wiprober.engine.roaming.RoamingCapabilities
import java.util.Locale

enum class WifiIeFactKind {
    SSID, RATES, CHANNEL, COUNTRY, COUNTRY_CHANNELS,
    BSS_LOAD, HT_CAPABILITIES, HT_OPERATION, VHT_CAPABILITIES, VHT_OPERATION,
    MOBILITY_DOMAIN, FAST_BSS_TRANSITION, RM_CAPABILITIES, EXT_CAPABILITIES,
    VENDOR, RSN
}

data class WifiIeFact(val kind: WifiIeFactKind, val values: List<String>)
data class WifiIeDecoded(val facts: List<WifiIeFact>, val malformed: Boolean)
data class WifiInformationElement(val id: Int, val extensionId: Int, val bytes: List<Int>)

/**
 * Defensive pure-JVM 802.11 Information Element decoder supporting beacon basics, RSN (48),
 * and fast-roaming 802.11r/k/v capabilities (MDE 54, FTE 55, RM Caps 70, Ext Caps 127).
 * Truncated or malformed lengths never throw or read past the element boundary.
 */
object WifiIeDecoder {
    private const val IE_RSN = 48
    private const val IE_MDE = 54
    private const val IE_FTE = 55
    private const val IE_RM_CAPS = 70
    private const val IE_EXT_CAPS = 127

    fun decode(ie: WifiInformationElement): WifiIeDecoded {
        val b = ie.bytes
        val facts = mutableListOf<WifiIeFact>()
        fun requireSize(size: Int) { require(b.size >= size) }
        fun u16(offset: Int): Int {
            requireSize(offset + 2)
            return b[offset] or (b[offset + 1] shl 8)
        }
        fun fact(kind: WifiIeFactKind, vararg values: Any) {
            facts += WifiIeFact(kind, values.map(Any::toString))
        }
        return try {
            when (ie.id) {
                0 -> {
                    require(b.size <= 32)
                    fact(WifiIeFactKind.SSID, b.map(Int::toByte).toByteArray().toString(Charsets.UTF_8))
                }
                1, 50 -> {
                    requireSize(1)
                    fact(
                        WifiIeFactKind.RATES,
                        b.joinToString(", ") {
                            String.format(Locale.ROOT, "%.1f%s", (it and 127) / 2.0, if (it and 128 != 0) "*" else "")
                        }
                    )
                }
                3 -> { requireSize(1); fact(WifiIeFactKind.CHANNEL, b[0]) }
                7 -> {
                    requireSize(3)
                    fact(WifiIeFactKind.COUNTRY, b.take(3).map(Int::toByte).toByteArray().toString(Charsets.US_ASCII))
                    var offset = 3
                    while (offset + 2 < b.size) {
                        // Values >= 201 are regulatory extension triplets, not channel ranges.
                        if (b[offset] < 201) {
                            fact(WifiIeFactKind.COUNTRY_CHANNELS, b[offset], b[offset + 1], b[offset + 2].toByte().toInt())
                        }
                        offset += 3
                    }
                    require(b.size - offset <= 1)
                }
                11 -> {
                    requireSize(5)
                    fact(WifiIeFactKind.BSS_LOAD, u16(0), String.format(Locale.ROOT, "%.1f", b[2] * 100.0 / 255), u16(3))
                }
                45 -> {
                    requireSize(26)
                    val caps = u16(0)
                    fact(
                        WifiIeFactKind.HT_CAPABILITIES,
                        caps and 1 != 0, caps and 2 != 0, caps and 32 != 0, caps and 64 != 0, (caps shr 2) and 3
                    )
                }
                IE_RSN -> {
                    requireSize(8)
                    val version = u16(0)
                    val group = hex(b.subList(2, 6), ":")
                    var offset = 8
                    val pairwiseCount = u16(6)
                    require(pairwiseCount <= (b.size - offset) / 4)
                    val pairwise = (0 until pairwiseCount).map {
                        hex(b.subList(offset, offset + 4), ":").also { offset += 4 }
                    }
                    val akmCount = u16(offset)
                    offset += 2
                    require(akmCount <= (b.size - offset) / 4)
                    val akms = (0 until akmCount).map {
                        hex(b.subList(offset, offset + 4), ":").also { offset += 4 }
                    }
                    val caps = if (offset < b.size) u16(offset) else 0
                    fact(
                        WifiIeFactKind.RSN, version, group,
                        pairwise.joinToString(", "), akms.joinToString(", "),
                        caps and 128 != 0, caps and 64 != 0
                    )
                }
                IE_MDE -> {
                    requireSize(3)
                    val mdid = u16(0)
                    val ftCaps = b[2]
                    fact(WifiIeFactKind.MOBILITY_DOMAIN, String.format(Locale.ROOT, "%04X", mdid), ftCaps and 1 != 0, ftCaps and 2 != 0)
                }
                IE_FTE -> {
                    requireSize(1)
                    fact(WifiIeFactKind.FAST_BSS_TRANSITION, b.size)
                }
                61 -> { requireSize(22); fact(WifiIeFactKind.HT_OPERATION, b[0], b[1] and 3, b[1] and 4 != 0) }
                IE_RM_CAPS -> {
                    requireSize(5)
                    val anyEnabled = (0 until 5).any { b[it] != 0 }
                    fact(WifiIeFactKind.RM_CAPABILITIES, anyEnabled, hex(b.take(5), ":"))
                }
                IE_EXT_CAPS -> {
                    requireSize(1)
                    val btmSupported = b.size >= 3 && (b[2] and 0x08) != 0
                    fact(WifiIeFactKind.EXT_CAPABILITIES, btmSupported, b.size)
                }
                191 -> {
                    requireSize(12)
                    val caps = u16(0)
                    fact(
                        WifiIeFactKind.VHT_CAPABILITIES,
                        (caps shr 2) and 3, caps and 16 != 0, caps and 32 != 0, caps and 64 != 0
                    )
                }
                192 -> { requireSize(5); fact(WifiIeFactKind.VHT_OPERATION, b[0], b[1], b[2]) }
                221 -> { requireSize(3); fact(WifiIeFactKind.VENDOR, hex(b.take(3), ":"), b.getOrNull(3) ?: "—") }
            }
            WifiIeDecoded(facts.toList(), false)
        } catch (_: IllegalArgumentException) {
            WifiIeDecoded(facts.toList(), true)
        }
    }

    /** Parses a raw TLV byte buffer (`[id, length, payload...]`) defensively without throwing. */
    fun decodeBytes(raw: ByteArray): WifiIeDecoded {
        val allFacts = mutableListOf<WifiIeFact>()
        var malformed = false
        var offset = 0
        while (offset < raw.size) {
            if (offset + 2 > raw.size) {
                malformed = true
                break
            }
            val id = raw[offset].toInt() and 0xFF
            val len = raw[offset + 1].toInt() and 0xFF
            offset += 2
            if (offset + len > raw.size) {
                malformed = true
                break
            }
            val payload = List(len) { idx -> raw[offset + idx].toInt() and 0xFF }
            val decoded = decode(WifiInformationElement(id = id, extensionId = 0, bytes = payload))
            allFacts += decoded.facts
            if (decoded.malformed) malformed = true
            offset += len
        }
        return WifiIeDecoded(allFacts, malformed)
    }

    /** Decodes 802.11r/k/v fast-roaming capabilities from normalized IE entries. */
    fun decodeRoamingCapabilities(ies: List<WifiInformationElement>): RoamingCapabilities {
        var dot11r = false
        var dot11k = false
        var dot11v = false
        for (i in ies.indices) {
            val ie = ies[i]
            val b = ie.bytes
            when (ie.id) {
                IE_MDE -> if (b.size >= 3) dot11r = true
                IE_FTE -> if (b.isNotEmpty()) dot11r = true
                IE_RSN -> if (hasFtAkm(b)) dot11r = true
                IE_RM_CAPS -> if (b.size >= 5) {
                    for (j in 0 until 5) if (b[j] != 0) { dot11k = true; break }
                }
                IE_EXT_CAPS -> if (b.size >= 3 && (b[2] and 0x08) != 0) dot11v = true
            }
        }
        return RoamingCapabilities(dot11r = dot11r, dot11k = dot11k, dot11v = dot11v)
    }

    private fun hasFtAkm(b: List<Int>): Boolean {
        if (b.size < 14) return false
        val pairwiseCount = (b[6] and 0xFF) or ((b[7] and 0xFF) shl 8)
        var offset = 8 + pairwiseCount * 4
        if (offset + 2 > b.size) return false
        val akmCount = (b[offset] and 0xFF) or ((b[offset + 1] and 0xFF) shl 8)
        offset += 2
        if (offset + akmCount * 4 > b.size) return false
        for (i in 0 until akmCount) {
            val o0 = b[offset] and 0xFF
            val o1 = b[offset + 1] and 0xFF
            val o2 = b[offset + 2] and 0xFF
            val t = b[offset + 3] and 0xFF
            if (o0 == 0x00 && o1 == 0x0F && o2 == 0xAC && (t == 3 || t == 4 || t == 9 || t == 13)) return true
            offset += 4
        }
        return false
    }

    fun hex(bytes: List<Int>, separator: String = " "): String =
        bytes.joinToString(separator) { String.format(Locale.ROOT, "%02X", it and 255) }
}
