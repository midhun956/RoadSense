package com.roadsense.app.core.navigation

import android.content.Context
import android.location.Geocoder
import com.roadsense.app.BuildConfig
import com.roadsense.app.map.OpenFreeMapConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Free, zero-API-key, zero-billing fallback for place search and turn-by-turn routing
 * using device or configured proxy search and OSRM routing.
 */
class FreeOsmRoutingClient(private val context: Context? = null) {

    private val json = Json { ignoreUnknownKeys = true }
    private val searchGate = Mutex()
    private var nextSearchMs = 0L
    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    private val nearby by lazy { NearbyCategorySearch(httpClient) }
    private val towns = context?.let { TownSearch(it.applicationContext) }

    internal suspend fun townSuggestions(query: String, lat: Double?, lon: Double?) = withContext(Dispatchers.IO) {
        try {
            towns?.search(query, lat, lon).orEmpty()
        } catch (_: IOException) {
            emptyList()
        } catch (_: android.database.SQLException) {
            emptyList()
        }
    }

    suspend fun searchCategory(category: PlaceCategory, lat: Double, lon: Double) =
        nearby.search(category, lat, lon)

    internal suspend fun nearbyBusinessSuggestions(query: String, lat: Double, lon: Double) =
        nearby.searchNames(query, lat, lon, landmarks = true)

    suspend fun searchPlaces(
        query: String, biasLat: Double?, biasLon: Double?,
        onMatches: (List<PlaceSuggestion>) -> Unit = {}
    ): NavApiResult<List<PlaceSuggestion>> = coroutineScope {
        val provider = async {
            providerSearch(query, biasLat, biasLon).also { if (it is NavApiResult.Success) onMatches(it.data) }
        }
        val searchLocalMap = ',' !in query && query.trim().length in 3..80
        val businesses = async {
            val matches = searchBusinesses(query, biasLat, biasLon)
            if (matches is NavApiResult.Success) onMatches(matches.data)
            matches
        }
        val villages = if (searchLocalMap && biasLat != null && biasLon != null)
            nearby.searchNames(query, biasLat, biasLon) else null
        if (villages is NavApiResult.Success) onMatches(villages.data)
        val result = provider.await()
        val landmarks = businesses.await()
        val items = (villages as? NavApiResult.Success)?.data.orEmpty() +
            (landmarks as? NavApiResult.Success)?.data.orEmpty() + (result as? NavApiResult.Success)?.data.orEmpty()
        if (items.isEmpty() && landmarks is NavApiResult.NetworkError) return@coroutineScope landmarks
        if (items.isEmpty()) result else NavApiResult.Success(PlaceNames.merge(query, items))
    }

    private suspend fun searchBusinesses(query: String, lat: Double?, lon: Double?): NavApiResult<List<PlaceSuggestion>>? {
        val name = query.substringBefore(',').trim()
        if (name.length !in 3..80) return null
        val locality = query.substringAfter(',', "").trim()
        if (locality.isEmpty()) {
            if (lat == null || lon == null) return null
            return nearby.searchNames(name, lat, lon, landmarks = true, wider = true)
        }
        // An explicit town lets the rider look for a shop beyond their current neighbourhood.
        val townKey = PlaceNames.key(locality.substringBefore(','))
        val town = townSuggestions(locality, lat, lon).minWithOrNull(
            compareBy<PlaceSuggestion> { PlaceNames.nameScore(townKey, it.primaryText) }
                .thenBy { kotlin.math.abs(PlaceNames.key(it.primaryText).length - townKey.length) }
                .thenBy { it.distanceMeters ?: Int.MAX_VALUE }
        ) ?: return null
        val found = nearby.searchNames(name, town.lat ?: return null, town.lon ?: return null, landmarks = true, wider = true)
        if (found !is NavApiResult.Success) return found
        return NavApiResult.Success(found.data.map { shop ->
            val distance = if (lat != null && lon != null && shop.lat != null && shop.lon != null)
                RouteGeometry.haversineMeters(lat, lon, shop.lat, shop.lon).toInt() else null
            shop.copy(distanceMeters = distance, secondaryText = "Near ${town.primaryText} · ${shop.secondaryText}")
        })
    }

    private suspend fun providerSearch(
        query: String,
        biasLat: Double?,
        biasLon: Double?
    ): NavApiResult<List<PlaceSuggestion>> = withContext(Dispatchers.IO) {
        if (query.isBlank()) return@withContext NavApiResult.Success(emptyList())
        if (BuildConfig.SEARCH_URL.isEmpty()) return@withContext deviceSearch(query, biasLat, biasLon)
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val biasParams = if (biasLat != null && biasLon != null) {
            val d = 0.45 // ~50 km bias box
            String.format(
                Locale.US,
                "&viewbox=%.4f,%.4f,%.4f,%.4f",
                biasLon - d, biasLat + d, biasLon + d, biasLat - d
            )
        } else ""

        val url = "${BuildConfig.SEARCH_URL}?q=$encoded$biasParams"
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", OpenFreeMapConfig.USER_AGENT)
            .get()
            .build()

        searchGate.withLock {
            delay((nextSearchMs - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0L))
            nextSearchMs = android.os.SystemClock.elapsedRealtime() + 1000L
        }
        try {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    if (resp.code == 429) return@withContext NavApiResult.NetworkError("Place search is busy. Try again shortly.")
                    return@withContext NavApiResult.NetworkError("OSM search error (${resp.code})")
                }
                val body = resp.body?.string().orEmpty()
                val arr = json.parseToJsonElement(body).jsonArray
                val list = arr.mapNotNull { el ->
                    val obj = el.jsonObject
                    val placeId = obj["place_id"]?.jsonPrimitive?.content ?: return@mapNotNull null
                    val displayName = obj["display_name"]?.jsonPrimitive?.content ?: return@mapNotNull null
                    val lat = obj["lat"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: return@mapNotNull null
                    val lon = obj["lon"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: return@mapNotNull null
                    val parts = displayName.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                    val primary = parts.firstOrNull() ?: displayName
                    val secondary = parts.drop(1).take(3).joinToString(", ")
                    val distM = if (biasLat != null && biasLon != null) {
                        RouteGeometry.haversineMeters(biasLat, biasLon, lat, lon).toInt()
                    } else null
                    PlaceSuggestion(
                        placeId = "osm_$placeId",
                        primaryText = primary,
                        secondaryText = secondary,
                        lat = lat,
                        lon = lon,
                        distanceMeters = distM,
                        isAdministrativeArea = obj["addresstype"]?.jsonPrimitive?.content in
                            setOf("country", "state", "county", "state_district", "district")
                    )
                }.let { items ->
                    if (biasLat != null && biasLon != null) {
                        items.sortedBy { it.distanceMeters ?: Int.MAX_VALUE }
                    } else items
                }
                NavApiResult.Success(list)
            }
        } catch (e: IOException) {
            NavApiResult.NetworkError("Network unavailable: ${e.message ?: "offline"}")
        } catch (_: Exception) {
            NavApiResult.NetworkError("OSM search parse error")
        }
    }

    @Suppress("DEPRECATION") // The blocking overload supports API 29+ and runs on Dispatchers.IO.
    private fun deviceSearch(query: String, lat: Double?, lon: Double?): NavApiResult<List<PlaceSuggestion>> {
        if (context == null || !Geocoder.isPresent()) {
            return NavApiResult.NetworkError("Place search is unavailable on this device.")
        }
        return try {
            val geocoder = Geocoder(context)
            var error: IOException? = null
            fun lookup(call: () -> List<android.location.Address>?): List<android.location.Address> = try {
                call().orEmpty().filter { it.hasLatitude() && it.hasLongitude() }
            } catch (e: IOException) {
                error = e
                emptyList()
            }
            val local = if (lat != null && lon != null && kotlin.math.abs(lon) < 179.5) lookup {
                geocoder.getFromLocationName(query, 6, (lat - 0.45).coerceAtLeast(-90.0), lon - 0.45,
                    (lat + 0.45).coerceAtMost(90.0), lon + 0.45)
            } else emptyList()
            val addresses = local + lookup { geocoder.getFromLocationName(query, 8) }
            if (addresses.isEmpty() && error != null) throw IOException("Geocoder unavailable", error)
            NavApiResult.Success(addresses.mapNotNull { address ->
                val name = address.featureName ?: address.locality ?: address.subAdminArea ?: address.adminArea
                    ?: address.getAddressLine(0) ?: return@mapNotNull null
                PlaceSuggestion(
                    placeId = "device_${address.latitude}_${address.longitude}_$name",
                    primaryText = name, secondaryText = address.getAddressLine(0).orEmpty(),
                    lat = address.latitude, lon = address.longitude,
                    distanceMeters = if (lat != null && lon != null)
                        RouteGeometry.haversineMeters(lat, lon, address.latitude, address.longitude).toInt() else null,
                    isAdministrativeArea = address.locality == null && address.thoroughfare == null &&
                        listOf(address.subAdminArea, address.adminArea, address.countryName).any { name.equals(it, true) }
                )
            }.distinctBy { it.placeId })
        } catch (_: IOException) {
            NavApiResult.NetworkError("Device place search is unavailable. Try again later.")
        }
    }

    suspend fun computeRoute(
        originLat: Double,
        originLon: Double,
        destLat: Double,
        destLon: Double,
        destName: String
    ): NavApiResult<NavRoute> = withContext(Dispatchers.IO) {
        val url = String.format(
            Locale.US,
            "https://router.project-osrm.org/route/v1/driving/%.6f,%.6f;%.6f,%.6f?overview=full&geometries=polyline6&steps=true",
            originLon, originLat, destLon, destLat
        )
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", OpenFreeMapConfig.USER_AGENT)
            .get()
            .build()

        try {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext NavApiResult.NetworkError("OSM routing error (${resp.code})")
                }
                val body = resp.body?.string().orEmpty()
                val root = json.parseToJsonElement(body).jsonObject
                parseOsrmRoute(root, destName, NavLatLng(destLat, destLon))
            }
        } catch (e: IOException) {
            NavApiResult.NetworkError("Network unavailable: ${e.message ?: "offline"}")
        } catch (_: Exception) {
            NavApiResult.NetworkError("OSM routing parse error")
        }
    }

    internal fun parseOsrmRoute(
        root: JsonObject,
        destName: String,
        destination: NavLatLng,
        precision: Double = 1e6
    ): NavApiResult<NavRoute> {
        val routes = root["routes"]?.jsonArray ?: return NavApiResult.NoRoute("No OSM route found")
        val first = routes.firstOrNull()?.jsonObject ?: return NavApiResult.NoRoute("No OSM route found")
        val distM = first["distance"]?.jsonPrimitive?.doubleOrNull?.toInt() ?: 0
        val durS = first["duration"]?.jsonPrimitive?.doubleOrNull?.toInt() ?: 0
        val encoded = first["geometry"]?.jsonPrimitive?.content ?: ""
        val overviewPoly = PolylineCodec.decode(encoded, precision)

        val legs = first["legs"]?.jsonArray ?: JsonArray(emptyList())
        val steps = mutableListOf<NavStep>()
        val stitchedStepPoly = ArrayList<NavLatLng>()
        // OSRM free-flow speeds are optimistic for mixed/two-wheeler traffic; apply conservative 1.35x factor
        // so ETA is realistic and never underestimates travel time.
        val calibratedTotalDurS = (durS * 1.35).toInt()
        for (leg in legs) {
            val legSteps = leg.jsonObject["steps"]?.jsonArray ?: continue
            for (st in legSteps) {
                val obj = st.jsonObject
                val stepDist = obj["distance"]?.jsonPrimitive?.doubleOrNull?.toInt() ?: 0
                val stepDur = ((obj["duration"]?.jsonPrimitive?.doubleOrNull ?: 0.0) * 1.35).toInt()
                val stepPoly = PolylineCodec.decode(obj["geometry"]?.jsonPrimitive?.content ?: "", precision)
                if (stepPoly.isNotEmpty()) {
                    for (pt in stepPoly) {
                        val last = stitchedStepPoly.lastOrNull()
                        if (last == null || last.lat != pt.lat || last.lon != pt.lon) {
                            stitchedStepPoly.add(pt)
                        }
                    }
                }
                val name = obj["name"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                val manObj = obj["maneuver"]?.jsonObject
                val type = manObj?.get("type")?.jsonPrimitive?.content.orEmpty()
                val modifier = manObj?.get("modifier")?.jsonPrimitive?.content.orEmpty()
                val maneuver = mapOsrmManeuver(type, modifier)
                val instruction = buildInstruction(maneuver, name)
                steps.add(NavStep(maneuver, instruction, stepDist, stepDur, stepPoly))
            }
        }

        // Prefer whichever geometry has higher point density so turns & curves never get cut straight
        val fullPoly = if (stitchedStepPoly.size >= overviewPoly.size) stitchedStepPoly else overviewPoly
        if (fullPoly.isEmpty()) return NavApiResult.NoRoute("OSM route geometry empty")

        return NavApiResult.Success(
            NavRoute(
                travelMode = "OSM_DRIVE",
                totalDistanceMeters = distM,
                totalDurationSeconds = calibratedTotalDurS,
                staticDurationSeconds = calibratedTotalDurS,
                fullPolyline = fullPoly,
                trafficSpans = emptyList(),
                steps = steps,
                destinationName = destName,
                destination = destination
            )
        )
    }

    private fun mapOsrmManeuver(type: String, modifier: String): NavManeuver = when (type.lowercase()) {
        "depart" -> NavManeuver.DEPART
        "arrive" -> NavManeuver.ARRIVE
        "roundabout", "rotary", "exit roundabout", "exit rotary" ->
            if (modifier.contains("right", ignoreCase = true)) NavManeuver.ROUNDABOUT_RIGHT else NavManeuver.ROUNDABOUT_LEFT
        "merge" -> NavManeuver.MERGE
        "fork" -> if (modifier.contains("left", ignoreCase = true)) NavManeuver.FORK_LEFT else NavManeuver.FORK_RIGHT
        "on ramp", "off ramp" -> if (modifier.contains("left", ignoreCase = true)) NavManeuver.RAMP_LEFT else NavManeuver.RAMP_RIGHT
        else -> when (modifier.lowercase()) {
            "left" -> NavManeuver.TURN_LEFT
            "right" -> NavManeuver.TURN_RIGHT
            "slight left" -> NavManeuver.TURN_SLIGHT_LEFT
            "slight right" -> NavManeuver.TURN_SLIGHT_RIGHT
            "sharp left" -> NavManeuver.TURN_SHARP_LEFT
            "sharp right" -> NavManeuver.TURN_SHARP_RIGHT
            "uturn" -> NavManeuver.UTURN_LEFT
            else -> NavManeuver.STRAIGHT
        }
    }

    private fun buildInstruction(maneuver: NavManeuver, roadName: String?): String {
        val action = when (maneuver) {
            NavManeuver.DEPART -> "Head out"
            NavManeuver.ARRIVE -> "Arrive at destination"
            NavManeuver.TURN_LEFT -> "Turn left"
            NavManeuver.TURN_RIGHT -> "Turn right"
            NavManeuver.TURN_SLIGHT_LEFT -> "Keep left"
            NavManeuver.TURN_SLIGHT_RIGHT -> "Keep right"
            NavManeuver.TURN_SHARP_LEFT -> "Sharp left"
            NavManeuver.TURN_SHARP_RIGHT -> "Sharp right"
            NavManeuver.ROUNDABOUT_LEFT, NavManeuver.ROUNDABOUT_RIGHT -> "Take roundabout"
            NavManeuver.UTURN_LEFT, NavManeuver.UTURN_RIGHT -> "Make a U-turn"
            NavManeuver.MERGE -> "Merge"
            NavManeuver.FORK_LEFT, NavManeuver.RAMP_LEFT -> "Take left exit"
            NavManeuver.FORK_RIGHT, NavManeuver.RAMP_RIGHT -> "Take right exit"
            else -> "Continue straight"
        }
        return if (roadName != null && maneuver != NavManeuver.ARRIVE) "$action onto $roadName" else action
    }
}
