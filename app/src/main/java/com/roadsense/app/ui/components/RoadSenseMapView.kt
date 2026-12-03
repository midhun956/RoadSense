package com.roadsense.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.first
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.roadsense.app.core.model.RoadSurfaceQuality
import com.roadsense.app.map.OpenFreeMapConfig
import com.roadsense.app.map.RoadSenseMapStyler
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.FillExtrusionLayer
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.Point
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Lifecycle-aware, Google-Maps-style MapLibre Compose host using OpenFreeMap Liberty.
 * Runs a single frame-synchronized interpolation loop (`withFrameNanos`) capped to [maxFps]
 * to glide between 1 Hz GNSS fixes, apply stationary drift gating, show a GNSS accuracy halo,
 * and rotate smoothly with gyro-stabilized heading without triggering Compose recompositions.
 */
@Composable
fun RoadSenseMapView(
    latitude: Double,
    longitude: Double,
    hasPosition: Boolean,
    bearingDeg: Float?,
    speedKmh: Float?,
    is3dEnabled: Boolean,
    headingUp: Boolean,
    followVehicle: Boolean,
    isDarkStyle: Boolean,
    maxFps: Int,
    accuracyM: Float = 0f,
    routePoints: List<Triple<Double, Double, RoadSurfaceQuality>> = emptyList(),
    onUserMapInteraction: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var mapLibreMap by remember { mutableStateOf<MapLibreMap?>(null) }
    var mapStyle by remember { mutableStateOf<Style?>(null) }
    var isLifecycleActive by remember { mutableStateOf(true) }
    var userOverrodeZoom by remember { mutableStateOf(false) }

    // Latest values read directly inside the render loop without restarting LaunchedEffect
    val latestHasPosition by rememberUpdatedState(hasPosition)
    val latestLat by rememberUpdatedState(latitude)
    val latestLon by rememberUpdatedState(longitude)
    val latestBearing by rememberUpdatedState(bearingDeg)
    val latestSpeedKmh by rememberUpdatedState(speedKmh)
    val latestAccuracyM by rememberUpdatedState(accuracyM)
    val latestFollow by rememberUpdatedState(followVehicle)
    val latest3d by rememberUpdatedState(is3dEnabled)
    val latestHeadingUp by rememberUpdatedState(headingUp)
    val latestMaxFps by rememberUpdatedState(maxFps)

    val mapView = remember {
        MapView(context).apply {
            onCreate(null)
        }
    }

    DisposableEffect(lifecycleOwner, mapView) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> { isLifecycleActive = true; mapView.onStart() }
                Lifecycle.Event.ON_RESUME -> { isLifecycleActive = true; mapView.onResume() }
                Lifecycle.Event.ON_PAUSE -> { isLifecycleActive = false; mapView.onPause() }
                Lifecycle.Event.ON_STOP -> { isLifecycleActive = false; mapView.onStop() }
                Lifecycle.Event.ON_DESTROY -> { isLifecycleActive = false; mapView.onDestroy() }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            mapView.onPause()
            mapView.onStop()
            mapView.onDestroy()
        }
    }

    LaunchedEffect(mapView) {
        mapView.setMaximumFps(latestMaxFps)
        mapView.getMapAsync { map ->
            mapLibreMap = map
            map.uiSettings.isAttributionEnabled = false
            map.uiSettings.isLogoEnabled = false
            map.uiSettings.isCompassEnabled = false
            map.uiSettings.isRotateGesturesEnabled = true
            map.uiSettings.isTiltGesturesEnabled = true
            map.uiSettings.isZoomGesturesEnabled = true
            map.addOnMoveListener(object : MapLibreMap.OnMoveListener {
                override fun onMoveBegin(detector: org.maplibre.android.gestures.MoveGestureDetector) {
                    onUserMapInteraction()
                }
                override fun onMove(detector: org.maplibre.android.gestures.MoveGestureDetector) {}
                override fun onMoveEnd(detector: org.maplibre.android.gestures.MoveGestureDetector) {}
            })
            map.addOnScaleListener(object : MapLibreMap.OnScaleListener {
                override fun onScaleBegin(detector: org.maplibre.android.gestures.StandardScaleGestureDetector) {
                    userOverrodeZoom = true
                    onUserMapInteraction()
                }
                override fun onScale(detector: org.maplibre.android.gestures.StandardScaleGestureDetector) {}
                override fun onScaleEnd(detector: org.maplibre.android.gestures.StandardScaleGestureDetector) {}
            })
            map.setStyle(OpenFreeMapConfig.LIBERTY_STYLE_URL) { style ->
                mapStyle = style
                if (isDarkStyle) {
                    RoadSenseMapStyler.applyDarkTheme(style, enable3dBuildings = latest3d)
                }
            }
        }
    }

    LaunchedEffect(maxFps, mapView) {
        mapView.setMaximumFps(maxFps)
    }

    LaunchedEffect(is3dEnabled, isDarkStyle, mapStyle) {
        val style = mapStyle ?: return@LaunchedEffect
        if (isDarkStyle) {
            RoadSenseMapStyler.applyDarkTheme(style, enable3dBuildings = is3dEnabled)
        } else {
            style.layers.filterIsInstance<FillExtrusionLayer>()
                .forEach { layer ->
                    layer.setProperties(
                        PropertyFactory.fillExtrusionOpacity(if (is3dEnabled) 0.72f else 0f)
                    )
                }
        }
    }

    LaunchedEffect(routePoints, mapStyle) {
        val style = mapStyle ?: return@LaunchedEffect
        if (routePoints.size >= 2) {
            RoadSenseMapStyler.updateRouteAndRoadQualityLayers(style, routePoints)
        }
    }

    // Immediate smooth transition when user toggles 2D/3D or Heading-Up
    LaunchedEffect(is3dEnabled, headingUp, mapLibreMap) {
        val map = mapLibreMap ?: return@LaunchedEffect
        val tilt = if (is3dEnabled) 55.0 else 0.0
        val camBearing = if (headingUp) (latestBearing ?: 0f).toDouble() else 0.0
        val pos = CameraPosition.Builder(map.cameraPosition)
            .tilt(tilt)
            .bearing(camBearing)
            .build()
        map.easeCamera(CameraUpdateFactory.newCameraPosition(pos), 350)
    }

    // Single frame-synchronized interpolation loop (paused when lifecycle inactive)
    LaunchedEffect(mapLibreMap, mapStyle, isLifecycleActive) {
        if (!isLifecycleActive) return@LaunchedEffect
        val map = mapLibreMap ?: return@LaunchedEffect
        val style = mapStyle ?: return@LaunchedEffect

        var gatedLat = 0.0
        var gatedLon = 0.0
        var renderLat = 0.0
        var renderLon = 0.0
        var renderBearing = latestBearing ?: 0f
        var lastPuckLat = 0.0
        var lastPuckLon = 0.0
        var lastPuckAcc = -1f
        var lastAppliedBearing = -999f
        var lastAppliedLat = 0.0
        var lastAppliedLon = 0.0
        var hasFix = false
        var hasCenteredOnce = false
        var lastFrameNs = 0L

        fun target() = listOf(
            latestHasPosition, latestLat, latestLon, latestBearing, latestSpeedKmh,
            latestAccuracyM, latestFollow, latest3d, latestHeadingUp, latestMaxFps, userOverrodeZoom
        )
        while (true) {
            val frameTarget = target()
            var settled = false
            withFrameNanos { frameNs ->
                val minFrameIntervalNs = 1_000_000_000L / latestMaxFps.coerceIn(10, 60)
                if (lastFrameNs != 0L && (frameNs - lastFrameNs) < minFrameIntervalNs) {
                    return@withFrameNanos
                }
                val dtSec = if (lastFrameNs == 0L) 0.016f else ((frameNs - lastFrameNs) / 1_000_000_000f).coerceIn(0.005f, 0.1f)
                lastFrameNs = frameNs

                val rawLat = latestLat
                val rawLon = latestLon
                val targetBearing = if (latestHeadingUp) latestBearing ?: 0f else 0f

                // Smooth shortest-angle interpolation for bearing
                val angleDiff = ((targetBearing - renderBearing + 540f) % 360f) - 180f
                val bearingAlpha = (1f - kotlin.math.exp(-14f * dtSec)).coerceIn(0.05f, 1f)
                renderBearing = ((renderBearing + angleDiff * bearingAlpha) + 360f) % 360f

                if (latestHasPosition) {
                    val firstFix = !hasFix
                    if (!hasFix) {
                        gatedLat = rawLat
                        gatedLon = rawLon
                        renderLat = rawLat
                        renderLon = rawLon
                        hasFix = true
                    } else {
                        val jumpM = haversineMeters(gatedLat, gatedLon, rawLat, rawLon)
                        val stationaryThreshold = maxOf(latestAccuracyM * 0.6, 5.0)
                        // Stationary drift gate: ignore GPS wandering when parked
                        if ((latestSpeedKmh ?: 0f) >= 2.8f || jumpM > stationaryThreshold) {
                            gatedLat = rawLat
                            gatedLon = rawLon
                        }
                    }

                    // Smooth position interpolation between 1 Hz GNSS fixes
                    val posAlpha = (1.0 - kotlin.math.exp(-6.5 * dtSec)).coerceIn(0.02, 1.0)
                    renderLat += (gatedLat - renderLat) * posAlpha
                    renderLon += (gatedLon - renderLon) * posAlpha

                    // Skip GeoJSON/JNI updates when puck hasn't moved
                    if (firstFix || abs(renderLat - lastPuckLat) > 1e-7 || abs(renderLon - lastPuckLon) > 1e-7 || abs(latestAccuracyM - lastPuckAcc) > 0.5f) {
                        lastPuckLat = renderLat
                        lastPuckLon = renderLon
                        lastPuckAcc = latestAccuracyM
                        updateVehiclePuckAndHalo(
                            style = style,
                            lat = renderLat,
                            lon = renderLon,
                            accuracyM = latestAccuracyM,
                            zoom = map.cameraPosition.zoom
                        )
                    }
                }

                if (!latestHasPosition && hasFix) {
                    hasFix = false
                    hasCenteredOnce = false
                    for (id in listOf("roadsense-vehicle-source", "roadsense-accuracy-source")) {
                        style.getSourceAs<GeoJsonSource>(id)?.setGeoJson(org.maplibre.geojson.FeatureCollection.fromFeatures(emptyList()))
                    }
                }

                if (latestFollow && hasFix) {
                    val bearingChanged = abs(((renderBearing - lastAppliedBearing + 540f) % 360f) - 180f) > 0.15f
                    val posChanged = abs(renderLat - lastAppliedLat) > 1e-7 || abs(renderLon - lastAppliedLon) > 1e-7
                    if (!hasCenteredOnce || bearingChanged || posChanged) {
                        lastAppliedBearing = renderBearing
                        lastAppliedLat = renderLat
                        lastAppliedLon = renderLon

                        val tilt = if (latest3d) 55.0 else 0.0
                        val paddingTopPx = if (mapView.height > 0) mapView.height * 0.25 else 200.0

                        if (!hasFix) {
                            val pos = CameraPosition.Builder(map.cameraPosition)
                                .tilt(tilt)
                                .bearing(renderBearing.toDouble())
                                .build()
                            map.moveCamera(CameraUpdateFactory.newCameraPosition(pos))
                        } else {
                            val targetZoom = if (!hasCenteredOnce) {
                                hasCenteredOnce = true
                                16.4
                            } else if (userOverrodeZoom) {
                                map.cameraPosition.zoom
                            } else {
                                // Speed-dependent zoom with gentle damping
                                val desiredZoom = when {
                                    (latestSpeedKmh ?: 0f) > 85f -> 14.8
                                    (latestSpeedKmh ?: 0f) > 45f -> 15.8
                                    else -> 16.6
                                }
                                val curZ = map.cameraPosition.zoom
                                curZ + (desiredZoom - curZ) * 0.04
                            }
                            val pos = CameraPosition.Builder()
                                .target(LatLng(renderLat, renderLon))
                                .zoom(targetZoom)
                                .tilt(tilt)
                                .bearing(renderBearing.toDouble())
                                .padding(0.0, paddingTopPx, 0.0, 0.0)
                                .build()
                            map.moveCamera(CameraUpdateFactory.newCameraPosition(pos))
                        }
                    }
                }
                settled = (!hasFix || haversineMeters(renderLat, renderLon, gatedLat, gatedLon) < 0.05) &&
                    abs(angleDiff) < 0.1f
            }
            if (settled) {
                snapshotFlow { target() }.first { it != frameTarget }
                lastFrameNs = 0L
            }
        }
    }

    Box(modifier = modifier) {
        AndroidView(
            factory = { mapView },
            modifier = Modifier.fillMaxSize()
        )
        Text(
            text = OpenFreeMapConfig.ATTRIBUTION_TEXT,
            style = MaterialTheme.typography.labelSmall,
            color = Color.White.copy(alpha = 0.7f),
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(8.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(Color.Black.copy(alpha = 0.45f))
                .padding(horizontal = 6.dp, vertical = 2.dp)
        )
    }
}

private fun updateVehiclePuckAndHalo(
    style: Style,
    lat: Double,
    lon: Double,
    accuracyM: Float,
    zoom: Double
) {
    val pointFeature = Feature.fromGeometry(Point.fromLngLat(lon, lat))

    // Approximate meters-per-pixel at current latitude & zoom for visual accuracy halo
    val metersPerPx = (156543.03392 * cos(lat * PI / 180.0)) / Math.pow(2.0, zoom)
    val haloRadiusPx = if (accuracyM > 0f && metersPerPx > 0.0) {
        (accuracyM / metersPerPx).toFloat().coerceIn(12f, 90f)
    } else {
        16f
    }

    val haloSourceId = "roadsense-accuracy-source"
    val haloLayerId = "roadsense-accuracy-layer"
    val existingHalo = style.getSourceAs<GeoJsonSource>(haloSourceId)
    if (existingHalo != null) {
        existingHalo.setGeoJson(pointFeature)
        style.getLayerAs<CircleLayer>(haloLayerId)?.setProperties(
            PropertyFactory.circleRadius(haloRadiusPx)
        )
    } else {
        style.addSource(GeoJsonSource(haloSourceId, pointFeature))
        style.addLayer(
            CircleLayer(haloLayerId, haloSourceId).withProperties(
                PropertyFactory.circleRadius(haloRadiusPx),
                PropertyFactory.circleColor("#33FF8C42"),
                PropertyFactory.circleStrokeWidth(1f),
                PropertyFactory.circleStrokeColor("#66FF8C42")
            )
        )
    }

    val puckSourceId = "roadsense-vehicle-source"
    val puckLayerId = "roadsense-vehicle-layer"
    val existingPuck = style.getSourceAs<GeoJsonSource>(puckSourceId)
    if (existingPuck != null) {
        existingPuck.setGeoJson(pointFeature)
    } else {
        style.addSource(GeoJsonSource(puckSourceId, pointFeature))
        style.addLayer(
            CircleLayer(puckLayerId, puckSourceId).withProperties(
                PropertyFactory.circleRadius(9f),
                PropertyFactory.circleColor("#FF8C42"),
                PropertyFactory.circleStrokeWidth(3f),
                PropertyFactory.circleStrokeColor("#FFFFFF")
            )
        )
    }
}

private fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
    val r = 6_371_000.0
    val dLat = (lat2 - lat1) * PI / 180.0
    val dLon = (lon2 - lon1) * PI / 180.0
    val a = sin(dLat / 2) * sin(dLat / 2) +
        cos(lat1 * PI / 180.0) * cos(lat2 * PI / 180.0) *
        sin(dLon / 2) * sin(dLon / 2)
    return 2.0 * r * atan2(sqrt(a), sqrt(1.0 - a))
}
