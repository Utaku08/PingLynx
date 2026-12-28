package com.example.wiprober.engine.tools

import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext

/** Compatibility alias preserving `:app` references to `SnmpMibBrowserEngine`. */
typealias SnmpMibBrowserEngine = SnmpMibEngine

fun interface SnmpUdpTransport {
    suspend fun sendReceive(host: String, port: Int, payload: ByteArray, timeoutMs: Int): ByteArray?
}

class DefaultSnmpUdpTransport(
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider
) : SnmpUdpTransport {
    override suspend fun sendReceive(host: String, port: Int, payload: ByteArray, timeoutMs: Int): ByteArray? =
        withContext(dispatchers.io) {
            runCatching {
                DatagramSocket().use { sock ->
                    sock.soTimeout = timeoutMs.coerceIn(200, 5_000)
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
class SnmpMibEngine(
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
            if (SnmpMibDictionary.compareOid(vb.oid, current) <= 0) break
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
