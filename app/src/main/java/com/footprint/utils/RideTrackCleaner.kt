package com.footprint.utils

import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-Kotlin post-processing & validation engine for e-bike / bike tracks.
 *
 * Strips walking, shopping, dining, and loitering noise from the start/end and stationary clusters,
 * applies gentle Douglas-Peucker simplification, recomputes true riding mileage, and validates
 * whether the session represents genuine riding rather than walking near a parked e-bike.
 */
object RideTrackCleaner {

    private const val EARTH_RADIUS_M = 6_371_000.0
    private const val RIDE_SPEED_THRESHOLD_MS = 2.1f // ~7.56 km/h separates riding from walking
    private const val LOITER_SPEED_THRESHOLD_MS = 1.8f // ~6.48 km/h
    private const val LOITER_RADIUS_M = 28.0
    private const val STOP_CLUSTER_DIST_M = 3.0
    private const val DOUGLAS_PEUCKER_EPSILON_M = 2.0
    private const val MIN_VALID_RIDE_DISTANCE_M = 150.0
    private const val MIN_VALID_PEAK_SPEED_KMH = 10.0
    private const val MIN_VALID_NET_DISPLACEMENT_M = 50.0
    private const val LOOP_RIDE_DISTANCE_OVERRIDE_M = 350.0

    data class TrackSample(
        val latitude: Double,
        val longitude: Double,
        val timestamp: Long,
        val speedMs: Float,
        val accuracy: Float = 10f,
        val altitude: Double = 0.0,
        val adcode: String? = null
    )

    data class CleanedRideResult(
        val points: List<TrackSample>,
        val totalDistanceMeters: Double,
        val peakRidingSpeedKmh: Double,
        val netDisplacementMeters: Double,
        val isValidRide: Boolean,
        val trimmedHeadCount: Int,
        val trimmedTailCount: Int,
        val rejectionReason: String? = null
    )

    fun haversineMeters(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
        val dLat = Math.toRadians(lat2 - lat1)
        val dLng = Math.toRadians(lng2 - lng1)
        val a =
            sin(dLat / 2.0) * sin(dLat / 2.0) +
                cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
                sin(dLng / 2.0) * sin(dLng / 2.0)
        return 2.0 * EARTH_RADIUS_M * asin(sqrt(a.coerceIn(0.0, 1.0)))
    }

    /**
     * Cleans a recorded track and evaluates whether it is a genuine riding session.
     */
    fun cleanAndEvaluate(
        rawPoints: List<TrackSample>,
        enforceRideValidation: Boolean = true
    ): CleanedRideResult {
        if (rawPoints.size < 2) {
            return CleanedRideResult(
                points = emptyList(),
                totalDistanceMeters = 0.0,
                peakRidingSpeedKmh = 0.0,
                netDisplacementMeters = 0.0,
                isValidRide = false,
                trimmedHeadCount = 0,
                trimmedTailCount = 0,
                rejectionReason = "insufficient_points"
            )
        }

        val sorted = rawPoints.sortedBy { it.timestamp }
        val effectiveSpeeds = computeEffectiveSpeedsMs(sorted)

        // 1. Identify first and last genuine riding indices (speed >= ~7.6 km/h)
        var firstRideIdx = -1
        var lastRideIdx = -1
        for (i in sorted.indices) {
            if (effectiveSpeeds[i] >= RIDE_SPEED_THRESHOLD_MS) {
                if (firstRideIdx == -1) firstRideIdx = i
                lastRideIdx = i
            }
        }

        if (enforceRideValidation && firstRideIdx == -1) {
            // Never reached riding speed -> pure walking / shopping / stationary drift
            return CleanedRideResult(
                points = emptyList(),
                totalDistanceMeters = 0.0,
                peakRidingSpeedKmh = (effectiveSpeeds.maxOrNull() ?: 0f) * 3.6,
                netDisplacementMeters = haversineMeters(
                    sorted.first().latitude, sorted.first().longitude,
                    sorted.last().latitude, sorted.last().longitude
                ),
                isValidRide = false,
                trimmedHeadCount = sorted.size,
                trimmedTailCount = 0,
                rejectionReason = "never_reached_riding_speed"
            )
        }

        // 2. Trim head & tail walking/loitering segments while keeping 1 launch/stop anchor point
        val startIdx = if (firstRideIdx > 0) (firstRideIdx - 1).coerceAtLeast(0) else 0
        val endIdx = if (lastRideIdx >= 0 && lastRideIdx < sorted.lastIndex) {
            (lastRideIdx + 1).coerceAtMost(sorted.lastIndex)
        } else {
            sorted.lastIndex
        }

        var trimmedHead = startIdx
        var trimmedTail = sorted.lastIndex - endIdx
        var core = if (startIdx <= endIdx) sorted.subList(startIdx, endIdx + 1) else sorted

        // Additional tail loiter-cluster check: if remaining tail meanders within 28m at low speed
        if (core.size >= 4) {
            var cutEnd = core.lastIndex
            val anchor = core.last()
            while (cutEnd > 1) {
                val idx = cutEnd - 1
                val p = core[idx]
                val next = core[cutEnd]
                val segSpeed = segmentSpeedMs(p, next)
                val distToEnd = haversineMeters(p.latitude, p.longitude, anchor.latitude, anchor.longitude)
                if (segSpeed < LOITER_SPEED_THRESHOLD_MS && p.speedMs < LOITER_SPEED_THRESHOLD_MS && distToEnd <= LOITER_RADIUS_M) {
                    cutEnd--
                    trimmedTail++
                } else {
                    break
                }
            }
            if (cutEnd < core.lastIndex) {
                core = core.subList(0, cutEnd + 1)
            }
        }

        // 3. Compress stationary / red-light hairballs (consecutive jitter < 3m at low speed)
        val compressed = compressStationaryClusters(core)

        // 4. Gentle Douglas-Peucker simplification (2.0m epsilon) to remove GPS zig-zag while keeping turns
        val simplified = douglasPeucker(compressed, DOUGLAS_PEUCKER_EPSILON_M)

        // 5. Recompute clean distance, peak sustained speed, and net displacement
        val cleanDistanceM = computePathDistanceMeters(simplified)
        val peakSpeedKmh = computeSustainedPeakSpeedKmh(simplified)
        val netDispM = if (simplified.size >= 2) {
            haversineMeters(
                simplified.first().latitude, simplified.first().longitude,
                simplified.last().latitude, simplified.last().longitude
            )
        } else {
            0.0
        }

        if (!enforceRideValidation) {
            return CleanedRideResult(
                points = simplified,
                totalDistanceMeters = cleanDistanceM,
                peakRidingSpeedKmh = peakSpeedKmh,
                netDisplacementMeters = netDispM,
                isValidRide = simplified.size >= 2 && cleanDistanceM >= 30.0,
                trimmedHeadCount = trimmedHead,
                trimmedTailCount = trimmedTail
            )
        }

        val rejection = when {
            simplified.size < 2 -> "insufficient_clean_points"
            cleanDistanceM < MIN_VALID_RIDE_DISTANCE_M -> "distance_too_short"
            peakSpeedKmh < MIN_VALID_PEAK_SPEED_KMH -> "peak_speed_too_low"
            netDispM < MIN_VALID_NET_DISPLACEMENT_M && cleanDistanceM < LOOP_RIDE_DISTANCE_OVERRIDE_M -> "local_loitering_loop"
            else -> null
        }

        return CleanedRideResult(
            points = if (rejection == null) simplified else emptyList(),
            totalDistanceMeters = if (rejection == null) cleanDistanceM else 0.0,
            peakRidingSpeedKmh = peakSpeedKmh,
            netDisplacementMeters = netDispM,
            isValidRide = rejection == null,
            trimmedHeadCount = trimmedHead,
            trimmedTailCount = trimmedTail,
            rejectionReason = rejection
        )
    }

    private fun segmentSpeedMs(a: TrackSample, b: TrackSample): Float {
        val dtSec = ((b.timestamp - a.timestamp) / 1000.0).coerceAtLeast(0.5)
        val distM = haversineMeters(a.latitude, a.longitude, b.latitude, b.longitude)
        return (distM / dtSec).toFloat()
    }

    private fun computeEffectiveSpeedsMs(points: List<TrackSample>): FloatArray {
        val speeds = FloatArray(points.size)
        for (i in points.indices) {
            val doppler = points[i].speedMs.coerceAtLeast(0f)
            val segPrev = if (i > 0) segmentSpeedMs(points[i - 1], points[i]) else 0f
            val segNext = if (i < points.lastIndex) segmentSpeedMs(points[i], points[i + 1]) else 0f
            val computed = max(segPrev, segNext)
            // Use Doppler speed if present and plausible; otherwise fall back to segment speed
            speeds[i] = when {
                doppler > 0.2f && computed > 0.2f -> minOf(max(doppler, computed * 0.85f), 25f)
                doppler > 0.2f -> minOf(doppler, 25f)
                else -> minOf(computed, 25f)
            }
        }
        return speeds
    }

    private fun compressStationaryClusters(points: List<TrackSample>): List<TrackSample> {
        if (points.size <= 2) return points
        val out = ArrayList<TrackSample>(points.size)
        out.add(points.first())
        for (i in 1 until points.lastIndex) {
            val prev = out.last()
            val curr = points[i]
            val dist = haversineMeters(prev.latitude, prev.longitude, curr.latitude, curr.longitude)
            val segSpd = segmentSpeedMs(prev, curr)
            if (dist < STOP_CLUSTER_DIST_M && curr.speedMs < 1.5f && segSpd < 1.5f) {
                continue
            }
            out.add(curr)
        }
        val last = points.last()
        if (haversineMeters(out.last().latitude, out.last().longitude, last.latitude, last.longitude) >= 1.0 || out.size < 2) {
            out.add(last)
        }
        return out
    }

    private fun douglasPeucker(points: List<TrackSample>, epsilonMeters: Double): List<TrackSample> {
        if (points.size <= 2) return points
        var maxDist = 0.0
        var maxIndex = 0
        val start = points.first()
        val end = points.last()

        for (i in 1 until points.lastIndex) {
            val d = perpendicularDistanceMeters(points[i], start, end)
            if (d > maxDist) {
                maxDist = d
                maxIndex = i
            }
        }

        return if (maxDist > epsilonMeters) {
            val left = douglasPeucker(points.subList(0, maxIndex + 1), epsilonMeters)
            val right = douglasPeucker(points.subList(maxIndex, points.size), epsilonMeters)
            left.dropLast(1) + right
        } else {
            listOf(start, end)
        }
    }

    private fun perpendicularDistanceMeters(p: TrackSample, a: TrackSample, b: TrackSample): Double {
        // Local equirectangular projection around 'a' (accurate to <0.1% at city scales)
        val latScale = 111_320.0
        val lngScale = 111_320.0 * cos(Math.toRadians(a.latitude))
        val px = (p.longitude - a.longitude) * lngScale
        val py = (p.latitude - a.latitude) * latScale
        val bx = (b.longitude - a.longitude) * lngScale
        val by = (b.latitude - a.latitude) * latScale

        val lenSq = bx * bx + by * by
        if (lenSq < 1e-6) return sqrt(px * px + py * py)
        val t = ((px * bx + py * by) / lenSq).coerceIn(0.0, 1.0)
        val projX = t * bx
        val projY = t * by
        val dx = px - projX
        val dy = py - projY
        return sqrt(dx * dx + dy * dy)
    }

    fun computePathDistanceMeters(points: List<TrackSample>): Double {
        if (points.size < 2) return 0.0
        var sum = 0.0
        for (i in 1 until points.size) {
            sum += haversineMeters(
                points[i - 1].latitude, points[i - 1].longitude,
                points[i].latitude, points[i].longitude
            )
        }
        return sum
    }

    private fun computeSustainedPeakSpeedKmh(points: List<TrackSample>): Double {
        if (points.size < 2) return 0.0
        var peakMs = 0.0
        for (i in 1 until points.size) {
            val segMs = segmentSpeedMs(points[i - 1], points[i]).toDouble()
            val dopplerMs = max(points[i - 1].speedMs, points[i].speedMs).toDouble()
            val candidate = if (dopplerMs > 0.2) minOf(max(segMs, dopplerMs), 24.0) else minOf(segMs, 24.0)
            if (candidate > peakMs) peakMs = candidate
        }
        return peakMs * 3.6
    }
}
