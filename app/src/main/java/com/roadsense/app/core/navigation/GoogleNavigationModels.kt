package com.roadsense.app.core.navigation

import kotlinx.serialization.Serializable

enum class NavManeuver {
    TURN_LEFT,
    TURN_RIGHT,
    TURN_SLIGHT_LEFT,
    TURN_SLIGHT_RIGHT,
    TURN_SHARP_LEFT,
    TURN_SHARP_RIGHT,
    ROUNDABOUT_LEFT,
    ROUNDABOUT_RIGHT,
    UTURN_LEFT,
    UTURN_RIGHT,
    MERGE,
    RAMP_LEFT,
    RAMP_RIGHT,
    FORK_LEFT,
    FORK_RIGHT,
    STRAIGHT,
    DEPART,
    ARRIVE,
    UNKNOWN;

    companion object {
        fun fromGoogleString(raw: String?): NavManeuver = when (raw?.uppercase()) {
            "TURN_LEFT" -> TURN_LEFT
            "TURN_RIGHT" -> TURN_RIGHT
            "TURN_SLIGHT_LEFT" -> TURN_SLIGHT_LEFT
            "TURN_SLIGHT_RIGHT" -> TURN_SLIGHT_RIGHT
            "TURN_SHARP_LEFT" -> TURN_SHARP_LEFT
            "TURN_SHARP_RIGHT" -> TURN_SHARP_RIGHT
            "ROUNDABOUT_LEFT" -> ROUNDABOUT_LEFT
            "ROUNDABOUT_RIGHT" -> ROUNDABOUT_RIGHT
            "UTURN_LEFT" -> UTURN_LEFT
            "UTURN_RIGHT" -> UTURN_RIGHT
            "MERGE" -> MERGE
            "RAMP_LEFT" -> RAMP_LEFT
            "RAMP_RIGHT" -> RAMP_RIGHT
            "FORK_LEFT" -> FORK_LEFT
            "FORK_RIGHT" -> FORK_RIGHT
            "STRAIGHT" -> STRAIGHT
            "DEPART" -> DEPART
            "NAME_CHANGE" -> STRAIGHT
            else -> UNKNOWN
        }
    }
}

enum class TrafficSpeed {
    NORMAL,
    SLOW,
    TRAFFIC_JAM,
    UNKNOWN;

    companion object {
        fun fromGoogleString(raw: String?): TrafficSpeed = when (raw?.uppercase()) {
            "NORMAL" -> NORMAL
            "SLOW" -> SLOW
            "TRAFFIC_JAM" -> TRAFFIC_JAM
            else -> UNKNOWN
        }
    }
}

data class NavLatLng(val lat: Double, val lon: Double)

data class TrafficSpan(
    val startIndex: Int,
    val endIndex: Int,
    val speed: TrafficSpeed
)

data class NavStep(
    val maneuver: NavManeuver,
    val instruction: String,
    val distanceMeters: Int,
    val durationSeconds: Int,
    val polyline: List<NavLatLng>
)

data class NavRoute(
    val travelMode: String,
    val totalDistanceMeters: Int,
    val totalDurationSeconds: Int,
    val staticDurationSeconds: Int,
    val fullPolyline: List<NavLatLng>,
    val trafficSpans: List<TrafficSpan>,
    val steps: List<NavStep>,
    val destinationName: String,
    val destination: NavLatLng
) {
    val roadEndpoint: NavLatLng get() = fullPolyline.lastOrNull() ?: destination
    val accessDistanceMeters: Int get() = RouteGeometry.haversineMeters(
        destination.lat, destination.lon, roadEndpoint.lat, roadEndpoint.lon
    ).toInt()
}

@Serializable
data class PlaceSuggestion(
    val placeId: String,
    val primaryText: String,
    val secondaryText: String,
    val lat: Double? = null,
    val lon: Double? = null,
    val distanceMeters: Int? = null,
    val isAdministrativeArea: Boolean = false
)

sealed class NavApiResult<out T> {
    data class Success<T>(val data: T) : NavApiResult<T>()
    data class InvalidKey(val message: String) : NavApiResult<Nothing>()
    data class QuotaExhausted(val message: String) : NavApiResult<Nothing>()
    data class NetworkError(val message: String) : NavApiResult<Nothing>()
    data class NoRoute(val message: String) : NavApiResult<Nothing>()
}

object PolylineCodec {
    /**
     * Decodes a Google Encoded Polyline string into [NavLatLng] points.
     * Use [precision] = 1e5 for standard Google/OSRM polyline or 1e6 for OSRM polyline6.
     */
    fun decode(encoded: String, precision: Double = 1e5): List<NavLatLng> {
        if (encoded.isEmpty()) return emptyList()
        val poly = ArrayList<NavLatLng>(encoded.length / 4)
        var index = 0
        val len = encoded.length
        var lat = 0
        var lng = 0

        while (index < len) {
            var b: Int
            var shift = 0
            var result = 0
            do {
                if (index >= len) return poly
                b = encoded[index++].code - 63
                result = result or ((b and 0x1f) shl shift)
                shift += 5
            } while (b >= 0x20)
            val dlat = if ((result and 1) != 0) (result shr 1).inv() else (result shr 1)
            lat += dlat

            shift = 0
            result = 0
            do {
                if (index >= len) return poly
                b = encoded[index++].code - 63
                result = result or ((b and 0x1f) shl shift)
                shift += 5
            } while (b >= 0x20)
            val dlng = if ((result and 1) != 0) (result shr 1).inv() else (result shr 1)
            lng += dlng

            poly.add(NavLatLng(lat / precision, lng / precision))
        }
        return poly
    }
}
