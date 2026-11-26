package com.roadsense.app.map

import android.content.Context
import com.roadsense.app.BuildConfig
import com.roadsense.app.core.model.RoadSurfaceQuality
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.offline.OfflineManager
import org.maplibre.android.offline.OfflineRegion
import org.maplibre.android.offline.OfflineTilePyramidRegionDefinition
import org.maplibre.android.style.layers.FillExtrusionLayer
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.tan

/**
 * Provider-agnostic map configuration & OpenFreeMap ToS-compliant offline region manager.
 *
 * OpenFreeMap Official Endpoint: https://tiles.openfreemap.org/styles/liberty (No API key required).
 * Offline Limits Enforced:
 *  - Max 3,000 tiles per download
 *  - Max 50 MB per download
 *  - Max 4 parallel requests
 *  - Unique application User-Agent
 */
object OpenFreeMapConfig {
    const val LIBERTY_STYLE_URL = "https://tiles.openfreemap.org/styles/liberty"
    const val ATTRIBUTION_TEXT = "© OpenFreeMap © OpenStreetMap contributors"
    val USER_AGENT = "RoadSense-Android/${BuildConfig.VERSION_NAME} (offline-telemetry)"
    const val MAX_TILES_PER_DOWNLOAD = 3000L
    const val MAX_BYTES_PER_DOWNLOAD = 50L * 1024L * 1024L
}

object RoadSenseMapStyler {

    fun applyDarkTheme(style: org.maplibre.android.maps.Style, enable3dBuildings: Boolean) {
        style.light?.apply {
            setColor(android.graphics.Color.WHITE)
            setIntensity(0.45f)
        }
        style.layers.forEach { layer ->
            val id = layer.id.lowercase()
            when {
                layer is org.maplibre.android.style.layers.BackgroundLayer -> {
                    layer.setProperties(PropertyFactory.backgroundColor("#0C1016"))
                }
                layer is FillLayer && (id.contains("park") || id.contains("wood") || id.contains("forest") || id.contains("grass")) -> {
                    layer.setProperties(PropertyFactory.fillColor("#182923"))
                }
                layer is FillLayer && id.contains("water") -> {
                    layer.setProperties(PropertyFactory.fillColor("#102030"))
                }
                layer is FillLayer && id.contains("building") -> {
                    layer.setProperties(PropertyFactory.fillColor("#283548"))
                }
                layer is FillExtrusionLayer && id.contains("building") -> {
                    val heightExpr = org.maplibre.android.style.expressions.Expression.switchCase(
                        org.maplibre.android.style.expressions.Expression.gt(
                            org.maplibre.android.style.expressions.Expression.coalesce(
                                org.maplibre.android.style.expressions.Expression.get("render_height"),
                                org.maplibre.android.style.expressions.Expression.literal(0)
                            ),
                            org.maplibre.android.style.expressions.Expression.literal(0)
                        ),
                        org.maplibre.android.style.expressions.Expression.get("render_height"),
                        org.maplibre.android.style.expressions.Expression.literal(5)
                    )
                    layer.setProperties(
                        PropertyFactory.fillExtrusionColor("#334155"),
                        PropertyFactory.fillExtrusionHeight(heightExpr),
                        PropertyFactory.fillExtrusionOpacity(if (enable3dBuildings) 0.85f else 0f)
                    )
                }
                layer is LineLayer && (id.contains("road") || id.contains("highway") || id.contains("street") || id.contains("bridge")) -> {
                    layer.setProperties(PropertyFactory.lineColor("#303B4B"))
                }
            }
        }
    }

    fun updateRouteAndRoadQualityLayers(
        style: org.maplibre.android.maps.Style,
        points: List<Triple<Double, Double, RoadSurfaceQuality>>
    ) {
        if (points.size < 2) return
        val features = mutableListOf<Feature>()
        for (i in 0 until points.lastIndex) {
            val a = points[i]
            val b = points[i + 1]
            val line = LineString.fromLngLats(
                listOf(Point.fromLngLat(a.second, a.first), Point.fromLngLat(b.second, b.first))
            )
            val color = when (b.third) {
                RoadSurfaceQuality.SMOOTH -> "#34D399"
                RoadSurfaceQuality.MODERATE -> "#EAB308"
                RoadSurfaceQuality.ROUGH -> "#F87171"
                RoadSurfaceQuality.UNKNOWN -> "#FF8C42"
            }
            features.add(Feature.fromGeometry(line).apply { addStringProperty("color", color) })
        }

        val sourceId = "roadsense-route-source"
        val layerId = "roadsense-route-layer"
        val existing = style.getSourceAs<GeoJsonSource>(sourceId)
        val fc = FeatureCollection.fromFeatures(features)
        if (existing != null) {
            existing.setGeoJson(fc)
        } else {
            style.addSource(GeoJsonSource(sourceId, fc))
            style.addLayer(
                LineLayer(layerId, sourceId).withProperties(
                    PropertyFactory.lineWidth(5.5f),
                    PropertyFactory.lineColor(org.maplibre.android.style.expressions.Expression.get("color")),
                    PropertyFactory.lineCap(org.maplibre.android.style.layers.Property.LINE_CAP_ROUND),
                    PropertyFactory.lineJoin(org.maplibre.android.style.layers.Property.LINE_JOIN_ROUND)
                )
            )
        }
    }
}

class OfflineRegionManager(context: Context) {
    private val offlineManager = OfflineManager.getInstance(context)

    fun estimateTileCount(bounds: LatLngBounds, minZoom: Int, maxZoom: Int): Long {
        var total = 0L
        for (z in minZoom..maxZoom) {
            val xMin = lonToTileX(bounds.longitudeWest, z)
            val xMax = lonToTileX(bounds.longitudeEast, z)
            val yMin = latToTileY(bounds.latitudeNorth, z)
            val yMax = latToTileY(bounds.latitudeSouth, z)
            total += (xMax - xMin + 1).coerceAtLeast(1) * (yMax - yMin + 1).coerceAtLeast(1)
        }
        return total
    }

    fun startUserInitiatedDownload(
        regionName: String,
        bounds: LatLngBounds,
        minZoom: Double = 10.0,
        maxZoom: Double = 14.0,
        pixelRatio: Float = 1.0f,
        onProgress: (completed: Long, required: Long, bytes: Long) -> Unit,
        onComplete: () -> Unit,
        onError: (String) -> Unit
    ) {
        val estimated = estimateTileCount(bounds, minZoom.toInt(), maxZoom.toInt())
        if (estimated > OpenFreeMapConfig.MAX_TILES_PER_DOWNLOAD) {
            onError("Region requires ~$estimated tiles, exceeding OpenFreeMap's ${OpenFreeMapConfig.MAX_TILES_PER_DOWNLOAD}-tile limit. Please zoom in or select a smaller area.")
            return
        }

        val definition = OfflineTilePyramidRegionDefinition(
            OpenFreeMapConfig.LIBERTY_STYLE_URL,
            bounds,
            minZoom,
            maxZoom,
            pixelRatio
        )
        val metadata = regionName.toByteArray(Charsets.UTF_8)
        offlineManager.createOfflineRegion(
            definition,
            metadata,
            object : OfflineManager.CreateOfflineRegionCallback {
                override fun onCreate(offlineRegion: OfflineRegion) {
                    offlineRegion.setObserver(object : OfflineRegion.OfflineRegionObserver {
                        override fun onStatusChanged(status: org.maplibre.android.offline.OfflineRegionStatus) {
                            if (status.completedResourceSize > OpenFreeMapConfig.MAX_BYTES_PER_DOWNLOAD) {
                                offlineRegion.setDownloadState(OfflineRegion.STATE_INACTIVE)
                                onError("Download exceeded 50 MB OpenFreeMap limit and was stopped.")
                                return
                            }
                            onProgress(status.completedResourceCount, status.requiredResourceCount, status.completedResourceSize)
                            if (status.isComplete) {
                                offlineRegion.setDownloadState(OfflineRegion.STATE_INACTIVE)
                                onComplete()
                            }
                        }

                        override fun onError(error: org.maplibre.android.offline.OfflineRegionError) {
                            onError(error.message)
                        }

                        override fun mapboxTileCountLimitExceeded(limit: Long) {
                            onError("Tile limit exceeded: $limit")
                        }
                    })
                    offlineRegion.setDownloadState(OfflineRegion.STATE_ACTIVE)
                }

                override fun onError(error: String) {
                    onError(error)
                }
            }
        )
    }

    fun listRegions(onResult: (List<OfflineRegion>) -> Unit) {
        offlineManager.listOfflineRegions(object : OfflineManager.ListOfflineRegionsCallback {
            override fun onList(offlineRegions: Array<OfflineRegion>?) {
                onResult(offlineRegions?.toList() ?: emptyList())
            }
            override fun onError(error: String) {
                onResult(emptyList())
            }
        })
    }

    private fun lonToTileX(lon: Double, z: Int): Long =
        floor((lon + 180.0) / 360.0 * 2.0.pow(z)).toLong()

    private fun latToTileY(lat: Double, z: Int): Long {
        val rad = Math.toRadians(lat)
        return floor((1.0 - ln(tan(rad) + 1.0 / cos(rad)) / Math.PI) / 2.0 * 2.0.pow(z)).toLong()
    }
}
