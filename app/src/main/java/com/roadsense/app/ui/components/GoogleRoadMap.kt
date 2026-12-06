package com.roadsense.app.ui.components

import android.graphics.Color
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.android.gms.maps.CameraUpdateFactory
import com.google.android.gms.maps.GoogleMap
import com.google.android.gms.maps.MapView
import com.google.android.gms.maps.model.*
import com.roadsense.app.map.PuckFix
import com.roadsense.app.map.PuckPose
import com.roadsense.app.map.PuckShape
import com.roadsense.app.core.model.RoadSurfaceQuality
import com.roadsense.app.core.navigation.NavRoute
import com.roadsense.app.core.navigation.PlaceSuggestion
import com.roadsense.app.core.navigation.TrafficSpeed

@Composable
internal fun GoogleRoadMap(
    fix: PuckFix, camera: FollowCamera, maxFps: Int, dark: Boolean,
    trail: List<Triple<Double, Double, RoadSurfaceQuality>>, route: NavRoute?, places: List<PlaceSuggestion>,
    zoom: Pair<Int, Double>?, overview: Int, onGesture: () -> Unit, modifier: Modifier
) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val view = remember(context, owner) { MapView(context).apply { onCreate(null) } }
    var map by remember(view) { mutableStateOf<GoogleMap?>(null) }
    var size by remember { mutableStateOf(IntSize.Zero) }
    val gesture by rememberUpdatedState(onGesture)
    DisposableEffect(view) {
        var started = false
        var resumed = false
        var disposed = false
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> { view.onStart(); started = true }
                Lifecycle.Event.ON_RESUME -> { view.onResume(); resumed = true }
                Lifecycle.Event.ON_PAUSE -> { view.onPause(); resumed = false }
                Lifecycle.Event.ON_STOP -> { view.onStop(); started = false }
                else -> Unit
            }
        }
        owner.lifecycle.addObserver(observer)
        view.getMapAsync { ready ->
            if (!disposed) {
                ready.uiSettings.isMapToolbarEnabled = false
                ready.uiSettings.isZoomControlsEnabled = false
                ready.setOnCameraMoveStartedListener { reason ->
                    if (reason == GoogleMap.OnCameraMoveStartedListener.REASON_GESTURE) gesture()
                }
                map = ready
            }
        }
        onDispose {
            disposed = true
            owner.lifecycle.removeObserver(observer)
            if (resumed) view.onPause()
            if (started) view.onStop()
            view.onDestroy()
        }
    }
    AndroidView(factory = { view }, modifier = modifier.onSizeChanged { size = it })
    val ready = map ?: return
    // Reserve space for Google's attribution above the navigation summary.
    LaunchedEffect(ready, route != null) {
        val bottom = if (route == null) 8 else 84
        ready.setPadding(0, 0, 0, (bottom * context.resources.displayMetrics.density).toInt())
    }
    LaunchedEffect(ready, dark) {
        ready.setMapStyle(if (dark) MapStyleOptions("""[{"stylers":[{"lightness":-35}]}]""") else null)
    }
    LaunchedEffect(ready, zoom) {
        if (zoom != null && zoom.first > 0) ready.moveCamera(CameraUpdateFactory.zoomBy(zoom.second.toFloat()))
    }
    LaunchedEffect(ready, overview, size) {
        if (!camera.follow && overview > 0 && route != null && route.fullPolyline.size >= 2 && size.width > 0 && size.height > 0) {
            val bounds = LatLngBounds.builder()
            route.fullPolyline.forEach { bounds.include(LatLng(it.lat, it.lon)) }
            if (fix.available) bounds.include(LatLng(fix.lat, fix.lon))
            ready.moveCamera(CameraUpdateFactory.newLatLngBounds(bounds.build(), size.width, size.height,
                minOf(size.width, size.height) / 6))
        }
    }
    DisposableEffect(ready, route) {
        val lines = mutableListOf<Polyline>()
        val points = route?.fullPolyline.orEmpty().map { LatLng(it.lat, it.lon) }
        if (points.size >= 2) {
            fun line(path: List<LatLng>, color: String, width: Float, z: Float) {
                lines += ready.addPolyline(PolylineOptions().addAll(path).color(Color.parseColor(color)).width(width).zIndex(z))
            }
            line(points, "#174489", 15f, 2f)
            line(points, "#4285F4", 10f, 3f)
            route?.trafficSpans.orEmpty().forEach { span ->
                val color = when (span.speed) {
                    TrafficSpeed.SLOW -> "#F59E0B"
                    TrafficSpeed.TRAFFIC_JAM -> "#EF4444"
                    else -> return@forEach
                }
                val end = span.endIndex.coerceAtMost(points.lastIndex)
                if (span.startIndex in 0 until end) line(points.subList(span.startIndex, end + 1), color, 10f, 4f)
            }
        }
        val pin = route?.let { ready.addMarker(MarkerOptions()
            .position(LatLng(it.roadEndpoint.lat, it.roadEndpoint.lon)).title(it.destinationName)) }
        onDispose { lines.forEach { it.remove() }; pin?.remove() }
    }
    DisposableEffect(ready, places) {
        val pins = places.mapNotNull { p ->
            if (p.lat == null || p.lon == null) null else ready.addMarker(
                MarkerOptions().position(LatLng(p.lat, p.lon)).title(p.primaryText))
        }
        onDispose { pins.forEach { it.remove() } }
    }
    DisposableEffect(ready, trail) {
        val lines = mutableListOf<Polyline>()
        var i = 1
        while (i < trail.size) {
            val quality = trail[i].third
            val options = PolylineOptions().add(LatLng(trail[i-1].first, trail[i-1].second))
            while (i < trail.size && trail[i].third == quality) {
                options.add(LatLng(trail[i].first, trail[i].second))
                i++
            }
            val color = when (quality) {
                RoadSurfaceQuality.SMOOTH -> "#34D399"
                RoadSurfaceQuality.MODERATE -> "#EAB308"
                RoadSurfaceQuality.ROUGH -> "#F87171"
                RoadSurfaceQuality.UNKNOWN -> "#FF8C42"
            }
            lines += ready.addPolyline(options.color(Color.parseColor(color)).width(7f))
        }
        onDispose { lines.forEach { it.remove() } }
    }
    val icons = remember(ready) {
        PuckShape.entries.associateWith {
            BitmapDescriptorFactory.fromBitmap(puckBitmap(it, context.resources.displayMetrics.density))
        }
    }
    val origin = LatLng(0.0, 0.0)
    val halo = remember(ready) { ready.addCircle(CircleOptions().center(origin).visible(false)
        .strokeWidth(1f).strokeColor(0x50FF8F40).fillColor(0x28FF8F40).zIndex(5f)) }
    val puck = remember(ready) { ready.addMarker(MarkerOptions().position(origin).visible(false)
        .icon(icons.getValue(PuckShape.DOT)).anchor(0.5f, 0.5f).flat(true).zIndex(10f)) }
    DisposableEffect(halo, puck) { onDispose { halo.remove(); puck?.remove() } }
    var previous by remember(ready) { mutableStateOf<PuckPose?>(null) }
    var previousMode by remember(ready) { mutableStateOf<FollowCamera?>(null) }
    var appliedBearing by remember(ready) { mutableStateOf<Float?>(null) }
    LocationPuckFrames(fix, camera, maxFps) { pose, mode, bearing ->
        val old = previous
        val oldMode = previousMode
        previous = pose
        previousMode = mode
        if (pose == null) {
            puck?.isVisible = false
            halo.isVisible = false
        } else {
            val position = LatLng(pose.lat, pose.lon)
            val moved = old == null || pose.lat != old.lat || pose.lon != old.lon
            if (moved) {
                halo.center = position
                puck?.position = position
            }
            if (old?.accuracy != pose.accuracy) {
                halo.radius = pose.accuracy.toDouble()
                halo.isVisible = pose.accuracy > 0f
            }
            if (old?.shape != pose.shape) {
                puck?.setIcon(icons.getValue(pose.shape))
                puck?.title = if (pose.shape == PuckShape.LAST_KNOWN) "Last known position" else "Current position"
                puck?.isFlat = pose.shape == PuckShape.ARROW
                puck?.isVisible = true
            }
            if (pose.bearing != old?.bearing || pose.shape != old.shape) {
                puck?.rotation = if (pose.shape == PuckShape.ARROW) pose.bearing else 0f
            }
            if (mode.follow && (moved || mode != oldMode || bearing != appliedBearing)) {
                val builder = CameraPosition.builder(ready.cameraPosition).target(position)
                    .tilt(if (mode.tilted) 55f else 0f).bearing(bearing)
                appliedBearing = bearing
                if (old == null || mode.recenter != oldMode?.recenter) builder.zoom(16.4f)
                val update = CameraUpdateFactory.newCameraPosition(builder.build())
                if (oldMode != null && oldMode != mode && pose.shape != PuckShape.ARROW) {
                    ready.animateCamera(update, 320, null)
                } else ready.moveCamera(update)
            }
        }
        if ((pose == null && mode.follow && bearing != appliedBearing) ||
            ((!mode.follow || pose == null) && oldMode != null && mode.tilted != oldMode.tilted)) {
            val builder = CameraPosition.builder(ready.cameraPosition).tilt(if (mode.tilted) 55f else 0f)
            if (mode.follow) {
                builder.bearing(bearing)
                appliedBearing = bearing
            }
            ready.moveCamera(CameraUpdateFactory.newCameraPosition(builder.build()))
        }
    }
}
