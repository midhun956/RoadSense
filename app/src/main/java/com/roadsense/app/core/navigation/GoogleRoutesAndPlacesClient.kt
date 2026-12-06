package com.roadsense.app.core.navigation

import android.content.Context
import com.roadsense.app.data.security.ApiKeyVault
import com.roadsense.app.data.security.ApiUsageTracker
import com.roadsense.app.data.security.AppIdentityInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Runtime personal-API-key client for Google Routes API v2 and Places API (New).
 * - Lazily initialized and called ONLY when navigation/search is active.
 * - Attaches X-Goog-Api-Key, X-Goog-Android-Package, and X-Goog-Android-Cert (SHA-1)
 *   so Android-restricted keys work securely.
 * - Never logs API keys; checks and updates [ApiUsageTracker] around every request.
 */
class GoogleRoutesAndPlacesClient(
    private val context: Context,
    private val apiKeyVault: ApiKeyVault,
    private val usageTracker: ApiUsageTracker
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val mediaJson = "application/json; charset=utf-8".toMediaType()
    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }
    private val appIdentity: AppIdentityInfo by lazy { ApiKeyVault.readAppIdentity(context) }

    suspend fun autocompletePlaces(
        query: String,
        biasLat: Double?,
        biasLon: Double?,
        sessionToken: String
    ): NavApiResult<List<PlaceSuggestion>> = withContext(Dispatchers.IO) {
        if (query.isBlank()) return@withContext NavApiResult.Success(emptyList())
        val apiKey = apiKeyVault.getDecryptedKey()
            ?: return@withContext NavApiResult.InvalidKey("No Google API key configured in Settings")
        if (!usageTracker.canMakeRequest()) {
            return@withContext NavApiResult.QuotaExhausted("Local monthly request budget reached")
        }

        val bodyObj = buildJsonObject {
            put("input", query.trim())
            put("sessionToken", sessionToken)
            if (biasLat != null && biasLon != null) {
                putJsonObject("origin") {
                    put("latitude", biasLat)
                    put("longitude", biasLon)
                }
                putJsonObject("locationBias") {
                    putJsonObject("circle") {
                        putJsonObject("center") {
                            put("latitude", biasLat)
                            put("longitude", biasLon)
                        }
                        put("radius", 50000.0)
                    }
                }
            }
        }

        val req = buildAuthedRequest(
            url = "https://places.googleapis.com/v1/places:autocomplete",
            apiKey = apiKey,
            fieldMask = "suggestions.placePrediction.placeId,suggestions.placePrediction.structuredFormat,suggestions.placePrediction.distanceMeters"
        ).post(bodyObj.toString().toRequestBody(mediaJson)).build()

        executeAndMap(req, isRoutes = false) { root ->
            val suggestions = root["suggestions"]?.jsonArray ?: JsonArray(emptyList())
            val out = suggestions.mapNotNull { el ->
                val pred = el.jsonObject["placePrediction"]?.jsonObject ?: return@mapNotNull null
                val placeId = pred["placeId"]?.jsonPrimitive?.content ?: return@mapNotNull null
                val struct = pred["structuredFormat"]?.jsonObject
                val main = struct?.get("mainText")?.jsonObject?.get("text")?.jsonPrimitive?.content ?: return@mapNotNull null
                val secondary = struct["secondaryText"]?.jsonObject?.get("text")?.jsonPrimitive?.content ?: ""
                PlaceSuggestion(placeId = placeId, primaryText = main, secondaryText = secondary,
                    distanceMeters = pred["distanceMeters"]?.jsonPrimitive?.intOrNull)
            }
            NavApiResult.Success(out.sortedBy { it.distanceMeters ?: Int.MAX_VALUE })
        }
    }

    suspend fun fetchPlaceDetails(placeId: String, sessionToken: String): NavApiResult<PlaceSuggestion> = withContext(Dispatchers.IO) {
        val apiKey = apiKeyVault.getDecryptedKey()
            ?: return@withContext NavApiResult.InvalidKey("No Google API key configured in Settings")
        if (!usageTracker.canMakeRequest()) {
            return@withContext NavApiResult.QuotaExhausted("Local monthly request budget reached")
        }

        val req = buildAuthedRequest(
            url = "https://places.googleapis.com/v1/places/$placeId?sessionToken=$sessionToken",
            apiKey = apiKey,
            fieldMask = "id,displayName,formattedAddress,location"
        ).get().build()

        executeAndMap(req, isRoutes = false) { root ->
            val loc = root["location"]?.jsonObject
            val lat = loc?.get("latitude")?.jsonPrimitive?.doubleOrNull
            val lon = loc?.get("longitude")?.jsonPrimitive?.doubleOrNull
            val name = root["displayName"]?.jsonObject?.get("text")?.jsonPrimitive?.content ?: "Destination"
            val addr = root["formattedAddress"]?.jsonPrimitive?.content ?: ""
            if (lat == null || lon == null) {
                NavApiResult.NoRoute("Selected place has no coordinates")
            } else {
                NavApiResult.Success(PlaceSuggestion(placeId, name, addr, lat, lon))
            }
        }
    }

    suspend fun searchNearbyPlaces(
        lat: Double,
        lon: Double,
        radiusMeters: Double = 2500.0,
        category: PlaceCategory? = null
    ): NavApiResult<List<PlaceSuggestion>> = withContext(Dispatchers.IO) {
        val apiKey = apiKeyVault.getDecryptedKey()
            ?: return@withContext NavApiResult.InvalidKey("No Google API key configured in Settings")
        if (!usageTracker.canMakeRequest()) {
            return@withContext NavApiResult.QuotaExhausted("Local monthly request budget reached")
        }

        val bodyObj = buildJsonObject {
            put("maxResultCount", 12)
            if (category != null) put("rankPreference", "DISTANCE")
            putJsonArray("includedTypes") {
                val types = category?.let { listOf(it.googleType) }
                    ?: listOf("gas_station", "restaurant", "cafe", "parking")
                types.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) }
            }
            putJsonObject("locationRestriction") {
                putJsonObject("circle") {
                    putJsonObject("center") {
                        put("latitude", lat)
                        put("longitude", lon)
                    }
                    put("radius", radiusMeters)
                }
            }
        }

        val req = buildAuthedRequest(
            url = "https://places.googleapis.com/v1/places:searchNearby",
            apiKey = apiKey,
            fieldMask = "places.id,places.displayName,places.formattedAddress,places.location"
        ).post(bodyObj.toString().toRequestBody(mediaJson)).build()

        executeAndMap(req, isRoutes = false) { root ->
            val places = root["places"]?.jsonArray ?: JsonArray(emptyList())
            val out = places.mapNotNull { el ->
                val obj = el.jsonObject
                val id = obj["id"]?.jsonPrimitive?.content ?: return@mapNotNull null
                val name = obj["displayName"]?.jsonObject?.get("text")?.jsonPrimitive?.content ?: return@mapNotNull null
                val addr = obj["formattedAddress"]?.jsonPrimitive?.content ?: ""
                val loc = obj["location"]?.jsonObject
                val pLat = loc?.get("latitude")?.jsonPrimitive?.doubleOrNull ?: return@mapNotNull null
                val pLon = loc["longitude"]?.jsonPrimitive?.doubleOrNull ?: return@mapNotNull null
                PlaceSuggestion(id, name, addr, pLat, pLon)
            }
            NavApiResult.Success(out)
        }
    }

    suspend fun computeRoute(
        originLat: Double,
        originLon: Double,
        destLat: Double,
        destLon: Double,
        destName: String,
        isTwoWheeler: Boolean
    ): NavApiResult<NavRoute> = withContext(Dispatchers.IO) {
        val apiKey = apiKeyVault.getDecryptedKey()
            ?: return@withContext NavApiResult.InvalidKey("No Google API key configured in Settings")
        if (!usageTracker.canMakeRequest()) {
            return@withContext NavApiResult.QuotaExhausted("Local monthly request budget reached")
        }

        val travelMode = if (isTwoWheeler) "TWO_WHEELER" else "DRIVE"
        val bodyObj = buildJsonObject {
            putJsonObject("origin") {
                putJsonObject("location") {
                    putJsonObject("latLng") {
                        put("latitude", originLat)
                        put("longitude", originLon)
                    }
                }
            }
            putJsonObject("destination") {
                putJsonObject("location") {
                    putJsonObject("latLng") {
                        put("latitude", destLat)
                        put("longitude", destLon)
                    }
                }
            }
            put("travelMode", travelMode)
            put("routingPreference", "TRAFFIC_AWARE_OPTIMAL")
            put("polylineQuality", "HIGH_QUALITY")
            put("languageCode", "en-US")
            put("units", "METRIC")
            putJsonArray("extraComputations") {
                add(kotlinx.serialization.json.JsonPrimitive("TRAFFIC_ON_POLYLINE"))
            }
        }

        val fieldMask = "routes.duration,routes.staticDuration,routes.distanceMeters," +
            "routes.polyline.encodedPolyline," +
            "routes.travelAdvisory.speedReadingIntervals," +
            "routes.legs.steps.distanceMeters,routes.legs.steps.staticDuration," +
            "routes.legs.steps.polyline.encodedPolyline,routes.legs.steps.navigationInstruction"

        val req = buildAuthedRequest(
            url = "https://routes.googleapis.com/directions/v2:computeRoutes",
            apiKey = apiKey,
            fieldMask = fieldMask
        ).post(bodyObj.toString().toRequestBody(mediaJson)).build()

        executeAndMap(req, isRoutes = true) { root ->
            val routes = root["routes"]?.jsonArray
            val first = routes?.firstOrNull()?.jsonObject
                ?: return@executeAndMap NavApiResult.NoRoute("No route found for this destination")
            parseRoute(first, travelMode, destName, NavLatLng(destLat, destLon))
        }
    }

    private fun parseRoute(
        routeObj: JsonObject,
        travelMode: String,
        destName: String,
        destination: NavLatLng
    ): NavApiResult<NavRoute> {
        val totalDist = routeObj["distanceMeters"]?.jsonPrimitive?.intOrNull ?: 0
        val totalDur = parseDurationSec(routeObj["duration"]?.jsonPrimitive?.content)
        val staticDur = parseDurationSec(routeObj["staticDuration"]?.jsonPrimitive?.content)
        val encodedFull = routeObj["polyline"]?.jsonObject?.get("encodedPolyline")?.jsonPrimitive?.content ?: ""
        val fullPoly = PolylineCodec.decode(encodedFull)
        if (fullPoly.isEmpty()) return NavApiResult.NoRoute("Route geometry was empty")

        val intervals = routeObj["travelAdvisory"]?.jsonObject
            ?.get("speedReadingIntervals")?.jsonArray ?: JsonArray(emptyList())
        val trafficSpans = intervals.mapNotNull { el ->
            val obj = el.jsonObject
            val start = obj["startPolylinePointIndex"]?.jsonPrimitive?.intOrNull ?: 0
            val end = obj["endPolylinePointIndex"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
            val speed = TrafficSpeed.fromGoogleString(obj["speed"]?.jsonPrimitive?.content)
            TrafficSpan(start, end, speed)
        }

        val legs = routeObj["legs"]?.jsonArray ?: JsonArray(emptyList())
        val steps = mutableListOf<NavStep>()
        for (leg in legs) {
            val legSteps = leg.jsonObject["steps"]?.jsonArray ?: continue
            for (st in legSteps) {
                val obj = st.jsonObject
                val dist = obj["distanceMeters"]?.jsonPrimitive?.intOrNull ?: 0
                val dur = parseDurationSec(obj["staticDuration"]?.jsonPrimitive?.content)
                val stepPoly = PolylineCodec.decode(
                    obj["polyline"]?.jsonObject?.get("encodedPolyline")?.jsonPrimitive?.content ?: ""
                )
                val navInst = obj["navigationInstruction"]?.jsonObject
                val maneuver = NavManeuver.fromGoogleString(navInst?.get("maneuver")?.jsonPrimitive?.content)
                val instr = navInst?.get("instructions")?.jsonPrimitive?.content ?: "Continue"
                steps.add(NavStep(maneuver, instr, dist, dur, stepPoly))
            }
        }

        return NavApiResult.Success(
            NavRoute(
                travelMode = travelMode,
                totalDistanceMeters = totalDist,
                totalDurationSeconds = totalDur,
                staticDurationSeconds = staticDur,
                fullPolyline = fullPoly,
                trafficSpans = trafficSpans,
                steps = steps,
                destinationName = destName,
                destination = destination
            )
        )
    }

    private fun buildAuthedRequest(url: String, apiKey: String, fieldMask: String): Request.Builder {
        val builder = Request.Builder()
            .url(url)
            .header("X-Goog-Api-Key", apiKey)
            .header("X-Goog-FieldMask", fieldMask)
            .header("X-Goog-Android-Package", appIdentity.packageName)
        if (appIdentity.sha1HeaderHex.isNotEmpty()) {
            builder.header("X-Goog-Android-Cert", appIdentity.sha1HeaderHex)
        }
        return builder
    }

    private suspend fun <T> executeAndMap(
        request: Request,
        isRoutes: Boolean,
        parser: (JsonObject) -> NavApiResult<T>
    ): NavApiResult<T> {
        return try {
            httpClient.newCall(request).execute().use { resp ->
                val bodyStr = resp.body?.string().orEmpty()
                when (resp.code) {
                    in 200..299 -> {
                        if (isRoutes) usageTracker.recordRoutesCall() else usageTracker.recordPlacesCall()
                        val root = json.parseToJsonElement(bodyStr).jsonObject
                        parser(root)
                    }
                    401, 403 -> {
                        val googleMsg = extractGoogleErrorMessage(bodyStr)
                        val msg = googleMsg ?: "API key rejected (${resp.code}). Enable 'Places API (New)' & 'Routes API', billing, and check SHA-1 restriction."
                        usageTracker.recordError(msg)
                        NavApiResult.InvalidKey(msg)
                    }
                    429 -> {
                        val msg = extractGoogleErrorMessage(bodyStr) ?: "Google API quota exhausted (429)."
                        usageTracker.recordError(msg)
                        NavApiResult.QuotaExhausted(msg)
                    }
                    else -> {
                        val googleMsg = extractGoogleErrorMessage(bodyStr)
                        val msg = googleMsg ?: "Google API error (${resp.code})"
                        usageTracker.recordError(msg)
                        NavApiResult.NetworkError(msg)
                    }
                }
            }
        } catch (e: IOException) {
            NavApiResult.NetworkError("Network unavailable: ${e.message ?: "offline"}")
        } catch (e: Exception) {
            NavApiResult.NetworkError("Navigation parse error")
        }
    }

    private fun extractGoogleErrorMessage(bodyStr: String): String? {
        if (bodyStr.isBlank()) return null
        return runCatching {
            val root = json.parseToJsonElement(bodyStr).jsonObject
            root["error"]?.jsonObject?.get("message")?.jsonPrimitive?.content
                ?.replace(Regex("AIza[0-9A-Za-z_-]{10,}"), "[REDACTED_KEY]")
                ?.take(180)
        }.getOrNull()
    }

    private fun parseDurationSec(raw: String?): Int {
        if (raw.isNullOrBlank()) return 0
        return raw.removeSuffix("s").toDoubleOrNull()?.toInt() ?: 0
    }
}
