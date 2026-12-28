package io.pinglynx.feature.sysadmin

import java.nio.charset.StandardCharsets
import kotlin.math.abs

/**
 * Pure-Kotlin QR Code Model 2 encoder (Byte mode, ECC Level L, Versions 1..6, mask 0).
 * Migrated from legacy `OfflineQrEncoder` with zero Android dependencies.
 */
object WifiQrMatrixEncoder {
    private data class VerSpec(val ver: Int, val size: Int, val dataBytes: Int, val ecBytes: Int, val align: IntArray)

    private val VERSIONS = arrayOf(
        VerSpec(1, 21, 19, 7, intArrayOf()),
        VerSpec(2, 25, 34, 10, intArrayOf(6, 18)),
        VerSpec(3, 29, 55, 15, intArrayOf(6, 22)),
        VerSpec(4, 33, 80, 20, intArrayOf(6, 26)),
        VerSpec(5, 37, 108, 26, intArrayOf(6, 30)),
        VerSpec(6, 41, 136, 36, intArrayOf(6, 34))
    )

    // BCH(15,5) format string for ECC Level L (01) + Mask 0 (000) XOR 0x5412 = 0x77C4
    private const val FORMAT_INFO_L_M0 = 0x77C4

    fun encode(text: String): Array<BooleanArray> {
        val payload = text.toByteArray(StandardCharsets.UTF_8)
        val spec = VERSIONS.firstOrNull { payload.size + 2 <= it.dataBytes }
            ?: throw IllegalArgumentException("Payload too large for offline QR V1-V6")
        val data = buildDataCodewords(payload, spec.dataBytes)
        val ec = rsCompute(data, spec.ecBytes)
        val all = ByteArray(data.size + ec.size)
        System.arraycopy(data, 0, all, 0, data.size)
        System.arraycopy(ec, 0, all, data.size, ec.size)

        val n = spec.size
        val m = Array(n) { BooleanArray(n) }
        val res = Array(n) { BooleanArray(n) }
        fun set(r: Int, c: Int, dark: Boolean) { m[r][c] = dark; res[r][c] = true }
        fun finder(r0: Int, c0: Int) {
            for (dr in -1..7) for (dc in -1..7) {
                val r = r0 + dr; val c = c0 + dc
                if (r !in 0 until n || c !in 0 until n) continue
                val dark = dr in 0..6 && dc in 0..6 && (dr == 0 || dr == 6 || dc == 0 || dc == 6 || (dr in 2..4 && dc in 2..4))
                set(r, c, dark)
            }
        }
        finder(0, 0); finder(0, n - 7); finder(n - 7, 0)
        for (i in 8 until n - 8) { set(6, i, i % 2 == 0); set(i, 6, i % 2 == 0) }
        for (ar in spec.align) for (ac in spec.align) {
            if ((ar < 9 && ac < 9) || (ar < 9 && ac > n - 10) || (ar > n - 10 && ac < 9)) continue
            for (dr in -2..2) for (dc in -2..2) set(ar + dr, ac + dc, maxOf(abs(dr), abs(dc)) != 1)
        }
        set(4 * spec.ver + 9, 8, true)
        for (i in 0..8) if (i != 6) { res[8][i] = true; res[i][8] = true }
        for (i in 0..7) { res[8][n - 1 - i] = true; res[n - 1 - i][8] = true }

        var bitIdx = 0; val totalBits = all.size * 8; var up = true; var col = n - 1
        while (col > 0) {
            if (col == 6) col--
            val rows = if (up) (n - 1 downTo 0) else (0 until n)
            for (r in rows) for (dc in 0..1) {
                val c = col - dc
                if (res[r][c]) continue
                val bit = if (bitIdx < totalBits) ((all[bitIdx ushr 3].toInt() ushr (7 - (bitIdx and 7))) and 1) == 1 else false
                m[r][c] = if ((r + c) % 2 == 0) !bit else bit
                bitIdx++
            }
            col -= 2; up = !up
        }
        for (i in 0..14) {
            val dark = ((FORMAT_INFO_L_M0 ushr i) and 1) == 1
            if (i < 6) m[i][8] = dark else if (i < 8) m[i + 1][8] = dark else m[n - 15 + i][8] = dark
            if (i < 8) m[8][n - 1 - i] = dark else if (i < 9) m[8][15 - i] = dark else m[8][14 - i] = dark
        }
        return m
    }

    private fun buildDataCodewords(payload: ByteArray, capacity: Int): ByteArray {
        val bits = ArrayList<Int>(capacity * 8)
        fun push(value: Int, len: Int) { for (i in len - 1 downTo 0) bits += (value ushr i) and 1 }
        push(0b0100, 4); push(payload.size, 8)
        for (b in payload) push(b.toInt() and 0xFF, 8)
        repeat(minOf(4, capacity * 8 - bits.size)) { bits += 0 }
        while (bits.size % 8 != 0) bits += 0
        val out = ByteArray(capacity)
        var i = 0
        while (i * 8 < bits.size && i < capacity) {
            var v = 0; for (b in 0..7) v = (v shl 1) or bits[i * 8 + b]; out[i++] = v.toByte()
        }
        var pad = 0
        while (i < capacity) { out[i++] = (if (pad % 2 == 0) 0xEC else 0x11).toByte(); pad++ }
        return out
    }

    private fun gfMul(a: Int, b: Int): Int {
        var x = a; var y = b; var r = 0
        repeat(8) { if ((y and 1) != 0) r = r xor x; x = x shl 1; if ((x and 0x100) != 0) x = x xor 0x11D; y = y ushr 1 }
        return r
    }

    private fun rsCompute(data: ByteArray, ecLen: Int): ByteArray {
        val gen = IntArray(ecLen); gen[ecLen - 1] = 1
        var root = 1
        repeat(ecLen) {
            for (j in 0 until ecLen) {
                gen[j] = gfMul(gen[j], root)
                if (j + 1 < ecLen) gen[j] = gen[j] xor gen[j + 1]
            }
            root = gfMul(root, 2)
        }
        val rem = IntArray(ecLen)
        for (b in data) {
            val factor = (b.toInt() and 0xFF) xor rem[0]
            System.arraycopy(rem, 1, rem, 0, ecLen - 1); rem[ecLen - 1] = 0
            for (j in 0 until ecLen) rem[j] = rem[j] xor gfMul(gen[j], factor)
        }
        return ByteArray(ecLen) { rem[it].toByte() }
    }
}
