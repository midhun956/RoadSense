@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package com.roadsense.app.core.navigation

import com.roadsense.app.map.OpenFreeMapConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.protobuf.ProtoNumber
import kotlinx.serialization.protobuf.ProtoPacked
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.Locale
import kotlin.math.*

enum class PlaceCategory(val label: String, val osmType: String, val googleType: String) {
    FUEL("Fuel", "fuel", "gas_station"),
    RESTAURANT("Restaurant", "restaurant", "restaurant"),
    CAFE("Cafe", "cafe", "cafe"),
    HOSPITAL("Hospital", "hospital", "hospital"),
    PARKING("Parking", "parking", "parking")
}

private const val VILLAGE_ZOOM = 12

// Only the fields needed from a Mapbox Vector Tile. Other layers can be skipped without decoding their features.
@Serializable private class VectorTile(@ProtoNumber(3) val layers: List<ByteArray> = emptyList())
@Serializable private class LayerName(@ProtoNumber(1) val name: String)
@Serializable private class PoiLayer(
    @ProtoNumber(2) val features: List<TileFeature> = emptyList(),
    @ProtoNumber(3) val keys: List<String> = emptyList(),
    @ProtoNumber(4) val values: List<TagValue> = emptyList(),
    @ProtoNumber(5) val extent: Int = 4096
)
@Serializable private class TagValue(@ProtoNumber(1) val text: String = "")
@Serializable private class TileFeature(
    @ProtoNumber(1) val id: Long = 0,
    @ProtoNumber(2) @ProtoPacked val tags: List<Int> = emptyList(),
    @ProtoNumber(3) val type: Int = 0,
    @ProtoNumber(4) @ProtoPacked val geometry: List<Int> = emptyList()
)

internal data class MapSearchPoint(val category: PlaceCategory?, val place: PlaceSuggestion)
internal data class PoiTile(val x: Int, val y: Int, val zoom: Int) {
    companion object {
        fun at(lat: Double, lon: Double, zoom: Int): PoiTile {
            val width = 1 shl zoom
            val rad = Math.toRadians(lat.coerceIn(-85.05112878, 85.05112878))
            return PoiTile(floor((lon + 180) / 360 * width).toInt().mod(width),
                floor((1 - asinh(tan(rad)) / PI) / 2 * width).toInt().coerceIn(0, width - 1), zoom)
        }
    }

    fun decode(bytes: ByteArray): List<MapSearchPoint> {
        val tile = ProtoBuf.decodeFromByteArray(VectorTile.serializer(), bytes)
        val locality = zoom == VILLAGE_ZOOM
        val layerName = if (locality) "place" else "poi"
        val raw = tile.layers.firstOrNull { ProtoBuf.decodeFromByteArray(LayerName.serializer(), it).name == layerName }
            ?: return emptyList()
        val layer = ProtoBuf.decodeFromByteArray(PoiLayer.serializer(), raw)
        fun delta(value: Int) = (value ushr 1) xor -(value and 1)
        return layer.features.mapNotNull { feature ->
            if (feature.type != 1 || feature.geometry.size < 3 || feature.geometry[0] and 7 != 1) return@mapNotNull null
            val tags = mutableMapOf<String, String>()
            for (i in 0 until feature.tags.lastIndex step 2) {
                val key = layer.keys.getOrNull(feature.tags[i]) ?: continue
                tags[key] = layer.values.getOrNull(feature.tags[i + 1])?.text.orEmpty()
            }
            val type = tags["subclass"]?.ifBlank { null } ?: tags["class"]
            val category = PlaceCategory.entries.firstOrNull { it.osmType == type }
            if (locality && type !in setOf("city", "town", "village", "hamlet", "suburb", "neighbourhood", "quarter")) return@mapNotNull null
            val globalX = x.toLong() * layer.extent + delta(feature.geometry[1])
            val globalY = y.toLong() * layer.extent + delta(feature.geometry[2])
            val world = (1 shl zoom).toDouble() * layer.extent
            val lon = ((globalX / world * 360 + 360) % 360) - 180
            val lat = Math.toDegrees(atan(sinh(PI * (1 - 2 * globalY / world))))
            val localName = tags["name"]?.takeIf { it.isNotBlank() }
            val englishName = (tags["name:en"] ?: tags["name_en"])?.takeIf { it.isNotBlank() }
            val name = when {
                localName == null -> englishName
                englishName == null -> localName
                localName.equals(englishName, true) -> englishName
                localName.contains(englishName, true) -> localName
                else -> "$localName ($englishName)"
            }
            val coordinates = String.format(Locale.US, "%.5f, %.5f", lat, lon)
            val id = if (feature.id != 0L) feature.id.toString() else "${globalX}_${globalY}_${name.orEmpty()}"
            if (locality && name == null) return@mapNotNull null
            val primary = name ?: category?.label ?: return@mapNotNull null
            val description = if (locality) "${type.orEmpty().replaceFirstChar { it.uppercase() }} · $coordinates" else coordinates
            val placeId = when {
                locality -> "osm_place_$id"
                category != null -> "osm_poi_${category.name}_$id"
                else -> "osm_poi_$id"
            }
            MapSearchPoint(category, PlaceSuggestion(placeId,
                primary, description, lat, lon))
        }
    }
}

internal class NearbyCategorySearch(private val http: OkHttpClient) {
    private val dispatcher = Dispatchers.IO.limitedParallelism(3)
    private val tiles = LinkedHashMap<String, List<MapSearchPoint>>(64, 0.75f, true)
    private val tileLocks = Array(32) { Any() }
    private var tileTemplate = ""
    private var templateTime = 0L

    @Synchronized private fun template(): String {
        if (tileTemplate.isEmpty() || System.nanoTime() - templateTime > 3_600_000_000_000L) {
            val json = Json.parseToJsonElement(fetch("https://tiles.openfreemap.org/planet").decodeToString()).jsonObject
            tileTemplate = json.getValue("tiles").jsonArray.first().jsonPrimitive.content
            templateTime = System.nanoTime()
        }
        return tileTemplate
    }

    private fun fetch(url: String, allowMissingTile: Boolean = false): ByteArray {
        val req = Request.Builder().url(url).header("User-Agent", OpenFreeMapConfig.USER_AGENT).build()
        return http.newCall(req).execute().use { res ->
            if (allowMissingTile && res.code in listOf(204, 404)) return@use byteArrayOf()
            if (!res.isSuccessful) throw IOException("Map service HTTP ${res.code}")
            res.body?.bytes() ?: throw IOException("Empty map response")
        }
    }

    private fun places(tile: PoiTile, template: String): List<MapSearchPoint> {
        val url = template.replace("{z}", tile.zoom.toString()).replace("{x}", tile.x.toString()).replace("{y}", tile.y.toString())
        synchronized(tileLocks[url.hashCode().mod(tileLocks.size)]) {
            synchronized(tiles) { tiles[url]?.let { return it } }
            val result = tile.decode(fetch(url, allowMissingTile = true))
            synchronized(tiles) {
                tiles[url] = result
                if (tiles.size > 64) tiles.remove(tiles.keys.first())
            }
            return result
        }
    }

    suspend fun search(category: PlaceCategory, lat: Double, lon: Double) =
        searchTiles(14, lat, lon, category, "")

    suspend fun searchNames(query: String, lat: Double, lon: Double, landmarks: Boolean = false, wider: Boolean = false) =
        searchTiles(if (landmarks) 14 else VILLAGE_ZOOM, lat, lon, null, query, wider)

    private suspend fun searchTiles(zoom: Int, lat: Double, lon: Double, category: PlaceCategory?, query: String,
                                    wider: Boolean = false): NavApiResult<List<PlaceSuggestion>> =
        withContext(dispatcher) {
            try {
                val base = template()
                val width = 1 shl zoom
                val center = PoiTile.at(lat, lon, zoom)
                val queryKey = PlaceNames.key(query)
                val rings = if (wider) 2 else 1
                val nearby = buildList {
                    for (y in (center.y - rings).coerceAtLeast(0)..(center.y + rings).coerceAtMost(width - 1)) {
                        for (dx in -rings..rings) add(PoiTile((center.x + dx).mod(width), y, zoom))
                    }
                }
                val results = mutableListOf<PlaceSuggestion>()
                var receivedTile = false
                for (batch in nearby.chunked(3)) {
                    val decoded = coroutineScope { batch.map { tile -> async {
                        try { places(tile, base) } catch (_: IOException) { null }
                    } }.awaitAll().filterNotNull() }
                    if (decoded.isNotEmpty()) receivedTile = true
                    for (tile in decoded) for (entry in tile) {
                        if (category != null && entry.category != category) continue
                        val p = entry.place
                        if (category == null && PlaceNames.nameScore(queryKey, p.primaryText) == Int.MAX_VALUE) continue
                        val distance = RouteGeometry.haversineMeters(lat, lon, p.lat!!, p.lon!!).toInt()
                        if (zoom == VILLAGE_ZOOM || distance <= (if (wider) 6000 else 3500)) results.add(p.copy(distanceMeters = distance))
                    }
                }
                if (!receivedTile) throw IOException("Nearby map tiles unavailable")
                NavApiResult.Success(if (category == null) PlaceNames.merge(query, results)
                    else results.distinctBy { it.placeId }.sortedBy { it.distanceMeters }.take(12))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                NavApiResult.NetworkError("Nearby map data is unavailable. Check your connection and tap Search to retry.")
            }
        }
}
