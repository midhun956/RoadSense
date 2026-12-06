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
import androidx.compose.runtime.key
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import com.roadsense.app.map.PuckFix
import com.roadsense.app.map.PuckPose
import com.roadsense.app.map.PuckShape
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.expressions.Expression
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
import com.roadsense.app.core.navigation.NavRoute
import com.roadsense.app.core.navigation.PlaceSuggestion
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
import kotlin.math.cos

/**
 * Road map with a shared GPS marker and follow camera for live navigation and ride replay.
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
    lastKnown: Boolean = false,
    fixTimeMs: Long = 0L,
    speedErrorKmh: Float? = null,
    replay: Boolean = false,
    routePoints: List<Triple<Double, Double, RoadSurfaceQuality>> = emptyList(),
    navRoute: NavRoute? = null,
    nearbyPlaces: List<PlaceSuggestion> = emptyList(),
    googleIdleMap: Boolean = false,
    zoomRequest: Pair<Int, Double>? = null,
    recenterTrigger: Int = 0,
    overviewTrigger: Int = 0,
    onUserMapInteraction: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val fix = PuckFix(latitude, longitude, hasPosition, lastKnown, bearingDeg, speedKmh,
        accuracyM, speedErrorKmh, fixTimeMs, replay)
    val camera = FollowCamera(followVehicle, headingUp, is3dEnabled, recenterTrigger)
    val mapModifier = modifier.semantics {
        stateDescription = when {
            replay -> "Recorded position"
            lastKnown && hasPosition -> "Last known GPS position"
            hasPosition -> "Live location"
            else -> "Waiting for location"
        }
    }
    val useGoogleMap = navRoute?.let { !it.travelMode.startsWith("OSM_") } ?: googleIdleMap
    if (useGoogleMap) {
        GoogleRoadMap(fix, camera, maxFps, isDarkStyle, routePoints, navRoute, nearbyPlaces,
            zoomRequest, overviewTrigger, onUserMapInteraction, mapModifier)
        return
    }
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var mapLibreMap by remember { mutableStateOf<MapLibreMap?>(null) }
    var mapStyle by remember { mutableStateOf<Style?>(null) }
    var userOverrodeZoom by remember { mutableStateOf(false) }

    val latestInteraction by rememberUpdatedState(onUserMapInteraction)

    val mapView = remember(context, lifecycleOwner) {
        MapView(context).apply {
            onCreate(null)
        }
    }

    DisposableEffect(lifecycleOwner, mapView) {
        var started = false
        var resumed = false
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> { mapView.onStart(); started = true }
                Lifecycle.Event.ON_RESUME -> { mapView.onResume(); resumed = true }
                Lifecycle.Event.ON_PAUSE -> { mapView.onPause(); resumed = false }
                Lifecycle.Event.ON_STOP -> { mapView.onStop(); started = false }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            if (resumed) mapView.onPause()
            if (started) mapView.onStop()
            mapView.onDestroy()
        }
    }

    LaunchedEffect(mapView) {
        mapView.setMaximumFps(maxFps)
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
                    latestInteraction()
                }
                override fun onMove(detector: org.maplibre.android.gestures.MoveGestureDetector) {}
                override fun onMoveEnd(detector: org.maplibre.android.gestures.MoveGestureDetector) {}
            })
            map.addOnScaleListener(object : MapLibreMap.OnScaleListener {
                override fun onScaleBegin(detector: org.maplibre.android.gestures.StandardScaleGestureDetector) {
                    // Preserve pinch-zoom level without cancelling vehicle follow
                    userOverrodeZoom = true
                }
                override fun onScale(detector: org.maplibre.android.gestures.StandardScaleGestureDetector) {}
                override fun onScaleEnd(detector: org.maplibre.android.gestures.StandardScaleGestureDetector) {}
            })
        }
    }

    DisposableEffect(mapLibreMap, isDarkStyle) {
        var current = true
        mapStyle = null
        mapLibreMap?.setStyle(OpenFreeMapConfig.LIBERTY_STYLE_URL) { style ->
            if (current) {
                if (isDarkStyle) RoadSenseMapStyler.applyDarkTheme(style)
                mapStyle = style
            }
        }
        onDispose { current = false }
    }

    LaunchedEffect(maxFps, mapView) {
        mapView.setMaximumFps(maxFps)
    }

    LaunchedEffect(is3dEnabled, mapStyle) {
        val style = mapStyle ?: return@LaunchedEffect
        val opacity = if (!is3dEnabled) 0f else if (isDarkStyle) 0.85f else 0.72f
        style.layers.filterIsInstance<FillExtrusionLayer>().forEach { layer ->
            layer.setProperties(PropertyFactory.fillExtrusionOpacity(opacity))
        }
    }

    LaunchedEffect(routePoints, mapStyle) {
        val style = mapStyle ?: return@LaunchedEffect
        RoadSenseMapStyler.updateRouteAndRoadQualityLayers(style, routePoints)
    }

    LaunchedEffect(navRoute, mapStyle) {
        val style = mapStyle ?: return@LaunchedEffect
        RoadSenseMapStyler.updateNavigationRouteLayers(style, navRoute)
    }

    // Smooth camera zoom in / out from UI buttons
    LaunchedEffect(zoomRequest, mapLibreMap) {
        val req = zoomRequest ?: return@LaunchedEffect
        val map = mapLibreMap ?: return@LaunchedEffect
        if (req.first > 0) {
            userOverrodeZoom = true
            map.moveCamera(CameraUpdateFactory.zoomBy(req.second))
        }
    }

    // Smoothly frame full navigation route bounds
    LaunchedEffect(overviewTrigger, mapLibreMap) {
        if (overviewTrigger <= 0) return@LaunchedEffect
        val map = mapLibreMap ?: return@LaunchedEffect
        val poly = navRoute?.fullPolyline ?: return@LaunchedEffect
        if (poly.size < 2) return@LaunchedEffect
        val builder = org.maplibre.android.geometry.LatLngBounds.Builder()
        for (p in poly) builder.include(LatLng(p.lat, p.lon))
        if (hasPosition) builder.include(LatLng(latitude, longitude))
        runCatching {
            map.easeCamera(
                CameraUpdateFactory.newLatLngBounds(builder.build(), 90, 220, 90, 220),
                650
            )
        }
    }

    val map = mapLibreMap
    val style = mapStyle
    if (map != null && style != null) key(style) {
        val density = context.resources.displayMetrics.density
        val layers = remember(style) { MapLibreLocationPuck(style, density) }
        var centered by remember { mutableStateOf(false) }
        var previousMode by remember { mutableStateOf<FollowCamera?>(null) }
        var lastCameraPose by remember { mutableStateOf<PuckPose?>(null) }
        var appliedBearing by remember { mutableStateOf<Float?>(null) }
        LocationPuckFrames(fix, camera, maxFps) { pose, mode, bearing ->
            val oldMode = previousMode
            previousMode = mode
            layers.draw(pose)
            val changedMode = oldMode != mode
            val resetZoom = oldMode != null && mode.recenter != oldMode.recenter
            if (resetZoom) userOverrodeZoom = false
            if (pose == null) {
                centered = false
                lastCameraPose = null
            }
            val last = lastCameraPose
            val moved = pose != null && (last == null || pose.lat != last.lat || pose.lon != last.lon)
            if (changedMode || (mode.follow && (moved || bearing != appliedBearing))) {
                val current = map.cameraPosition
                val builder = CameraPosition.Builder(current).tilt(if (mode.tilted) 55.0 else 0.0)
                if (mode.follow) {
                    builder.bearing(bearing.toDouble())
                    appliedBearing = bearing
                }
                if (mode.follow && pose != null) {
                    val desiredZoom = when {
                        (speedKmh ?: 0f) > 85f -> 14.8
                        (speedKmh ?: 0f) > 45f -> 15.8
                        else -> 16.6
                    }
                    val zoom = when {
                        resetZoom -> 16.4
                        userOverrodeZoom -> current.zoom
                        !centered -> 16.4
                        !moved -> current.zoom
                        else -> current.zoom + (desiredZoom - current.zoom) * 0.04
                    }
                    builder.target(LatLng(pose.lat, pose.lon)).zoom(zoom)
                        .padding(0.0, mapView.height * 0.25, 0.0, 0.0)
                    centered = true
                    lastCameraPose = pose
                }
                // An overview or a pan owns its camera until the user resumes follow.
                if (mode.follow || (oldMode != null && oldMode.tilted != mode.tilted)) {
                    val update = CameraUpdateFactory.newCameraPosition(builder.build())
                    if (changedMode && oldMode != null && pose?.shape != PuckShape.ARROW) {
                        map.easeCamera(update, 320)
                    } else map.moveCamera(update)
                }
            }
        }
    }

    Box(modifier = mapModifier) {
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

private class MapLibreLocationPuck(style: Style, density: Float) {
    private val empty = org.maplibre.geojson.FeatureCollection.fromFeatures(emptyList())
    private val source = GeoJsonSource("roadsense-vehicle-source", empty)
    private val halo = CircleLayer("roadsense-accuracy-layer", source.id)
    private var last: PuckPose? = null

    init {
        style.addSource(source)
        PuckShape.entries.forEach { style.addImage(it.name, puckBitmap(it, density)) }
        style.addLayer(halo.withProperties(
            PropertyFactory.circleColor(android.graphics.Color.argb(40, 255, 143, 64)),
            PropertyFactory.circleStrokeColor(android.graphics.Color.argb(80, 255, 143, 64)),
            PropertyFactory.circleStrokeWidth(1f),
            PropertyFactory.circlePitchAlignment(Property.CIRCLE_PITCH_ALIGNMENT_MAP)
        ))
        style.addLayer(SymbolLayer("roadsense-vehicle-layer", source.id).withProperties(
            PropertyFactory.iconImage(Expression.get("shape")),
            PropertyFactory.iconRotate(Expression.get("bearing")),
            PropertyFactory.iconRotationAlignment(Property.ICON_ROTATION_ALIGNMENT_MAP),
            PropertyFactory.iconPitchAlignment(Property.ICON_PITCH_ALIGNMENT_VIEWPORT),
            PropertyFactory.iconAllowOverlap(true),
            PropertyFactory.iconIgnorePlacement(true)
        ))
    }

    fun draw(pose: PuckPose?) {
        val old = last
        if (pose == old) return
        last = pose
        if (pose == null) {
            source.setGeoJson(empty)
            return
        }
        if (old == null || old.accuracy != pose.accuracy || abs(old.lat - pose.lat) > 0.001) {
            // MapLibre uses a 512-unit tile at zoom zero. A zoom expression keeps the
            // uncertainty footprint scaled even when the vehicle is parked and the user pinches.
            val radius = pose.accuracy / (78271.52 * cos(pose.lat * PI / 180).coerceAtLeast(0.001))
            halo.setProperties(PropertyFactory.circleRadius(Expression.interpolate(
                Expression.exponential(2), Expression.zoom(),
                Expression.stop(0, radius), Expression.stop(24, radius * 16777216.0)
            )))
        }
        source.setGeoJson(Feature.fromGeometry(Point.fromLngLat(pose.lon, pose.lat)).apply {
            addStringProperty("shape", pose.shape.name)
            addNumberProperty("bearing", if (pose.shape == PuckShape.ARROW) pose.bearing else 0f)
        })
    }
}
