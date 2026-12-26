package com.example.wiprober.mapper.engine

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sqrt

/** Local floor-plan or PDR coordinate in arbitrary consistent linear units (typically meters). */
data class LocalPoint(val x: Double, val y: Double)

/** Geographic WGS84 latitude/longitude coordinate in decimal degrees. */
data class GeoPoint(val latitude: Double, val longitude: Double)

/** Pairing of a local indoor coordinate with an outdoor GPS anchor fix. */
data class GeoAnchor(
    val localX: Double,
    val localY: Double,
    val latitude: Double,
    val longitude: Double
) {
    init {
        require(localX.isFinite() && localY.isFinite()) { "GeoAnchor local coordinates must be finite" }
        require(latitude.isFinite() && latitude in -89.9..89.9) { "GeoAnchor latitude must be in -89.9..89.9" }
        require(longitude.isFinite() && longitude in -180.0..180.0) { "GeoAnchor longitude must be in -180.0..180.0" }
    }
}

/** Solver mode selected from anchor count. */
enum class AffineFitMode { SIMILARITY_2PT, AFFINE_LSQ }

/**
 * Pure-Kotlin MIT 2-to-N anchor least-squares affine transform mapping local indoor
 * coordinates `(localX, localY)` <-> WGS84 `(latitude, longitude)` via a local metric ENU plane.
 */
class GeoAffineTransform private constructor(
    val mode: AffineFitMode,
    val anchorCount: Int,
    val rmseMeters: Double,
    val refLatitude: Double,
    val refLongitude: Double,
    private val m00: Double,
    private val m01: Double,
    private val m10: Double,
    private val m11: Double,
    private val tx: Double,
    private val ty: Double,
    private val inv00: Double,
    private val inv01: Double,
    private val inv10: Double,
    private val inv11: Double
) {
    private val cosRefLat = cos(Math.toRadians(refLatitude))

    fun localToGeo(localX: Double, localY: Double): GeoPoint {
        require(localX.isFinite() && localY.isFinite()) { "local coordinates must be finite" }
        val eastM = m00 * localX + m01 * localY + tx
        val northM = m10 * localX + m11 * localY + ty
        return GeoPoint(
            latitude = refLatitude + Math.toDegrees(northM / EARTH_RADIUS_METERS),
            longitude = refLongitude + Math.toDegrees(eastM / (EARTH_RADIUS_METERS * cosRefLat))
        )
    }

    fun localToGeo(point: LocalPoint): GeoPoint = localToGeo(point.x, point.y)

    fun geoToLocal(latitude: Double, longitude: Double): LocalPoint {
        require(latitude.isFinite() && longitude.isFinite()) { "geo coordinates must be finite" }
        val de = Math.toRadians(longitude - refLongitude) * EARTH_RADIUS_METERS * cosRefLat - tx
        val dn = Math.toRadians(latitude - refLatitude) * EARTH_RADIUS_METERS - ty
        return LocalPoint(x = inv00 * de + inv01 * dn, y = inv10 * de + inv11 * dn)
    }

    fun geoToLocal(point: GeoPoint): LocalPoint = geoToLocal(point.latitude, point.longitude)

    fun isWithinTolerance(maxRmseMeters: Double): Boolean =
        rmseMeters.isFinite() && maxRmseMeters.isFinite() && maxRmseMeters >= 0.0 && rmseMeters <= maxRmseMeters

    fun isWithinTolerance(settings: MapperSettings): Boolean =
        isWithinTolerance(settings.affineRmseToleranceM)

    fun scaleMetersPerUnit(): Double = 0.5 * (hypot(m00, m10) + hypot(m01, m11))

    fun headingOffsetRad(): Double = atan2(m01, m11)

    companion object {
        private const val EARTH_RADIUS_METERS = 6_378_137.0
        private const val SINGULARITY_EPS = 1e-9

        fun fitValidated(anchors: List<GeoAnchor>, maxRmseMeters: Double): Result<GeoAffineTransform> =
            runCatching { fit(anchors) }.mapCatching { tx ->
                check(tx.isWithinTolerance(maxRmseMeters)) {
                    "Affine fit RMSE ${tx.rmseMeters}m exceeds tolerance ${maxRmseMeters}m"
                }
                tx
            }

        fun fitValidated(anchors: List<GeoAnchor>, settings: MapperSettings): Result<GeoAffineTransform> =
            fitValidated(anchors, settings.affineRmseToleranceM)

        fun fit(anchors: List<GeoAnchor>): GeoAffineTransform {
            require(anchors.size >= 2) { "At least 2 GeoAnchors are required" }
            val count = anchors.size
            val n = count.toDouble()
            var sumLat = 0.0; var sumLon = 0.0; var sumX = 0.0; var sumY = 0.0
            for (i in 0 until count) {
                val a = anchors[i]
                sumLat += a.latitude; sumLon += a.longitude; sumX += a.localX; sumY += a.localY
            }
            val refLat = sumLat / n; val refLon = sumLon / n
            val meanX = sumX / n; val meanY = sumY / n
            val cosRefLat = cos(Math.toRadians(refLat))
            require(abs(cosRefLat) > SINGULARITY_EPS) { "Anchors are too close to a pole" }

            val east = DoubleArray(count)
            val north = DoubleArray(count)
            var sumE = 0.0; var sumN = 0.0
            for (i in 0 until count) {
                val e = Math.toRadians(anchors[i].longitude - refLon) * EARTH_RADIUS_METERS * cosRefLat
                val nr = Math.toRadians(anchors[i].latitude - refLat) * EARTH_RADIUS_METERS
                east[i] = e; north[i] = nr; sumE += e; sumN += nr
            }
            val meanE = sumE / n; val meanN = sumN / n

            val mode: AffineFitMode
            val m00: Double; val m01: Double; val m10: Double; val m11: Double

            if (count == 2) {
                mode = AffineFitMode.SIMILARITY_2PT
                var denom = 0.0; var numA = 0.0; var numB = 0.0
                for (i in 0 until count) {
                    val dx = anchors[i].localX - meanX; val dy = anchors[i].localY - meanY
                    val de = east[i] - meanE; val dn = north[i] - meanN
                    denom += dx * dx + dy * dy
                    numA += dx * de + dy * dn
                    numB += dx * dn - dy * de
                }
                require(denom > SINGULARITY_EPS) { "Anchor local coordinates must be distinct" }
                val a = numA / denom; val b = numB / denom
                m00 = a; m01 = -b; m10 = b; m11 = a
            } else {
                mode = AffineFitMode.AFFINE_LSQ
                var sxx = 0.0; var syy = 0.0; var sxy = 0.0
                var sxe = 0.0; var sye = 0.0; var sxn = 0.0; var syn = 0.0
                for (i in 0 until count) {
                    val dx = anchors[i].localX - meanX; val dy = anchors[i].localY - meanY
                    val de = east[i] - meanE; val dn = north[i] - meanN
                    sxx += dx * dx; syy += dy * dy; sxy += dx * dy
                    sxe += dx * de; sye += dy * de; sxn += dx * dn; syn += dy * dn
                }
                val det = sxx * syy - sxy * sxy
                require(abs(det) > SINGULARITY_EPS) { "Anchors are collinear; affine fit is singular" }
                m00 = (syy * sxe - sxy * sye) / det; m01 = (sxx * sye - sxy * sxe) / det
                m10 = (syy * sxn - sxy * syn) / det; m11 = (sxx * syn - sxy * sxn) / det
            }

            val tx = meanE - (m00 * meanX + m01 * meanY)
            val ty = meanN - (m10 * meanX + m11 * meanY)
            val linDet = m00 * m11 - m01 * m10
            require(abs(linDet) > SINGULARITY_EPS) { "Fitted affine transform is not invertible" }

            var sqErrSum = 0.0
            for (i in 0 until count) {
                val errE = (m00 * anchors[i].localX + m01 * anchors[i].localY + tx) - east[i]
                val errN = (m10 * anchors[i].localX + m11 * anchors[i].localY + ty) - north[i]
                sqErrSum += errE * errE + errN * errN
            }

            return GeoAffineTransform(
                mode = mode, anchorCount = count, rmseMeters = sqrt(sqErrSum / n),
                refLatitude = refLat, refLongitude = refLon,
                m00 = m00, m01 = m01, m10 = m10, m11 = m11, tx = tx, ty = ty,
                inv00 = m11 / linDet, inv01 = -m01 / linDet, inv10 = -m10 / linDet, inv11 = m00 / linDet
            )
        }
    }
}
