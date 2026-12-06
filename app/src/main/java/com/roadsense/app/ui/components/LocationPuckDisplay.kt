package com.roadsense.app.ui.components

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import androidx.compose.runtime.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.roadsense.app.map.LocationPuckTracker
import com.roadsense.app.map.PuckFix
import com.roadsense.app.map.PuckPose
import com.roadsense.app.map.PuckShape
import kotlinx.coroutines.flow.first
import kotlin.math.roundToInt

internal data class FollowCamera(val follow: Boolean, val headingUp: Boolean, val tilted: Boolean, val recenter: Int)
private data class FrameInput(val fix: PuckFix, val camera: FollowCamera, val fps: Int, val compass: Float?)

/** Drives the native marker and camera from the same frame. Sleeps between fixes once settled. */
@Composable
internal fun LocationPuckFrames(
    fix: PuckFix, camera: FollowCamera, fps: Int, draw: (PuckPose?, FollowCamera, Float) -> Unit
) {
    val owner = LocalLifecycleOwner.current
    val compass = mapCompass(camera.follow && camera.headingUp && !fix.replay, fix)
    val input by rememberUpdatedState(FrameInput(fix, camera, fps, compass))
    val render by rememberUpdatedState(draw)
    LaunchedEffect(owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val tracker = LocationPuckTracker()
            var previousFix: PuckFix? = null
            var target: PuckPose? = null
            var shown: PuckPose? = null
            var bearing: Float? = null
            var lastFrame = 0L
            while (true) {
                val captured = input
                var settled = false
                withFrameNanos { now ->
                    val elapsed = now - lastFrame
                    if (lastFrame != 0L && elapsed < 1_000_000_000L / captured.fps.coerceIn(1, 60)) return@withFrameNanos
                    if (captured.fix != previousFix) {
                        target = tracker.update(captured.fix)
                        previousFix = captured.fix
                    }
                    val seconds = if (lastFrame == 0L) 1.0 / 60 else elapsed / 1e9
                    val end = target
                    shown = if (end == null) null else shown?.approach(end, seconds) ?: end
                    val targetBearing = if (captured.camera.headingUp) {
                        captured.compass ?: shown?.takeIf { it.shape == PuckShape.ARROW }?.bearing ?: bearing ?: 0f
                    } else 0f
                    val nextBearing = smoothCameraBearing(bearing, targetBearing, seconds)
                    render(shown, captured.camera, nextBearing)
                    bearing = nextBearing
                    lastFrame = now
                    settled = shown == target && nextBearing == targetBearing
                }
                if (settled) {
                    snapshotFlow { input }.first { it != captured }
                    lastFrame = 0L
                }
            }
        }
    }
}

/** The same centered, north-pointing artwork for both SDKs. The white rim reads over traffic colors. */
internal fun puckBitmap(shape: PuckShape, density: Float): Bitmap {
    val pixels = (36 * density).roundToInt().coerceAtLeast(1)
    val bitmap = Bitmap.createBitmap(pixels, pixels, Bitmap.Config.ARGB_8888)
    bitmap.density = (160 * density).roundToInt()
    val canvas = Canvas(bitmap)
    canvas.scale(pixels / 36f, pixels / 36f)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeJoin = Paint.Join.ROUND }
    val orange = Color.rgb(255, 137, 55)
    if (shape == PuckShape.ARROW) {
        val arrow = Path().apply {
            moveTo(18f, 3f); lineTo(31f, 30f); lineTo(18f, 24f); lineTo(5f, 30f); close()
        }
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 5f
        paint.color = 0x66301C13
        canvas.drawPath(arrow, paint)
        paint.strokeWidth = 3f
        paint.color = Color.WHITE
        canvas.drawPath(arrow, paint)
        paint.style = Paint.Style.FILL
        paint.color = orange
        canvas.drawPath(arrow, paint)
        val facet = Path().apply { moveTo(18f, 3f); lineTo(31f, 30f); lineTo(18f, 24f); close() }
        paint.color = Color.rgb(218, 85, 33)
        canvas.drawPath(facet, paint)
    } else {
        paint.color = 0x50301C13
        canvas.drawCircle(18f, 18.6f, 10.4f, paint)
        paint.color = Color.WHITE
        canvas.drawCircle(18f, 18f, 9.5f, paint)
        paint.color = if (shape == PuckShape.DOT) orange else Color.rgb(108, 123, 140)
        canvas.drawCircle(18f, 18f, 6.8f, paint)
    }
    return bitmap
}
