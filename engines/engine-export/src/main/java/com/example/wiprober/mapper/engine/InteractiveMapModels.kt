package com.example.wiprober.mapper.engine

import com.example.wiprober.engine.mapper.SitePhotoPin
import com.example.wiprober.engine.predictive.PlacedAp
import com.example.wiprober.engine.predictive.WallSegment
import com.example.wiprober.engine.roaming.RoamDropEvent
import com.example.wiprober.engine.security.AuditApObservation
import com.example.wiprober.engine.security.KnownNetworkPolicy
import com.example.wiprober.engine.security.Point2F
import com.example.wiprober.engine.security.SecurityAuditReport

/** Input bundle for RFC 7946 GeoJSON and self-contained offline HTML report generation. */
data class MapExportInput(
    val sessionId: String,
    val samples: List<SessionSampleRecord>,
    val anchors: List<GeoAnchor> = emptyList(),
    val summary: SessionSummary? = null,
    val idwConfig: IdwConfig = IdwConfig(),
    val locatorConfig: ApLocatorConfig = ApLocatorConfig(),
    val generatedAtMs: Long = System.currentTimeMillis(),
    val settings: MapperSettings = MapperSettings(),
    val roamingEvents: List<RoamingEvent> = emptyList(),
    val preflight: PreflightReport? = null,
    val vendorLookup: ((String) -> String?)? = null,
    val precomputedStructured: StructuredReportOutput? = null,
    val photoPins: List<SitePhotoPin> = emptyList(),
    val roamDropEvents: List<RoamDropEvent> = emptyList(),
    val deltaGrid: HeatmapGrid? = null,
    val securityReport: SecurityAuditReport? = null,
    val auditObservations: List<AuditApObservation> = emptyList(),
    val knownPolicies: List<KnownNetworkPolicy> = emptyList(),
    val perimeterPolygon: List<Point2F> = emptyList(),
    val predictiveWalls: List<WallSegment> = emptyList(),
    val placedVirtualAps: List<PlacedAp> = emptyList(),
    val detectedWalls: List<WallSegment> = emptyList(),
    val autoGnssOrigin: GeoAnchor? = null
)

/** Generated export artifacts and summary counts. */
data class MapExportResult(
    val geoJson: String,
    val html: String,
    val anchored: Boolean,
    val featureCount: Int,
    val apCount: Int,
    val deadzoneCount: Int
)
