package com.example.wiprober.data.db

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.util.WeakHashMap

/**
 * DAO implementations for Network Guard and BLE sighting persistence.
 * Tables are created strictly inside [AppDatabase.onCreate] / [AppDatabase.onUpgrade] (v3).
 */
private class NetworkGuardStore(private val db: AppDatabase) {
    val knownTick = MutableStateFlow(0L)
    val eventTick = MutableStateFlow(0L)
    val bleTick = MutableStateFlow(0L)

    val knownDao: KnownDeviceDao = object : KnownDeviceDao {
        override suspend fun upsert(device: KnownDevice) = upsertAll(listOf(device))
        override suspend fun upsertAll(devices: List<KnownDevice>) = withContext(db.dispatchers.io) {
            if (devices.isEmpty()) return@withContext
            val wrote = db.safeWrite("knownDevice.upsertAll", false) { sqlDb ->
                sqlDb.beginTransactionNonExclusive()
                try {
                    for (d in devices) {
                        if (NetworkGuardCodecs.normalizeMacOrKey(d.mac).isEmpty()) continue
                        sqlDb.insertWithOnConflict(NetworkGuardSchema.TABLE_KNOWN_DEVICES, null, d.toContentValues(), SQLiteDatabase.CONFLICT_REPLACE)
                    }
                    sqlDb.setTransactionSuccessful()
                    true
                } finally {
                    sqlDb.endTransaction()
                }
            }
            if (wrote) db.bump(knownTick)
        }

        override suspend fun getBySsid(ssid: String, limit: Int): List<KnownDevice> =
            withContext(db.dispatchers.io) { queryBySsid(ssid, limit) }

        override fun observeBySsid(ssid: String, limit: Int): Flow<List<KnownDevice>> =
            knownTick.map { queryBySsid(ssid, limit) }.flowOn(db.dispatchers.io)

        override suspend fun getByKey(ssid: String, mac: String): KnownDevice? = withContext(db.dispatchers.io) {
            db.safeRead("knownDevice.getByKey", null) { sqlDb ->
                sqlDb.query(
                    NetworkGuardSchema.TABLE_KNOWN_DEVICES, null,
                    "${NetworkGuardSchema.COL_SSID} = ? AND ${NetworkGuardSchema.COL_MAC} = ?",
                    arrayOf(NetworkGuardCodecs.normalizeSsid(ssid), NetworkGuardCodecs.normalizeMacOrKey(mac)),
                    null, null, null, "1"
                ).use { c -> if (c.moveToFirst()) c.toKnownDevice() else null }
            }
        }

        override suspend fun setTrust(ssid: String, mac: String, trust: KnownDeviceTrust, watched: Boolean): Int =
            withContext(db.dispatchers.io) {
                val rows = db.safeWrite("knownDevice.setTrust", 0) { sqlDb ->
                    val cv = ContentValues().apply {
                        put(NetworkGuardSchema.COL_TRUST, trust.name)
                        put(NetworkGuardSchema.COL_WATCHED, if (watched) 1 else 0)
                    }
                    sqlDb.update(
                        NetworkGuardSchema.TABLE_KNOWN_DEVICES, cv,
                        "${NetworkGuardSchema.COL_SSID} = ? AND ${NetworkGuardSchema.COL_MAC} = ?",
                        arrayOf(NetworkGuardCodecs.normalizeSsid(ssid), NetworkGuardCodecs.normalizeMacOrKey(mac))
                    )
                }
                if (rows > 0) db.bump(knownTick)
                rows
            }

        override suspend fun pruneOlderThan(cutoffMs: Long): Int = withContext(db.dispatchers.io) {
            val rows = db.safeWrite("knownDevice.prune", 0) { sqlDb ->
                sqlDb.delete(
                    NetworkGuardSchema.TABLE_KNOWN_DEVICES,
                    "${NetworkGuardSchema.COL_LAST_SEEN_TS} < ? AND ${NetworkGuardSchema.COL_WATCHED} = 0",
                    arrayOf(cutoffMs.toString())
                )
            }
            if (rows > 0) db.bump(knownTick)
            rows
        }

        override suspend fun clearAll() = withContext(db.dispatchers.io) {
            db.safeWrite("knownDevice.clear", 0) { sqlDb ->
                sqlDb.delete(NetworkGuardSchema.TABLE_KNOWN_DEVICES, null, null)
            }
            db.bump(knownTick)
        }

        private fun queryBySsid(ssid: String, limit: Int): List<KnownDevice> =
            db.safeRead("knownDevice.queryBySsid", emptyList()) { sqlDb ->
                val out = ArrayList<KnownDevice>()
                sqlDb.query(
                    NetworkGuardSchema.TABLE_KNOWN_DEVICES, null, "${NetworkGuardSchema.COL_SSID} = ?",
                    arrayOf(NetworkGuardCodecs.normalizeSsid(ssid)), null, null,
                    "${NetworkGuardSchema.COL_IS_ONLINE} DESC, ${NetworkGuardSchema.COL_LAST_SEEN_TS} DESC",
                    db.clampLimit(limit).toString()
                ).use { c -> while (c.moveToNext()) out.add(c.toKnownDevice()) }
                out
            }
    }

    val eventDao: NetworkGuardEventDao = object : NetworkGuardEventDao {
        override suspend fun insert(event: NetworkGuardEvent): Long = withContext(db.dispatchers.io) {
            val id = db.safeWrite("guardEvent.insert", -1L) { sqlDb ->
                sqlDb.insert(NetworkGuardSchema.TABLE_GUARD_EVENTS, null, event.toContentValues())
            }
            if (id >= 0L) db.bump(eventTick)
            id
        }

        override suspend fun insertAll(events: List<NetworkGuardEvent>): Int = withContext(db.dispatchers.io) {
            if (events.isEmpty()) return@withContext 0
            val count = db.safeWrite("guardEvent.insertAll", 0) { sqlDb ->
                var inserted = 0
                sqlDb.beginTransactionNonExclusive()
                try {
                    for (ev in events) {
                        if (sqlDb.insert(NetworkGuardSchema.TABLE_GUARD_EVENTS, null, ev.toContentValues()) >= 0L) inserted++
                    }
                    sqlDb.setTransactionSuccessful()
                    inserted
                } finally {
                    sqlDb.endTransaction()
                }
            }
            if (count > 0) db.bump(eventTick)
            count
        }

        override suspend fun getRecent(limit: Int): List<NetworkGuardEvent> = withContext(db.dispatchers.io) { queryRecent(limit) }

        override fun observeRecent(limit: Int): Flow<List<NetworkGuardEvent>> =
            eventTick.map { queryRecent(limit) }.flowOn(db.dispatchers.io)

        override suspend fun acknowledge(id: Long): Int = withContext(db.dispatchers.io) {
            val rows = db.safeWrite("guardEvent.ack", 0) { sqlDb ->
                val cv = ContentValues().apply { put(NetworkGuardSchema.COL_ACKNOWLEDGED, 1) }
                sqlDb.update(NetworkGuardSchema.TABLE_GUARD_EVENTS, cv, "${NetworkGuardSchema.COL_ID} = ?", arrayOf(id.toString()))
            }
            if (rows > 0) db.bump(eventTick)
            rows
        }

        override suspend fun pruneOlderThan(cutoffMs: Long): Int = withContext(db.dispatchers.io) {
            val rows = db.safeWrite("guardEvent.prune", 0) { sqlDb ->
                sqlDb.delete(NetworkGuardSchema.TABLE_GUARD_EVENTS, "${NetworkGuardSchema.COL_TIMESTAMP_MS} < ?", arrayOf(cutoffMs.toString()))
            }
            if (rows > 0) db.bump(eventTick)
            rows
        }

        override suspend fun clearAll() = withContext(db.dispatchers.io) {
            db.safeWrite("guardEvent.clear", 0) { sqlDb ->
                sqlDb.delete(NetworkGuardSchema.TABLE_GUARD_EVENTS, null, null)
            }
            db.bump(eventTick)
        }

        private fun queryRecent(limit: Int): List<NetworkGuardEvent> = db.safeRead("guardEvent.query", emptyList()) { sqlDb ->
            val out = ArrayList<NetworkGuardEvent>()
            sqlDb.query(
                NetworkGuardSchema.TABLE_GUARD_EVENTS, null, null, null, null, null,
                "${NetworkGuardSchema.COL_TIMESTAMP_MS} DESC, ${NetworkGuardSchema.COL_ID} DESC",
                db.clampLimit(limit).toString()
            ).use { c -> while (c.moveToNext()) out.add(c.toGuardEvent()) }
            out
        }
    }

    val bleDao: BleSightingHistoryDao = object : BleSightingHistoryDao {
        override suspend fun insert(sighting: BleSightingHistory): Long = withContext(db.dispatchers.io) {
            val id = db.safeWrite("bleSighting.insert", -1L) { sqlDb ->
                sqlDb.insert(NetworkGuardSchema.TABLE_BLE_SIGHTINGS, null, sighting.toContentValues())
            }
            if (id >= 0L) db.bump(bleTick)
            id
        }

        override suspend fun getByTracker(trackerKey: String, sinceMs: Long, limit: Int): List<BleSightingHistory> =
            withContext(db.dispatchers.io) {
                db.safeRead("bleSighting.getByTracker", emptyList()) { sqlDb ->
                    val out = ArrayList<BleSightingHistory>()
                    sqlDb.query(
                        NetworkGuardSchema.TABLE_BLE_SIGHTINGS, null,
                        "${NetworkGuardSchema.COL_TRACKER_KEY} = ? AND ${NetworkGuardSchema.COL_TIMESTAMP_MS} >= ?",
                        arrayOf(trackerKey.trim().take(64), sinceMs.toString()), null, null,
                        "${NetworkGuardSchema.COL_TIMESTAMP_MS} ASC", db.clampLimit(limit).toString()
                    ).use { c -> while (c.moveToNext()) out.add(c.toBleSighting()) }
                    out
                }
            }

        override suspend fun getRecent(sinceMs: Long, limit: Int): List<BleSightingHistory> =
            withContext(db.dispatchers.io) { queryRecent(sinceMs, limit) }

        override fun observeRecent(sinceMs: Long, limit: Int): Flow<List<BleSightingHistory>> =
            bleTick.map { queryRecent(sinceMs, limit) }.flowOn(db.dispatchers.io)

        override suspend fun pruneOlderThan(cutoffMs: Long): Int = withContext(db.dispatchers.io) {
            val rows = db.safeWrite("bleSighting.prune", 0) { sqlDb ->
                sqlDb.delete(NetworkGuardSchema.TABLE_BLE_SIGHTINGS, "${NetworkGuardSchema.COL_TIMESTAMP_MS} < ?", arrayOf(cutoffMs.toString()))
            }
            if (rows > 0) db.bump(bleTick)
            rows
        }

        override suspend fun clearAll() = withContext(db.dispatchers.io) {
            db.safeWrite("bleSighting.clear", 0) { sqlDb ->
                sqlDb.delete(NetworkGuardSchema.TABLE_BLE_SIGHTINGS, null, null)
            }
            db.bump(bleTick)
        }

        private fun queryRecent(sinceMs: Long, limit: Int): List<BleSightingHistory> =
            db.safeRead("bleSighting.queryRecent", emptyList()) { sqlDb ->
                val out = ArrayList<BleSightingHistory>()
                sqlDb.query(
                    NetworkGuardSchema.TABLE_BLE_SIGHTINGS, null,
                    "${NetworkGuardSchema.COL_TIMESTAMP_MS} >= ?", arrayOf(sinceMs.toString()), null, null,
                    "${NetworkGuardSchema.COL_TIMESTAMP_MS} DESC", db.clampLimit(limit).toString()
                ).use { c -> while (c.moveToNext()) out.add(c.toBleSighting()) }
                out
            }
    }
}

private val guardStores = WeakHashMap<AppDatabase, NetworkGuardStore>()
private fun AppDatabase.guardStore(): NetworkGuardStore = synchronized(guardStores) {
    guardStores.getOrPut(this) { NetworkGuardStore(this) }
}

fun AppDatabase.knownDeviceDao(): KnownDeviceDao = guardStore().knownDao
fun AppDatabase.networkGuardEventDao(): NetworkGuardEventDao = guardStore().eventDao
fun AppDatabase.bleSightingHistoryDao(): BleSightingHistoryDao = guardStore().bleDao

private fun KnownDevice.toContentValues() = ContentValues().apply {
    put(NetworkGuardSchema.COL_SSID, NetworkGuardCodecs.normalizeSsid(ssid))
    put(NetworkGuardSchema.COL_MAC, NetworkGuardCodecs.normalizeMacOrKey(mac))
    put(NetworkGuardSchema.COL_LAST_IP, lastIp.trim().take(64))
    put(NetworkGuardSchema.COL_HOSTNAME, hostname.trim().take(253))
    put(NetworkGuardSchema.COL_VENDOR, vendor.trim().take(96))
    put(NetworkGuardSchema.COL_DEVICE_TYPE, deviceType.trim().take(48))
    put(NetworkGuardSchema.COL_CONFIDENCE, confidencePercent.coerceIn(0, 100))
    put(NetworkGuardSchema.COL_TRUST, trust.name)
    put(NetworkGuardSchema.COL_WATCHED, if (watched) 1 else 0)
    put(NetworkGuardSchema.COL_IS_ONLINE, if (isOnline) 1 else 0)
    put(NetworkGuardSchema.COL_FIRST_SEEN_TS, firstSeenTs)
    put(NetworkGuardSchema.COL_LAST_SEEN_TS, lastSeenTs)
    put(NetworkGuardSchema.COL_SEEN_COUNT, seenCount.coerceAtLeast(1))
    put(NetworkGuardSchema.COL_CUSTOM_LABEL, customLabel.trim().take(96))
}

private fun NetworkGuardEvent.toContentValues() = ContentValues().apply {
    put(NetworkGuardSchema.COL_SSID, NetworkGuardCodecs.normalizeSsid(ssid))
    put(NetworkGuardSchema.COL_DEVICE_MAC, NetworkGuardCodecs.normalizeMacOrKey(deviceMac))
    put(NetworkGuardSchema.COL_DEVICE_IP, deviceIp.trim().take(64))
    put(NetworkGuardSchema.COL_EVENT_TYPE, eventType.name)
    put(NetworkGuardSchema.COL_SEVERITY, severity.name)
    put(NetworkGuardSchema.COL_TITLE, title.trim().take(128))
    put(NetworkGuardSchema.COL_DETAILS, details.trim().take(256))
    put(NetworkGuardSchema.COL_TIMESTAMP_MS, timestampMs)
    put(NetworkGuardSchema.COL_ACKNOWLEDGED, if (acknowledged) 1 else 0)
}

private fun BleSightingHistory.toContentValues() = ContentValues().apply {
    put(NetworkGuardSchema.COL_TRACKER_KEY, trackerKey.trim().take(64))
    put(NetworkGuardSchema.COL_TRACKER_BRAND, trackerBrand.trim().take(48))
    put(NetworkGuardSchema.COL_MAC_ADDRESS, NetworkGuardCodecs.normalizeMacOrKey(macAddress))
    put(NetworkGuardSchema.COL_RSSI_DBM, rssiDbm.coerceIn(-127, 20))
    put(NetworkGuardSchema.COL_PROXIMITY_SCORE, proximityScore.coerceIn(0, 100))
    put(NetworkGuardSchema.COL_LOCATION_BUCKET, locationBucket.trim().take(64))
    put(NetworkGuardSchema.COL_TIMESTAMP_MS, timestampMs)
}

private fun Cursor.toKnownDevice() = KnownDevice(
    mac = getString(getColumnIndexOrThrow(NetworkGuardSchema.COL_MAC)).orEmpty(),
    ssid = getString(getColumnIndexOrThrow(NetworkGuardSchema.COL_SSID)).orEmpty(),
    lastIp = getString(getColumnIndexOrThrow(NetworkGuardSchema.COL_LAST_IP)).orEmpty(),
    hostname = getString(getColumnIndexOrThrow(NetworkGuardSchema.COL_HOSTNAME)).orEmpty(),
    vendor = getString(getColumnIndexOrThrow(NetworkGuardSchema.COL_VENDOR)).orEmpty(),
    deviceType = getString(getColumnIndexOrThrow(NetworkGuardSchema.COL_DEVICE_TYPE)).orEmpty(),
    confidencePercent = getInt(getColumnIndexOrThrow(NetworkGuardSchema.COL_CONFIDENCE)),
    trust = NetworkGuardCodecs.parseTrust(getString(getColumnIndexOrThrow(NetworkGuardSchema.COL_TRUST))),
    watched = getInt(getColumnIndexOrThrow(NetworkGuardSchema.COL_WATCHED)) != 0,
    isOnline = getInt(getColumnIndexOrThrow(NetworkGuardSchema.COL_IS_ONLINE)) != 0,
    firstSeenTs = getLong(getColumnIndexOrThrow(NetworkGuardSchema.COL_FIRST_SEEN_TS)),
    lastSeenTs = getLong(getColumnIndexOrThrow(NetworkGuardSchema.COL_LAST_SEEN_TS)),
    seenCount = getInt(getColumnIndexOrThrow(NetworkGuardSchema.COL_SEEN_COUNT)),
    customLabel = getString(getColumnIndexOrThrow(NetworkGuardSchema.COL_CUSTOM_LABEL)).orEmpty()
)

private fun Cursor.toGuardEvent() = NetworkGuardEvent(
    id = getLong(getColumnIndexOrThrow(NetworkGuardSchema.COL_ID)),
    ssid = getString(getColumnIndexOrThrow(NetworkGuardSchema.COL_SSID)).orEmpty(),
    deviceMac = getString(getColumnIndexOrThrow(NetworkGuardSchema.COL_DEVICE_MAC)).orEmpty(),
    deviceIp = getString(getColumnIndexOrThrow(NetworkGuardSchema.COL_DEVICE_IP)).orEmpty(),
    eventType = NetworkGuardCodecs.parseEventType(getString(getColumnIndexOrThrow(NetworkGuardSchema.COL_EVENT_TYPE))),
    severity = NetworkGuardCodecs.parseSeverity(getString(getColumnIndexOrThrow(NetworkGuardSchema.COL_SEVERITY))),
    title = getString(getColumnIndexOrThrow(NetworkGuardSchema.COL_TITLE)).orEmpty(),
    details = getString(getColumnIndexOrThrow(NetworkGuardSchema.COL_DETAILS)).orEmpty(),
    timestampMs = getLong(getColumnIndexOrThrow(NetworkGuardSchema.COL_TIMESTAMP_MS)),
    acknowledged = getInt(getColumnIndexOrThrow(NetworkGuardSchema.COL_ACKNOWLEDGED)) != 0
)

private fun Cursor.toBleSighting() = BleSightingHistory(
    id = getLong(getColumnIndexOrThrow(NetworkGuardSchema.COL_ID)),
    trackerKey = getString(getColumnIndexOrThrow(NetworkGuardSchema.COL_TRACKER_KEY)).orEmpty(),
    trackerBrand = getString(getColumnIndexOrThrow(NetworkGuardSchema.COL_TRACKER_BRAND)).orEmpty(),
    macAddress = getString(getColumnIndexOrThrow(NetworkGuardSchema.COL_MAC_ADDRESS)).orEmpty(),
    rssiDbm = getInt(getColumnIndexOrThrow(NetworkGuardSchema.COL_RSSI_DBM)),
    proximityScore = getInt(getColumnIndexOrThrow(NetworkGuardSchema.COL_PROXIMITY_SCORE)),
    locationBucket = getString(getColumnIndexOrThrow(NetworkGuardSchema.COL_LOCATION_BUCKET)).orEmpty(),
    timestampMs = getLong(getColumnIndexOrThrow(NetworkGuardSchema.COL_TIMESTAMP_MS))
)
