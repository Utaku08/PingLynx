package com.example.wiprober.engine.security

import com.example.wiprober.engine.bus.BusWifiSnapshot

/** EngineBus adapter mapping M1 [BusWifiSnapshot] observations into [AuditApObservation]s. */
fun AuditApObservation.Companion.fromBusWifiSnapshot(snapshot: BusWifiSnapshot): List<AuditApObservation> =
    snapshot.observations.map { fromWifiObservation(it) }
