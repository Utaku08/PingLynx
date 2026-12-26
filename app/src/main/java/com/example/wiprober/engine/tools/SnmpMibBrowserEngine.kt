package com.example.wiprober.engine.tools

import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext

enum class SnmpVersion(val wireVersion: Int) { V1(0), V2C(1), V3(3) }
enum class SnmpSecurityLevel(val msgFlags: Int) { NO_AUTH_NO_PRIV(0x00), AUTH_NO_PRIV(0x01), AUTH_PRIV(0x03) }
enum class SnmpAuthProtocol(val jcaHash: String, val jcaHmac: String, val macLength: Int) {
    NONE("", "", 0), MD5("MD5", "HmacMD5", 12), SHA1("SHA-1", "HmacSHA1", 12), SHA256("SHA-256", "HmacSHA256", 24)
}
enum class SnmpPrivProtocol { NONE, AES128 }
enum class MibCategory { SYSTEM, INTERFACES, IP, TCP, DOT11 }
enum class SnmpValueType {
    INTEGER, OCTET_STRING, NULL, OID, IP_ADDRESS, COUNTER32, GAUGE32,
    TIMETICKS, OPAQUE, COUNTER64, NO_SUCH_OBJECT, NO_SUCH_INSTANCE, END_OF_MIB_VIEW, UNKNOWN
}

/** Target connection settings for SNMP v1/v2c/v3; [toString] redacts secrets. */
data class SnmpTarget(
    val host: String,
    val port: Int = 161,
    val version: SnmpVersion = SnmpVersion.V2C,
    val community: String = "public",
    val v3Username: String = "",
    val v3SecurityLevel: SnmpSecurityLevel = SnmpSecurityLevel.NO_AUTH_NO_PRIV,
    val v3AuthProtocol: SnmpAuthProtocol = SnmpAuthProtocol.SHA256,
    val v3AuthPassword: String = "",
    val v3PrivProtocol: SnmpPrivProtocol = SnmpPrivProtocol.NONE,
    val v3PrivPassword: String = "",
    val timeoutMs: Int = 2_000,
    val retries: Int = 1
) {
    override fun toString(): String =
        "SnmpTarget(host=$host, port=$port, version=$version, v3User=$v3Username, level=$v3SecurityLevel, secrets=redacted)"
}

data class SnmpVarBind(val oid: String, val name: String, val valueType: SnmpValueType, val displayValue: String)
data class SnmpQueryResult(val varBinds: List<SnmpVarBind>, val errorStatus: Int = 0, val errorMessage: String? = null, val latencyMs: Long = 0L)
data class MibEntry(val oid: String, val name: String, val category: MibCategory, val description: String)

/** Offline MIB-II (`system`, `interfaces`, `ip`, `tcp`) + IEEE `dot11` OID dictionary. */
object SnmpMibDictionary {
    val ENTRIES: List<MibEntry> = listOf(
        // system (1.3.6.1.2.1.1)
        MibEntry("1.3.6.1.2.1.1.1", "sysDescr", MibCategory.SYSTEM, "System hardware/OS description"),
        MibEntry("1.3.6.1.2.1.1.2", "sysObjectID", MibCategory.SYSTEM, "Vendor authoritative OID"),
        MibEntry("1.3.6.1.2.1.1.3", "sysUpTime", MibCategory.SYSTEM, "Time since last reboot (hundredths sec)"),
        MibEntry("1.3.6.1.2.1.1.4", "sysContact", MibCategory.SYSTEM, "Admin contact person"),
        MibEntry("1.3.6.1.2.1.1.5", "sysName", MibCategory.SYSTEM, "Administratively assigned hostname"),
        MibEntry("1.3.6.1.2.1.1.6", "sysLocation", MibCategory.SYSTEM, "Physical location of device"),
        MibEntry("1.3.6.1.2.1.1.7", "sysServices", MibCategory.SYSTEM, "OSI services bitmask"),
        // interfaces (1.3.6.1.2.1.2)
        MibEntry("1.3.6.1.2.1.2.1", "ifNumber", MibCategory.INTERFACES, "Total network interfaces"),
        MibEntry("1.3.6.1.2.1.2.2.1.2", "ifDescr", MibCategory.INTERFACES, "Interface description"),
        MibEntry("1.3.6.1.2.1.2.2.1.3", "ifType", MibCategory.INTERFACES, "IANA interface type"),
        MibEntry("1.3.6.1.2.1.2.2.1.4", "ifMtu", MibCategory.INTERFACES, "Maximum transmission unit"),
        MibEntry("1.3.6.1.2.1.2.2.1.5", "ifSpeed", MibCategory.INTERFACES, "Estimated bandwidth (bps)"),
        MibEntry("1.3.6.1.2.1.2.2.1.6", "ifPhysAddress", MibCategory.INTERFACES, "MAC / physical address"),
        MibEntry("1.3.6.1.2.1.2.2.1.7", "ifAdminStatus", MibCategory.INTERFACES, "Desired state (1=up, 2=down)"),
        MibEntry("1.3.6.1.2.1.2.2.1.8", "ifOperStatus", MibCategory.INTERFACES, "Operational state (1=up, 2=down)"),
        MibEntry("1.3.6.1.2.1.2.2.1.10", "ifInOctets", MibCategory.INTERFACES, "Total received octets"),
        MibEntry("1.3.6.1.2.1.2.2.1.14", "ifInErrors", MibCategory.INTERFACES, "Inbound packet errors"),
        MibEntry("1.3.6.1.2.1.2.2.1.16", "ifOutOctets", MibCategory.INTERFACES, "Total transmitted octets"),
        MibEntry("1.3.6.1.2.1.2.2.1.20", "ifOutErrors", MibCategory.INTERFACES, "Outbound packet errors"),
        // ip (1.3.6.1.2.1.4)
        MibEntry("1.3.6.1.2.1.4.1", "ipForwarding", MibCategory.IP, "1=router forwarding, 2=host"),
        MibEntry("1.3.6.1.2.1.4.2", "ipDefaultTTL", MibCategory.IP, "Default IPv4 TTL"),
        MibEntry("1.3.6.1.2.1.4.3", "ipInReceives", MibCategory.IP, "Input datagrams received"),
        MibEntry("1.3.6.1.2.1.4.10", "ipOutRequests", MibCategory.IP, "Local IP datagrams supplied"),
        MibEntry("1.3.6.1.2.1.4.20.1.1", "ipAdEntAddr", MibCategory.IP, "IPv4 interface address"),
        MibEntry("1.3.6.1.2.1.4.20.1.3", "ipAdEntNetMask", MibCategory.IP, "IPv4 subnet mask"),
        MibEntry("1.3.6.1.2.1.4.22.1.2", "ipNetToMediaPhysAddress", MibCategory.IP, "ARP table MAC entry"),
        // tcp (1.3.6.1.2.1.6)
        MibEntry("1.3.6.1.2.1.6.5", "tcpActiveOpens", MibCategory.TCP, "CLOSED -> SYN-SENT transitions"),
        MibEntry("1.3.6.1.2.1.6.6", "tcpPassiveOpens", MibCategory.TCP, "LISTEN -> SYN-RCVD transitions"),
        MibEntry("1.3.6.1.2.1.6.9", "tcpCurrEstab", MibCategory.TCP, "Currently ESTABLISHED connections"),
        MibEntry("1.3.6.1.2.1.6.10", "tcpInSegs", MibCategory.TCP, "Total TCP segments received"),
        MibEntry("1.3.6.1.2.1.6.11", "tcpOutSegs", MibCategory.TCP, "Total TCP segments sent"),
        MibEntry("1.3.6.1.2.1.6.12", "tcpRetransSegs", MibCategory.TCP, "Total TCP segments retransmitted"),
        // dot11 (1.2.840.10036)
        MibEntry("1.2.840.10036.1.1.1.1", "dot11StationID", MibCategory.DOT11, "802.11 station MAC identifier"),
        MibEntry("1.2.840.10036.1.1.1.9", "dot11DesiredSSID", MibCategory.DOT11, "Configured Wi-Fi SSID"),
        MibEntry("1.2.840.10036.2.1.1.1", "dot11MACAddress", MibCategory.DOT11, "Radio BSSID/MAC address"),
        MibEntry("1.2.840.10036.2.2.1.1", "dot11TransmittedFragmentCount", MibCategory.DOT11, "802.11 TX fragment counter"),
        MibEntry("1.2.840.10036.2.2.1.14", "dot11ReceivedFragmentCount", MibCategory.DOT11, "802.11 RX fragment counter"),
        MibEntry("1.2.840.10036.2.2.1.12", "dot11FCSErrorCount", MibCategory.DOT11, "802.11 FCS CRC error count"),
        MibEntry("1.2.840.10036.3.1.2.1.3", "dot11ManufacturerName", MibCategory.DOT11, "Wireless vendor name"),
        MibEntry("1.2.840.10036.4.5.1.1", "dot11CurrentChannel", MibCategory.DOT11, "Active 802.11 RF channel")
    )

    private val OID_REGEX = Regex("^\\d+(\\.\\d+)+$")

    fun isValidOid(oid: String): Boolean {
        val clean = oid.trim().removePrefix(".")
        if (!OID_REGEX.matches(clean)) return false
        val arcs = clean.split('.')
        val a0 = arcs[0].toIntOrNull() ?: return false; val a1 = arcs[1].toIntOrNull() ?: return false
        return arcs.size in 2..128 && a0 in 0..2 && (a0 == 2 || a1 in 0..39)
    }

    fun resolveName(oid: String): String {
        val clean = oid.trim().removePrefix(".")
        val best = ENTRIES.filter { clean == it.oid || clean.startsWith("${it.oid}.") }.maxByOrNull { it.oid.length } ?: return clean
        val suffix = clean.removePrefix(best.oid)
        return if (suffix.isEmpty()) best.name else "${best.name}$suffix"
    }

    fun search(query: String, category: MibCategory? = null): List<MibEntry> {
        val q = query.trim().lowercase()
        return ENTRIES.filter { (category == null || it.category == category) && (q.isEmpty() || it.oid.contains(q) || it.name.lowercase().contains(q) || it.description.lowercase().contains(q)) }
    }

    fun parseOid(oid: String): IntArray = oid.trim().removePrefix(".").split('.').map { it.toInt() }.toIntArray()
    fun formatOid(arcs: IntArray): String = arcs.joinToString(".")

    /** Strict lexicographic OID comparison (`<0` if `a < b`). */
    fun compareOid(a: String, b: String): Int {
        val aa = parseOid(a); val bb = parseOid(b)
        val minLen = minOf(aa.size, bb.size)
        for (i in 0 until minLen) if (aa[i] != bb[i]) return aa[i].compareTo(bb[i])
        return aa.size.compareTo(bb.size)
    }
}

/** Minimal RFC 3414 / RFC 7860 USM key localization, HMAC authentication, and AES-128-CFB privacy. */
object SnmpUsmCrypto {
    fun passwordToKey(password: String, protocol: SnmpAuthProtocol): ByteArray {
        val md = MessageDigest.getInstance(protocol.jcaHash)
        val pw = password.toByteArray(StandardCharsets.UTF_8).also { require(it.isNotEmpty()) { "Auth password required" } }
        val buf = ByteArray(64); var count = 0
        while (count < 1_048_576) {
            for (i in buf.indices) buf[i] = pw[(count + i) % pw.size]
            md.update(buf); count += buf.size
        }
        return md.digest()
    }
    fun localizeKey(ku: ByteArray, engineId: ByteArray, protocol: SnmpAuthProtocol): ByteArray =
        MessageDigest.getInstance(protocol.jcaHash).apply { update(ku); update(engineId); update(ku) }.digest()
    fun computeAuthParam(packet: ByteArray, authKey: ByteArray, protocol: SnmpAuthProtocol): ByteArray =
        Mac.getInstance(protocol.jcaHmac).apply { init(SecretKeySpec(authKey, protocol.jcaHmac)) }.doFinal(packet).copyOf(protocol.macLength)
    fun verifyAuthParam(expected: ByteArray, actual: ByteArray): Boolean = expected.size == actual.size && MessageDigest.isEqual(expected, actual)
    fun encryptAes128(plainPdu: ByteArray, privKey: ByteArray, engineBoots: Int, engineTime: Int, salt: Long): ByteArray =
        Cipher.getInstance("AES/CFB/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(privKey.copyOf(16), "AES"), IvParameterSpec(ByteBuffer.allocate(16).putInt(engineBoots).putInt(engineTime).putLong(salt).array())) }.doFinal(plainPdu)
    fun decryptAes128(cipherPdu: ByteArray, privKey: ByteArray, engineBoots: Int, engineTime: Int, salt: ByteArray): ByteArray =
        Cipher.getInstance("AES/CFB/NoPadding").apply { init(Cipher.DECRYPT_MODE, SecretKeySpec(privKey.copyOf(16), "AES"), IvParameterSpec(ByteBuffer.allocate(16).putInt(engineBoots).putInt(engineTime).put(salt.copyOf(8)).array())) }.doFinal(cipherPdu)
}

/** Bounded ASN.1 BER codec for SNMP v1, v2c, and minimal v3 USM packets. */
object SnmpBerCodec {
    const val PDU_GET = 0xA0
    const val PDU_GET_NEXT = 0xA1
    const val PDU_RESPONSE = 0xA2
    const val PDU_REPORT = 0xA8
    const val MAX_PACKET_BYTES = 16_384
    private const val MAX_VARBINDS = 256
    private val rng = SecureRandom()

    data class DecodedPdu(
        val pduTag: Int, val requestId: Int, val errorStatus: Int, val errorIndex: Int,
        val varBinds: List<SnmpVarBind>, val engineId: ByteArray = ByteArray(0),
        val engineBoots: Int = 0, val engineTime: Int = 0
    )

    fun buildV1V2cPacket(version: SnmpVersion, community: String, pduTag: Int, requestId: Int, oids: List<String>): ByteArray {
        val pdu = encodePdu(pduTag, requestId, oids)
        val commBytes = community.filter { it.code in 0x20..0x7E }.take(64).toByteArray(StandardCharsets.US_ASCII)
        val body = ByteArrayOutputStream().apply { writeTlv(0x02, encodeInt(version.wireVersion)); writeTlv(0x04, commBytes); write(pdu) }.toByteArray()
        return ByteArrayOutputStream().apply { writeTlv(0x30, body) }.toByteArray()
    }

    fun buildV3DiscoveryPacket(msgId: Int, requestId: Int): ByteArray {
        val msg = ByteArrayOutputStream().apply {
            writeTlv(0x02, encodeInt(3)); write(encodeHeaderData(msgId, 0x04))
            writeTlv(0x04, encodeUsmParams(ByteArray(0), 0, 0, "", ByteArray(0), ByteArray(0)))
            write(encodeScopedPdu(ByteArray(0), encodePdu(PDU_GET, requestId, emptyList())))
        }.toByteArray()
        return ByteArrayOutputStream().apply { writeTlv(0x30, msg) }.toByteArray()
    }

    fun buildV3Packet(
        target: SnmpTarget, msgId: Int, requestId: Int, pduTag: Int, oids: List<String>,
        engineId: ByteArray, engineBoots: Int, engineTime: Int
    ): ByteArray {
        val useAuth = target.v3SecurityLevel != SnmpSecurityLevel.NO_AUTH_NO_PRIV && target.v3AuthProtocol != SnmpAuthProtocol.NONE
        val usePriv = target.v3SecurityLevel == SnmpSecurityLevel.AUTH_PRIV && target.v3PrivProtocol == SnmpPrivProtocol.AES128 && useAuth
        val flags = (if (useAuth) 0x01 else 0) or (if (usePriv) 0x02 else 0) or 0x04
        val authPlaceholder = if (useAuth) ByteArray(target.v3AuthProtocol.macLength) else ByteArray(0)
        val salt = if (usePriv) rng.nextLong() else 0L
        val privParams = if (usePriv) ByteBuffer.allocate(8).putLong(salt).array() else ByteArray(0)
        val plainScoped = encodeScopedPdu(engineId, encodePdu(pduTag, requestId, oids))
        val scopedField = if (usePriv) {
            val privKul = SnmpUsmCrypto.localizeKey(SnmpUsmCrypto.passwordToKey(target.v3PrivPassword, target.v3AuthProtocol), engineId, target.v3AuthProtocol)
            val ct = SnmpUsmCrypto.encryptAes128(plainScoped, privKul, engineBoots, engineTime, salt)
            ByteArrayOutputStream().apply { writeTlv(0x04, ct) }.toByteArray()
        } else plainScoped
        val secParams = encodeUsmParams(engineId, engineBoots, engineTime, target.v3Username, authPlaceholder, privParams)
        val msgBody = ByteArrayOutputStream().apply {
            writeTlv(0x02, encodeInt(3)); write(encodeHeaderData(msgId, flags)); writeTlv(0x04, secParams); write(scopedField)
        }.toByteArray()
        val packet = ByteArrayOutputStream().apply { writeTlv(0x30, msgBody) }.toByteArray()
        if (useAuth) {
            val authKul = SnmpUsmCrypto.localizeKey(SnmpUsmCrypto.passwordToKey(target.v3AuthPassword, target.v3AuthProtocol), engineId, target.v3AuthProtocol)
            val offset = findSubArray(packet, authPlaceholder)
            if (offset >= 0) {
                val hmac = SnmpUsmCrypto.computeAuthParam(packet, authKul, target.v3AuthProtocol)
                System.arraycopy(hmac, 0, packet, offset, hmac.size)
            }
        }
        return packet
    }

    fun decodeResponse(data: ByteArray, length: Int = data.size, v3Target: SnmpTarget? = null): DecodedPdu? {
        val end = minOf(length, data.size, MAX_PACKET_BYTES)
        val msg = readTlv(data, 0, end)?.takeIf { it.tag == 0x30 } ?: return null
        val verTlv = readTlv(data, msg.vs, msg.ve)?.takeIf { it.tag == 0x02 } ?: return null
        val ver = readInt(data, verTlv)
        if (ver == 0 || ver == 1) {
            val comm = readTlv(data, verTlv.next, msg.ve)?.takeIf { it.tag == 0x04 } ?: return null
            val pdu = readTlv(data, comm.next, msg.ve) ?: return null
            return decodePduBody(data, pdu)
        }
        if (ver != 3) return null
        val hdr = readTlv(data, verTlv.next, msg.ve)?.takeIf { it.tag == 0x30 } ?: return null
        val secModel = readTlv(data, hdr.next, msg.ve)?.takeIf { it.tag == 0x02 } ?: return null
        val secParamsOuter = readTlv(data, secModel.next, msg.ve)?.takeIf { it.tag == 0x04 } ?: return null
        val usmSeq = readTlv(data, secParamsOuter.vs, secParamsOuter.ve)?.takeIf { it.tag == 0x30 } ?: return null
        val engIdTlv = readTlv(data, usmSeq.vs, usmSeq.ve) ?: return null
        val bootsTlv = readTlv(data, engIdTlv.next, usmSeq.ve) ?: return null
        val timeTlv = readTlv(data, bootsTlv.next, usmSeq.ve) ?: return null
        val userTlv = readTlv(data, timeTlv.next, usmSeq.ve) ?: return null
        val authTlv = readTlv(data, userTlv.next, usmSeq.ve) ?: return null
        val privTlv = readTlv(data, authTlv.next, usmSeq.ve) ?: return null
        val engineId = data.copyOfRange(engIdTlv.vs, engIdTlv.ve)
        val boots = readInt(data, bootsTlv); val time = readInt(data, timeTlv)
        val scopedBytes = readTlv(data, secParamsOuter.next, msg.ve) ?: return null
        val plainScoped = if (scopedBytes.tag == 0x04 && v3Target != null && v3Target.v3SecurityLevel == SnmpSecurityLevel.AUTH_PRIV) {
            val privKul = SnmpUsmCrypto.localizeKey(SnmpUsmCrypto.passwordToKey(v3Target.v3PrivPassword, v3Target.v3AuthProtocol), engineId, v3Target.v3AuthProtocol)
            SnmpUsmCrypto.decryptAes128(data.copyOfRange(scopedBytes.vs, scopedBytes.ve), privKul, boots, time, data.copyOfRange(privTlv.vs, privTlv.ve))
        } else data.copyOfRange(scopedBytes.vs - 2, minOf(scopedBytes.ve, end))
        val sp = readTlv(plainScoped, 0, plainScoped.size)?.takeIf { it.tag == 0x30 } ?: return null
        val ce = readTlv(plainScoped, sp.vs, sp.ve) ?: return null
        val cn = readTlv(plainScoped, ce.next, sp.ve) ?: return null
        val pdu = readTlv(plainScoped, cn.next, sp.ve) ?: return null
        return decodePduBody(plainScoped, pdu)?.copy(engineId = engineId, engineBoots = boots, engineTime = time)
    }

    private fun decodePduBody(data: ByteArray, pdu: Tlv): DecodedPdu? {
        if (pdu.tag != PDU_RESPONSE && pdu.tag != PDU_REPORT) return null
        val reqId = readTlv(data, pdu.vs, pdu.ve) ?: return null
        val errStat = readTlv(data, reqId.next, pdu.ve) ?: return null
        val errIdx = readTlv(data, errStat.next, pdu.ve) ?: return null
        val vbList = readTlv(data, errIdx.next, pdu.ve)?.takeIf { it.tag == 0x30 } ?: return null
        val vars = ArrayList<SnmpVarBind>()
        var off = vbList.vs
        while (off < vbList.ve && vars.size < MAX_VARBINDS) {
            val vb = readTlv(data, off, vbList.ve) ?: break
            off = vb.next
            if (vb.tag != 0x30) continue
            val oidTlv = readTlv(data, vb.vs, vb.ve)?.takeIf { it.tag == 0x06 } ?: continue
            val valTlv = readTlv(data, oidTlv.next, vb.ve) ?: continue
            val oidStr = decodeOid(data, oidTlv.vs, oidTlv.ve) ?: continue
            val (type, display) = decodeValue(data, valTlv)
            vars.add(SnmpVarBind(oidStr, SnmpMibDictionary.resolveName(oidStr), type, display))
        }
        return DecodedPdu(pdu.tag, readInt(data, reqId), readInt(data, errStat), readInt(data, errIdx), vars)
    }

    private fun decodeValue(data: ByteArray, tlv: Tlv): Pair<SnmpValueType, String> = when (tlv.tag) {
        0x02 -> SnmpValueType.INTEGER to readInt(data, tlv).toString()
        0x04 -> SnmpValueType.OCTET_STRING to formatOctetString(data, tlv.vs, tlv.ve)
        0x05 -> SnmpValueType.NULL to "null"
        0x06 -> SnmpValueType.OID to (decodeOid(data, tlv.vs, tlv.ve) ?: "")
        0x40 -> SnmpValueType.IP_ADDRESS to (if (tlv.len == 4) (0..3).joinToString(".") { (data[tlv.vs + it].toInt() and 0xFF).toString() } else "")
        0x41 -> SnmpValueType.COUNTER32 to readUnsignedLong(data, tlv).toString()
        0x42 -> SnmpValueType.GAUGE32 to readUnsignedLong(data, tlv).toString()
        0x43 -> SnmpValueType.TIMETICKS to formatTimeticks(readUnsignedLong(data, tlv))
        0x44 -> SnmpValueType.OPAQUE to data.copyOfRange(tlv.vs, tlv.ve).joinToString(" ") { "%02X".format(it) }
        0x46 -> SnmpValueType.COUNTER64 to readUnsignedLong(data, tlv).toString()
        0x80 -> SnmpValueType.NO_SUCH_OBJECT to "noSuchObject"
        0x81 -> SnmpValueType.NO_SUCH_INSTANCE to "noSuchInstance"
        0x82 -> SnmpValueType.END_OF_MIB_VIEW to "endOfMibView"
        else -> SnmpValueType.UNKNOWN to "tag=0x${tlv.tag.toString(16)}"
    }

    private fun formatOctetString(data: ByteArray, s: Int, e: Int): String {
        val len = e - s
        if (len == 6 && (s until e).any { (data[it].toInt() and 0xFF) !in 0x20..0x7E }) {
            return (s until e).joinToString(":") { "%02X".format(data[it].toInt() and 0xFF) }
        }
        val printable = (s until e).all { val c = data[it].toInt() and 0xFF; c in 0x20..0x7E || c == 0x0A || c == 0x0D || c == 0x09 }
        return if (printable) String(data, s, len, StandardCharsets.UTF_8) else (s until e).joinToString(" ") { "%02X".format(data[it].toInt() and 0xFF) }
    }

    private fun formatTimeticks(ticks: Long): String {
        val sec = ticks / 100L; val h = sec / 3600; val m = (sec % 3600) / 60; val rs = sec % 60
        return "${h}h ${m}m ${rs}s ($ticks)"
    }

    private fun encodePdu(pduTag: Int, requestId: Int, oids: List<String>): ByteArray {
        val vbs = ByteArrayOutputStream()
        for (oid in oids) {
            val vb = ByteArrayOutputStream().apply {
                writeTlv(0x06, encodeOid(oid)); write(byteArrayOf(0x05, 0x00))
            }.toByteArray()
            vbs.writeTlv(0x30, vb)
        }
        val body = ByteArrayOutputStream().apply {
            writeTlv(0x02, encodeInt(requestId)); writeTlv(0x02, byteArrayOf(0)); writeTlv(0x02, byteArrayOf(0)); writeTlv(0x30, vbs.toByteArray())
        }.toByteArray()
        return ByteArrayOutputStream().apply { writeTlv(pduTag, body) }.toByteArray()
    }

    private fun encodeHeaderData(msgId: Int, msgFlags: Int): ByteArray {
        val b = ByteArrayOutputStream().apply {
            writeTlv(0x02, encodeInt(msgId)); writeTlv(0x02, encodeInt(MAX_PACKET_BYTES))
            writeTlv(0x04, byteArrayOf(msgFlags.toByte())); writeTlv(0x02, encodeInt(3))
        }.toByteArray()
        return ByteArrayOutputStream().apply { writeTlv(0x30, b) }.toByteArray()
    }

    private fun encodeUsmParams(engId: ByteArray, boots: Int, time: Int, user: String, auth: ByteArray, priv: ByteArray): ByteArray {
        val b = ByteArrayOutputStream().apply {
            writeTlv(0x04, engId); writeTlv(0x02, encodeInt(boots)); writeTlv(0x02, encodeInt(time))
            writeTlv(0x04, user.toByteArray(StandardCharsets.US_ASCII)); writeTlv(0x04, auth); writeTlv(0x04, priv)
        }.toByteArray()
        return ByteArrayOutputStream().apply { writeTlv(0x30, b) }.toByteArray()
    }

    private fun encodeScopedPdu(engineId: ByteArray, pdu: ByteArray): ByteArray {
        val b = ByteArrayOutputStream().apply { writeTlv(0x04, engineId); writeTlv(0x04, ByteArray(0)); write(pdu) }.toByteArray()
        return ByteArrayOutputStream().apply { writeTlv(0x30, b) }.toByteArray()
    }

    private fun encodeOid(oid: String): ByteArray {
        val arcs = SnmpMibDictionary.parseOid(oid)
        val out = ByteArrayOutputStream()
        writeBase128(out, arcs[0] * 40 + arcs[1])
        for (i in 2 until arcs.size) writeBase128(out, arcs[i])
        return out.toByteArray()
    }

    private fun writeBase128(out: ByteArrayOutputStream, value: Int) {
        var v = value
        val tmp = IntArray(6); var n = 0
        do { tmp[n++] = v and 0x7F; v = v ushr 7 } while (v != 0)
        for (i in n - 1 downTo 0) out.write(if (i > 0) tmp[i] or 0x80 else tmp[i])
    }

    private fun decodeOid(data: ByteArray, s: Int, e: Int): String? {
        if (s >= e) return null
        val arcs = ArrayList<Int>()
        var i = s
        while (i < e) {
            var v = 0; var cont = true
            while (cont && i < e) {
                val b = data[i++].toInt() and 0xFF
                v = (v shl 7) or (b and 0x7F); cont = (b and 0x80) != 0
            }
            if (arcs.isEmpty()) {
                val a0 = minOf(2, v / 40); arcs.add(a0); arcs.add(v - a0 * 40)
            } else arcs.add(v)
        }
        return arcs.joinToString(".")
    }

    private fun encodeInt(v: Int): ByteArray = ByteBuffer.allocate(4).putInt(v).array().let { b ->
        var i = 0
        while (i < 3 && ((b[i].toInt() == 0 && b[i + 1] >= 0) || (b[i].toInt() == -1 && b[i + 1] < 0))) i++
        b.copyOfRange(i, 4)
    }

    private fun ByteArrayOutputStream.writeTlv(tag: Int, value: ByteArray) {
        write(tag); val len = value.size
        when { len < 0x80 -> write(len); len <= 0xFF -> { write(0x81); write(len) }; else -> { write(0x82); write((len ushr 8) and 0xFF); write(len and 0xFF) } }
        write(value)
    }
    private data class Tlv(val tag: Int, val vs: Int, val len: Int) { val ve: Int get() = vs + len; val next: Int get() = vs + len }
    private fun readTlv(data: ByteArray, off: Int, limit: Int): Tlv? {
        if (off + 2 > limit) return null
        val tag = data[off].toInt() and 0xFF; val lb = data[off + 1].toInt() and 0xFF; var pos = off + 2
        val len = if ((lb and 0x80) == 0) lb else {
            val nb = lb and 0x7F; if (nb !in 1..3 || pos + nb > limit) return null
            var acc = 0; repeat(nb) { acc = (acc shl 8) or (data[pos++].toInt() and 0xFF) }; acc
        }
        return if (pos + len > limit || len < 0) null else Tlv(tag, pos, len)
    }
    private fun readInt(data: ByteArray, tlv: Tlv): Int = readUnsignedLong(data, tlv).toInt()
    private fun readUnsignedLong(data: ByteArray, tlv: Tlv): Long {
        var r = 0L; for (i in tlv.vs until tlv.ve) r = (r shl 8) or (data[i].toLong() and 0xFF); return r
    }
    private fun findSubArray(haystack: ByteArray, needle: ByteArray): Int =
        if (needle.isEmpty()) -1 else (0..haystack.size - needle.size).firstOrNull { i -> needle.indices.all { haystack[i + it] == needle[it] } } ?: -1
}

fun interface SnmpUdpTransport {
    suspend fun sendReceive(host: String, port: Int, payload: ByteArray, timeoutMs: Int): ByteArray?
}

class DefaultSnmpUdpTransport(private val dispatchers: DispatcherProvider = DefaultDispatcherProvider) : SnmpUdpTransport {
    override suspend fun sendReceive(host: String, port: Int, payload: ByteArray, timeoutMs: Int): ByteArray? =
        withContext(dispatchers.io) {
            runCatching {
                DatagramSocket().use { sock ->
                    sock.soTimeout = timeoutMs.coerceIn(300, 10_000)
                    val addr = InetAddress.getByName(host.trim())
                    sock.send(DatagramPacket(payload, payload.size, addr, port))
                    val buf = ByteArray(SnmpBerCodec.MAX_PACKET_BYTES)
                    val resp = DatagramPacket(buf, buf.size)
                    sock.receive(resp)
                    buf.copyOf(resp.length)
                }
            }.getOrNull()
        }
}

/** Async SNMP v1/v2c/v3 browser engine supporting `GET`, bounded `WALK`, and custom OIDs. */
class SnmpMibBrowserEngine(
    private val transport: SnmpUdpTransport = DefaultSnmpUdpTransport(),
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider
) {
    private var nextId = 1

    suspend fun get(target: SnmpTarget, oids: List<String>): SnmpQueryResult {
        val valid = oids.map { it.trim().removePrefix(".") }.filter { SnmpMibDictionary.isValidOid(it) }
        if (valid.isEmpty()) return SnmpQueryResult(emptyList(), errorStatus = -1, errorMessage = "No valid OIDs")
        val t0 = System.currentTimeMillis()
        val pdu = exchange(target, SnmpBerCodec.PDU_GET, valid)
            ?: return SnmpQueryResult(emptyList(), errorStatus = -2, errorMessage = "SNMP timeout or auth failure", latencyMs = System.currentTimeMillis() - t0)
        return SnmpQueryResult(pdu.varBinds, pdu.errorStatus, if (pdu.errorStatus != 0) "SNMP errorStatus=${pdu.errorStatus}" else null, System.currentTimeMillis() - t0)
    }

    fun walk(target: SnmpTarget, rootOid: String, maxEntries: Int = 128): Flow<SnmpVarBind> = flow {
        val root = rootOid.trim().removePrefix(".")
        if (!SnmpMibDictionary.isValidOid(root)) return@flow
        var current = root
        val limit = maxEntries.coerceIn(1, 512)
        var emitted = 0
        while (emitted < limit) {
            val pdu = exchange(target, SnmpBerCodec.PDU_GET_NEXT, listOf(current)) ?: break
            val vb = pdu.varBinds.firstOrNull() ?: break
            if (vb.valueType == SnmpValueType.END_OF_MIB_VIEW) break
            if (!vb.oid.startsWith("$root.") && vb.oid != root) break
            if (SnmpMibDictionary.compareOid(vb.oid, current) <= 0) break // anti-loop guard
            emit(vb)
            current = vb.oid
            emitted++
        }
    }.flowOn(dispatchers.io)

    private suspend fun exchange(target: SnmpTarget, pduTag: Int, oids: List<String>): SnmpBerCodec.DecodedPdu? {
        val attempts = (target.retries + 1).coerceIn(1, 4)
        repeat(attempts) {
            val reqId = nextId++
            val packet = if (target.version == SnmpVersion.V3) {
                val discResp = transport.sendReceive(target.host, target.port, SnmpBerCodec.buildV3DiscoveryPacket(reqId, reqId), target.timeoutMs) ?: return@repeat
                val disc = SnmpBerCodec.decodeResponse(discResp) ?: return@repeat
                SnmpBerCodec.buildV3Packet(target, nextId++, nextId++, pduTag, oids, disc.engineId, disc.engineBoots, disc.engineTime)
            } else {
                SnmpBerCodec.buildV1V2cPacket(target.version, target.community, pduTag, reqId, oids)
            }
            val resp = transport.sendReceive(target.host, target.port, packet, target.timeoutMs) ?: return@repeat
            SnmpBerCodec.decodeResponse(resp, resp.size, if (target.version == SnmpVersion.V3) target else null)?.let { return it }
        }
        return null
    }
}
