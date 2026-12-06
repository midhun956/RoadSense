package com.roadsense.app.map

import android.content.Context
import com.roadsense.app.BuildConfig
import com.roadsense.app.core.model.RoadSurfaceQuality
import com.roadsense.app.core.navigation.NavRoute
import com.roadsense.app.core.navigation.TrafficSpeed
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

    fun applyDarkTheme(style: org.maplibre.android.maps.Style) {
        style.light?.apply {
            setColor(android.graphics.Color.WHITE)
            setIntensity(0.45f)
        }
        style.layers.forEach { layer ->
            val id = layer.id.lowercase()
            if (id.startsWith("roadsense-")) return@forEach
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
                        PropertyFactory.fillExtrusionHeight(heightExpr)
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
        if (points.size < 2) {
            style.getSourceAs<GeoJsonSource>("roadsense-route-source")
                ?.setGeoJson(FeatureCollection.fromFeatures(emptyList()))
            return
        }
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
            val layer = LineLayer(layerId, sourceId).withProperties(
                PropertyFactory.lineWidth(5.5f),
                PropertyFactory.lineColor(org.maplibre.android.style.expressions.Expression.get("color")),
                PropertyFactory.lineCap(org.maplibre.android.style.layers.Property.LINE_CAP_ROUND),
                PropertyFactory.lineJoin(org.maplibre.android.style.layers.Property.LINE_JOIN_ROUND)
            )
            val anchor = listOf("roadsense-nav-casing-layer", "roadsense-vehicle-layer")
                .firstOrNull { style.getLayer(it) != null }
            if (anchor == null) style.addLayer(layer) else style.addLayerBelow(layer, anchor)
        }
    }

    fun updateNavigationRouteLayers(
        style: org.maplibre.android.maps.Style,
        navRoute: NavRoute?
    ) {
        val casingSourceId = "roadsense-nav-casing-source"
        val casingLayerId = "roadsense-nav-casing-layer"
        val routeSourceId = "roadsense-nav-route-source"
        val routeLayerId = "roadsense-nav-route-layer"
        val destHaloSourceId = "roadsense-nav-dest-halo-source"
        val destHaloLayerId = "roadsense-nav-dest-halo-layer"
        val destSourceId = "roadsense-nav-dest-source"
        val destLayerId = "roadsense-nav-dest-layer"

        fun addBelowVehicleOrTop(layer: org.maplibre.android.style.layers.Layer) {
            if (style.getLayer("roadsense-vehicle-layer") != null) {
                style.addLayerBelow(layer, "roadsense-vehicle-layer")
            } else {
                style.addLayer(layer)
            }
        }

        // 1. Route Outer Casing (dark navy/indigo glow border so route pops cleanly)
        val casingFeatures = if (navRoute != null && navRoute.fullPolyline.size >= 2) {
            val pts = navRoute.fullPolyline.map { Point.fromLngLat(it.lon, it.lat) }
            listOf(Feature.fromGeometry(LineString.fromLngLats(pts)))
        } else emptyList()
        val casingFc = FeatureCollection.fromFeatures(casingFeatures)
        val existingCasing = style.getSourceAs<GeoJsonSource>(casingSourceId)
        if (existingCasing != null) {
            existingCasing.setGeoJson(casingFc)
        } else if (casingFeatures.isNotEmpty()) {
            style.addSource(GeoJsonSource(casingSourceId, casingFc))
            addBelowVehicleOrTop(
                LineLayer(casingLayerId, casingSourceId).withProperties(
                    PropertyFactory.lineWidth(9.5f),
                    PropertyFactory.lineColor("#1E3A8A"),
                    PropertyFactory.lineOpacity(0.92f),
                    PropertyFactory.lineCap(org.maplibre.android.style.layers.Property.LINE_CAP_ROUND),
                    PropertyFactory.lineJoin(org.maplibre.android.style.layers.Property.LINE_JOIN_ROUND)
                )
            )
        }

        // 2. Highlighted Navigation Route Core with Traffic Colors
        val routeFeatures = mutableListOf<Feature>()
        if (navRoute != null && navRoute.fullPolyline.size >= 2) {
            val poly = navRoute.fullPolyline
            if (navRoute.trafficSpans.isNotEmpty()) {
                for (span in navRoute.trafficSpans) {
                    val start = span.startIndex.coerceIn(0, poly.lastIndex)
                    val end = span.endIndex.coerceIn(start, poly.lastIndex)
                    if (end <= start) continue
                    val pts = (start..end).map { Point.fromLngLat(poly[it].lon, poly[it].lat) }
                    val color = when (span.speed) {
                        TrafficSpeed.NORMAL -> "#4285F4"
                        TrafficSpeed.SLOW -> "#F59E0B"
                        TrafficSpeed.TRAFFIC_JAM -> "#EF4444"
                        TrafficSpeed.UNKNOWN -> "#38BDF8"
                    }
                    routeFeatures.add(Feature.fromGeometry(LineString.fromLngLats(pts)).apply {
                        addStringProperty("color", color)
                    })
                }
            } else {
                val pts = poly.map { Point.fromLngLat(it.lon, it.lat) }
                routeFeatures.add(Feature.fromGeometry(LineString.fromLngLats(pts)).apply {
                    addStringProperty("color", "#4285F4")
                })
            }
        }
        val routeFc = FeatureCollection.fromFeatures(routeFeatures)
        val existingRoute = style.getSourceAs<GeoJsonSource>(routeSourceId)
        if (existingRoute != null) {
            existingRoute.setGeoJson(routeFc)
        } else if (routeFeatures.isNotEmpty()) {
            style.addSource(GeoJsonSource(routeSourceId, routeFc))
            addBelowVehicleOrTop(
                LineLayer(routeLayerId, routeSourceId).withProperties(
                    PropertyFactory.lineWidth(5.5f),
                    PropertyFactory.lineColor(org.maplibre.android.style.expressions.Expression.get("color")),
                    PropertyFactory.lineCap(org.maplibre.android.style.layers.Property.LINE_CAP_ROUND),
                    PropertyFactory.lineJoin(org.maplibre.android.style.layers.Property.LINE_JOIN_ROUND)
                )
            )
        }

        // 3. Destination Halo + Target Pin
        val destFeatures = if (navRoute != null) {
            listOf(Feature.fromGeometry(Point.fromLngLat(navRoute.roadEndpoint.lon, navRoute.roadEndpoint.lat)))
        } else emptyList()
        val destFc = FeatureCollection.fromFeatures(destFeatures)
        val existingDestHalo = style.getSourceAs<GeoJsonSource>(destHaloSourceId)
        if (existingDestHalo != null) {
            existingDestHalo.setGeoJson(destFc)
        } else if (destFeatures.isNotEmpty()) {
            style.addSource(GeoJsonSource(destHaloSourceId, destFc))
            addBelowVehicleOrTop(
                org.maplibre.android.style.layers.CircleLayer(destHaloLayerId, destHaloSourceId).withProperties(
                    PropertyFactory.circleRadius(18f),
                    PropertyFactory.circleColor("#EF4444"),
                    PropertyFactory.circleOpacity(0.24f)
                )
            )
        }
        val existingDest = style.getSourceAs<GeoJsonSource>(destSourceId)
        if (existingDest != null) {
            existingDest.setGeoJson(destFc)
        } else if (destFeatures.isNotEmpty()) {
            style.addSource(GeoJsonSource(destSourceId, destFc))
            addBelowVehicleOrTop(
                org.maplibre.android.style.layers.CircleLayer(destLayerId, destSourceId).withProperties(
                    PropertyFactory.circleRadius(9.5f),
                    PropertyFactory.circleColor("#EF4444"),
                    PropertyFactory.circleStrokeWidth(3f),
                    PropertyFactory.circleStrokeColor("#FFFFFF")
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
