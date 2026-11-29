package com.footprint.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RideTrackCleanerTest {

    private fun metersToLat(meters: Double): Double = meters / 111_320.0

    @Test
    fun trimsShoppingWalkTailAndRestoresTrueRidingDistance() {
        val points = mutableListOf<RideTrackCleaner.TrackSample>()
        val baseLat = 31.2304
        val baseLng = 121.4737
        var t = 1_700_000_000_000L

        // 1. Pre-ride pushing scooter 10m slowly (4 points, 1.0 m/s)
        for (i in 0..3) {
            points.add(
                RideTrackCleaner.TrackSample(
                    latitude = baseLat + metersToLat(i * 2.5),
                    longitude = baseLng,
                    timestamp = t,
                    speedMs = 1.0f
                )
            )
            t += 2500L
        }

        // 2. Genuine e-bike riding: 2000m north at 21.6 km/h (6.0 m/s), 1 point every 2s (12m/step)
        val rideStartMeters = 10.0
        for (step in 1..167) {
            points.add(
                RideTrackCleaner.TrackSample(
                    latitude = baseLat + metersToLat(rideStartMeters + step * 12.0),
                    longitude = baseLng,
                    timestamp = t,
                    speedMs = 6.0f
                )
            )
            t += 2000L
        }
        val parkedLat = points.last().latitude

        // 3. Parked outside shop & walked around shopping for 220m in a small cluster at 1.1 m/s
        val shopOffsets = listOf(
            Pair(5.0, 4.0), Pair(12.0, 8.0), Pair(18.0, 5.0), Pair(14.0, -3.0),
            Pair(8.0, -7.0), Pair(2.0, -2.0), Pair(10.0, 6.0), Pair(16.0, 2.0),
            Pair(9.0, 10.0), Pair(4.0, 3.0)
        )
        for (round in 0..2) {
            for ((dy, dx) in shopOffsets) {
                points.add(
                    RideTrackCleaner.TrackSample(
                        latitude = parkedLat + metersToLat(dy + round * 0.5),
                        longitude = baseLng + metersToLat(dx),
                        timestamp = t,
                        speedMs = 1.1f
                    )
                )
                t += 5000L
            }
        }

        val result = RideTrackCleaner.cleanAndEvaluate(points, enforceRideValidation = true)
        assertTrue("Genuine 2km ride should remain valid", result.isValidRide)
        assertTrue("Shopping walk tail should be trimmed", result.trimmedTailCount >= 25)
        // True ride is ~2004m; shopping tail (~200m+) must not inflate distance
        assertEquals(2004.0, result.totalDistanceMeters, 45.0)
        assertTrue("Peak speed should reflect ~21.6 km/h", result.peakRidingSpeedKmh >= 18.0)
    }

    @Test
    fun rejectsPureWalkingOrMallShoppingSession() {
        val points = mutableListOf<RideTrackCleaner.TrackSample>()
        val baseLat = 31.2304
        val baseLng = 121.4737
        var t = 1_700_000_000_000L

        // Walking 450m at 4.3 km/h (1.2 m/s)
        for (i in 0..75) {
            points.add(
                RideTrackCleaner.TrackSample(
                    latitude = baseLat + metersToLat(i * 6.0),
                    longitude = baseLng,
                    timestamp = t,
                    speedMs = 1.2f
                )
            )
            t += 5000L
        }

        val result = RideTrackCleaner.cleanAndEvaluate(points, enforceRideValidation = true)
        assertFalse("Pure walking session must be rejected", result.isValidRide)
        assertEquals("never_reached_riding_speed", result.rejectionReason)
        assertTrue(result.points.isEmpty())
    }

    @Test
    fun preservesLoopRideWithSameStartAndEndPoint() {
        val points = mutableListOf<RideTrackCleaner.TrackSample>()
        val baseLat = 31.2304
        val baseLng = 121.4737
        var t = 1_700_000_000_000L

        // Ride 500m north then 500m south back to origin at 18 km/h (5.0 m/s)
        for (i in 0..50) {
            points.add(
                RideTrackCleaner.TrackSample(
                    latitude = baseLat + metersToLat(i * 10.0),
                    longitude = baseLng,
                    timestamp = t,
                    speedMs = 5.0f
                )
            )
            t += 2000L
        }
        for (i in 49 downTo 0) {
            points.add(
                RideTrackCleaner.TrackSample(
                    latitude = baseLat + metersToLat(i * 10.0),
                    longitude = baseLng + metersToLat(15.0),
                    timestamp = t,
                    speedMs = 5.0f
                )
            )
            t += 2000L
        }

        val result = RideTrackCleaner.cleanAndEvaluate(points, enforceRideValidation = true)
        assertTrue("1km round-trip ride should be valid", result.isValidRide)
        assertEquals(1015.0, result.totalDistanceMeters, 40.0)
    }
}
