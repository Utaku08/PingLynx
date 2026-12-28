package com.example.wiprober.core.oui

import android.content.Context
import com.example.wiprober.core.diagnostics.CrashAndLogManager
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets

/** Structured result of an offline 24-bit IEEE OUI vendor lookup. */
data class OuiLookupResult(
    val ouiHex: String,
    val vendor: String?,
    val isLocallyAdministered: Boolean,
    val isMulticast: Boolean
)

/**
 * Single authoritative, 100% offline O(1) MAC OUI prefix repository backed by an open-addressing
 * power-of-2 primitive [IntArray] table loaded from `assets/oui_compact.tsv`.
 */
class OuiLookupRepository private constructor(
    private val keys: IntArray,
    private val values: Array<String?>,
    val entryCount: Int,
    val vendorCount: Int
) {
    private val mask: Int = keys.size - 1

    /** Returns the vendor name for [mac], or `null` when disabled, invalid, LAA, multicast, or absent. */
    fun lookupVendor(mac: String?, enabled: Boolean = true): String? {
        if (!enabled || entryCount == 0) return null
        val oui = parseOui24(mac)
        if (oui < 0) return null
        val firstOctet = (oui ushr 16) and 0xFF
        if ((firstOctet and 0x03) != 0) return null
        return probe(oui)
    }

    /** Returns a full [OuiLookupResult] including multicast and LAA flags, or `null` if [mac] is invalid. */
    fun lookup(mac: String?, enabled: Boolean = true): OuiLookupResult? {
        val oui = parseOui24(mac)
        if (oui < 0) return null
        val firstOctet = (oui ushr 16) and 0xFF
        val isMulticast = (firstOctet and 0x01) != 0
        val isLaa = (firstOctet and 0x02) != 0
        val vendor = if (enabled && !isMulticast && !isLaa && entryCount > 0) probe(oui) else null
        return OuiLookupResult(
            ouiHex = formatOuiHex(oui),
            vendor = vendor,
            isLocallyAdministered = isLaa,
            isMulticast = isMulticast
        )
    }

    /** Convenience helper returning [fallback] when vendor cannot be resolved. */
    fun lookupOrFallback(mac: String?, enabled: Boolean = true, fallback: String = "Unknown"): String =
        lookupVendor(mac, enabled) ?: fallback

    private fun probe(oui: Int): String? {
        var idx = mix(oui) and mask
        while (true) {
            val k = keys[idx]
            if (k == oui) return values[idx]
            if (k == EMPTY_KEY) return null
            idx = (idx + 1) and mask
        }
    }

    companion object {
        const val ASSET_PATH = "oui_compact.tsv"
        private const val EMPTY_KEY = -1
        private val HEX_CHARS = "0123456789ABCDEF".toCharArray()

        @Volatile
        private var cachedInstance: OuiLookupRepository? = null

        private val EMPTY = OuiLookupRepository(
            keys = IntArray(4) { EMPTY_KEY },
            values = arrayOfNulls(4),
            entryCount = 0,
            vendorCount = 0
        )

        fun empty(): OuiLookupRepository = EMPTY

        /** Returns a process-wide cached instance loaded lazily from app assets. */
        fun getInstance(context: Context): OuiLookupRepository {
            cachedInstance?.let { return it }
            return synchronized(this) {
                cachedInstance ?: fromAssets(context.applicationContext).also { cachedInstance = it }
            }
        }

        /** Loads the compact TSV table from Android assets, degrading cleanly to [empty] on I/O failure. */
        fun fromAssets(context: Context, assetPath: String = ASSET_PATH): OuiLookupRepository = try {
            context.assets.open(assetPath).use { fromStream(it) }
        } catch (_: IOException) {
            CrashAndLogManager.w("OuiLookupRepository", "Failed to load $assetPath; using empty table")
            EMPTY
        }

        /** Parses a UTF-8 TSV stream (`HEX6<TAB>VendorName`) into an O(1) lookup table. */
        fun fromStream(input: InputStream): OuiLookupRepository =
            BufferedReader(InputStreamReader(input, StandardCharsets.UTF_8), 16 * 1024).use { reader ->
                fromLines(reader.lineSequence())
            }

        /** Parses TSV lines (`#` comments and blank lines skipped) into an open-addressing [IntArray] table. */
        fun fromLines(lines: Sequence<String>): OuiLookupRepository {
            val rawKeys = ArrayList<Int>(512)
            val rawVendors = ArrayList<String>(512)
            val interned = HashMap<String, String>(64)
            for (rawLine in lines) {
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith('#')) continue
                val tab = line.indexOf('\t')
                if (tab <= 0 || tab >= line.length - 1) continue
                val oui = parseOui24(line.substring(0, tab))
                if (oui < 0) continue
                val vendorName = line.substring(tab + 1).trim()
                if (vendorName.isEmpty()) continue
                val canonical = interned.getOrPut(vendorName) { vendorName }
                rawKeys.add(oui)
                rawVendors.add(canonical)
            }
            if (rawKeys.isEmpty()) return EMPTY

            var capacity = 8
            while (capacity < rawKeys.size * 2) capacity = capacity shl 1
            val keys = IntArray(capacity) { EMPTY_KEY }
            val values = arrayOfNulls<String>(capacity)
            val mask = capacity - 1
            var inserted = 0

            for (i in rawKeys.indices) {
                val key = rawKeys[i]
                var idx = mix(key) and mask
                while (true) {
                    val existing = keys[idx]
                    if (existing == EMPTY_KEY) {
                        keys[idx] = key
                        values[idx] = rawVendors[i]
                        inserted++
                        break
                    }
                    if (existing == key) {
                        values[idx] = rawVendors[i]
                        break
                    }
                    idx = (idx + 1) and mask
                }
            }
            return OuiLookupRepository(keys, values, inserted, interned.size)
        }

        /** Zero-allocation parser extracting the first 6 hex digits (24-bit OUI) skipping `:`, `-`, `.`, spaces. */
        fun parseOui24(mac: String?): Int {
            if (mac.isNullOrEmpty()) return -1
            var value = 0
            var digits = 0
            for (i in 0 until mac.length) {
                val c = mac[i]
                val nibble = hexValue(c)
                if (nibble >= 0) {
                    value = (value shl 4) or nibble
                    digits++
                    if (digits == 6) return value
                } else if (c != ':' && c != '-' && c != '.' && c != ' ' && c != '\t') {
                    return -1
                }
            }
            return -1
        }

        /** Formats a 24-bit integer OUI as uppercase 6-char hex without allocating a formatter. */
        fun formatOuiHex(oui24: Int): String {
            val out = CharArray(6)
            for (i in 5 downTo 0) out[5 - i] = HEX_CHARS[(oui24 ushr (i * 4)) and 0x0F]
            return String(out)
        }

        /** Returns `true` if the MAC address has the IEEE locally-administered bit set (bit 1 of octet 0). */
        fun isLocallyAdministered(mac: String?): Boolean {
            val oui = parseOui24(mac)
            return oui >= 0 && ((oui ushr 16) and 0x02) != 0
        }

        private fun hexValue(c: Char): Int = when (c) {
            in '0'..'9' -> c - '0'
            in 'a'..'f' -> c - 'a' + 10
            in 'A'..'F' -> c - 'A' + 10
            else -> -1
        }

        private fun mix(x: Int): Int {
            var h = x * -0x61c88647
            h = h xor (h ushr 16)
            return h
        }
    }
}
