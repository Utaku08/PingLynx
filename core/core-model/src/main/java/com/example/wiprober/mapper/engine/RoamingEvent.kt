package com.example.wiprober.mapper.engine

/** Recorded AP transition with observed latency and drop status. */
data class RoamingEvent(
    val timestampMs: Long,
    val fromBssid: String,
    val toBssid: String,
    val ssid: String,
    val latencyMs: Long,
    val dropped: Boolean,
    val fromRssiDbm: Int,
    val toRssiDbm: Int
)
