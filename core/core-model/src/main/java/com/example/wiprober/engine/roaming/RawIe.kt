package com.example.wiprober.engine.roaming

/** Raw 802.11 Information Element container for JVM-testable capability and security decoding. */
data class RawIe(val id: Int, val bytes: ByteArray) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is RawIe && id == other.id && bytes.contentEquals(other.bytes))
    override fun hashCode(): Int = 31 * id + bytes.contentHashCode()
}
