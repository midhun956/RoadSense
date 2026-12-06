package com.roadsense.app

import com.roadsense.app.core.navigation.FreeOsmRoutingClient
import com.roadsense.app.core.navigation.NavApiResult
import com.roadsense.app.core.navigation.NavLatLng
import com.roadsense.app.core.navigation.NavManeuver
import com.roadsense.app.core.navigation.PlaceSuggestion
import com.roadsense.app.core.navigation.PolylineCodec
import com.roadsense.app.core.navigation.RouteGeometry
import com.roadsense.app.core.navigation.TrafficSpeed
import com.roadsense.app.data.security.ApiKeyVault
import com.roadsense.app.data.security.ApiUsageSnapshot
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.KeyGenerator

class GoogleNavigationAndSecurityTest {

    @Test
    fun apiKeyVault_encryptDecryptRoundTripAndRedaction() {
        val keyGen = KeyGenerator.getInstance("AES")
        keyGen.init(256)
        val secret = keyGen.generateKey()

        val rawKey = "AIzaSyTestPersonalKeyExample1234"
        val encrypted = ApiKeyVault.encryptWithKey(rawKey.toByteArray(Charsets.UTF_8), secret)
        val decrypted = String(ApiKeyVault.decryptWithKey(encrypted, secret), Charsets.UTF_8)
        assertEquals(rawKey, decrypted)

        val masked = ApiKeyVault.redactKey(rawKey)
        assertFalse(masked.contains("TestPersonalKey"))
        assertTrue(masked.startsWith("AIza"))
        assertTrue(masked.endsWith("1234"))
    }

    @Test
    fun apiUsageSnapshot_calculatesRemainingAndLimitReached() {
        val snap = ApiUsageSnapshot(
            monthlyRoutesCalls = 320,
            monthlyPlacesCalls = 180,
            dailyTotalCalls = 25,
            monthlyLimit = 1000,
            stopAtLimit = true
        )
        assertEquals(500, snap.monthlyTotalCalls)
        assertEquals(500, snap.remainingMonthlyCalls)
        assertEquals(0.5f, snap.usageFraction, 1e-4f)
        assertFalse(snap.isLimitReached)

        val maxed = snap.copy(monthlyRoutesCalls = 900)
        assertEquals(0, maxed.remainingMonthlyCalls)
        assertTrue(maxed.isLimitReached)
    }

    @Test
    fun polylineCodec_decodesGoogleEncodedPolyline() {
        // Standard Google Polyline sample: "_p~iF~ps|U_ulLnnqC_mqNvxq`@"
        val pts = PolylineCodec.decode("_p~iF~ps|U_ulLnnqC_mqNvxq`@")
        assertEquals(3, pts.size)
        assertEquals(38.5, pts[0].lat, 1e-4)
        assertEquals(-120.2, pts[0].lon, 1e-4)
        assertEquals(40.7, pts[1].lat, 1e-4)
        assertEquals(-120.95, pts[1].lon, 1e-4)
        assertEquals(43.252, pts[2].lat, 1e-3)
        assertEquals(-126.453, pts[2].lon, 1e-3)
    }

    @Test
    fun routeGeometry_distinguishesOnRouteAndOffRoute() {
        val route = listOf(
            NavLatLng(9.7000, 76.6800),
            NavLatLng(9.7050, 76.6800)
        )
        val onRouteDist = RouteGeometry.minDistanceToPolylineMeters(9.7025, 76.68002, route)
        assertTrue("Expected < 5 m on route, got $onRouteDist", onRouteDist < 5.0)

        val offRouteDist = RouteGeometry.minDistanceToPolylineMeters(9.7025, 76.6810, route)
        assertTrue("Expected > 50 m off route, got $offRouteDist", offRouteDist > 50.0)
    }

    @Test
    fun turnDistanceFollowsHairpinAndProjectsBetweenVertices() {
        val bend = listOf(NavLatLng(0.0, 0.0), NavLatLng(0.0, 0.001),
            NavLatLng(0.0001, 0.001), NavLatLng(0.0001, 0.0))
        assertTrue(RouteGeometry.remainingMeters(0.0, 0.0, bend, 0) in 230..235)
        assertTrue(RouteGeometry.remainingMeters(0.00011, 0.0005, bend, 0) in 54..57)
        assertEquals(0, RouteGeometry.remainingMeters(0.0001, 0.0, bend, 0))
        assertEquals(17, RouteGeometry.remainingMeters(0.0, 0.0, emptyList(), 17))
    }

    @Test
    fun maneuverAndTrafficParsing_mapsExpectedValues() {
        assertEquals(NavManeuver.TURN_LEFT, NavManeuver.fromGoogleString("TURN_LEFT"))
        assertEquals(NavManeuver.ROUNDABOUT_RIGHT, NavManeuver.fromGoogleString("ROUNDABOUT_RIGHT"))
        assertEquals(TrafficSpeed.SLOW, TrafficSpeed.fromGoogleString("SLOW"))
        assertEquals(TrafficSpeed.TRAFFIC_JAM, TrafficSpeed.fromGoogleString("TRAFFIC_JAM"))
    }

    @Test
    fun freeOsmClient_parsesOsrmRouteAndManeuvers() {
        val sampleJson = """
            {
              "routes": [{
                "distance": 1250.5,
                "duration": 140.0,
                "geometry": "_p~iF~ps|U_ulLnnqC_mqNvxq`@",
                "legs": [{
                  "steps": [
                    {
                      "distance": 650.0,
                      "duration": 70.0,
                      "geometry": "_p~iF~ps|U_ulLnnqC",
                      "name": "MG Road",
                      "maneuver": { "type": "turn", "modifier": "left" }
                    },
                    {
                      "distance": 600.5,
                      "duration": 70.0,
                      "geometry": "_ulLnnqC_mqNvxq`@",
                      "name": "",
                      "maneuver": { "type": "arrive", "modifier": "" }
                    }
                  ]
                }]
              }]
            }
        """.trimIndent()
        val root = Json.parseToJsonElement(sampleJson).jsonObject
        val res = FreeOsmRoutingClient().parseOsrmRoute(root, "Central Mall", NavLatLng(9.7, 76.68), precision = 1e5)
        assertTrue(res is NavApiResult.Success)
        val route = (res as NavApiResult.Success).data
        assertEquals("OSM_DRIVE", route.travelMode)
        assertEquals(1250, route.totalDistanceMeters)
        assertEquals(189, route.totalDurationSeconds)
        assertEquals(2, route.steps.size)
        assertEquals(NavManeuver.TURN_LEFT, route.steps[0].maneuver)
        assertTrue(route.steps[0].instruction.contains("MG Road"))
        assertEquals(NavManeuver.ARRIVE, route.steps[1].maneuver)
    }

    @Test
    fun placeSuggestion_historySerializesCleanly() {
        val list = listOf(PlaceSuggestion("osm_1", "Pala", "Kottayam, Kerala", 9.71, 76.68, 2400))
        val encoded = Json.encodeToString(list)
        val decoded = Json.decodeFromString<List<PlaceSuggestion>>(encoded)
        assertEquals(list, decoded)
    }

    @Test
    fun rideRecording_discardsAccidentalShortRides() {
        assertTrue(com.roadsense.app.service.RideRecordingService.isAccidentalShortRide(1_500L, 0.0))
        assertTrue(com.roadsense.app.service.RideRecordingService.isAccidentalShortRide(4_900L, 10.0))
        assertFalse(com.roadsense.app.service.RideRecordingService.isAccidentalShortRide(6_000L, 0.0))
        assertFalse(com.roadsense.app.service.RideRecordingService.isAccidentalShortRide(3_000L, 25.0))
    }
}
