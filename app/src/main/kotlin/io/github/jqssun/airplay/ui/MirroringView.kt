package io.github.jqssun.airplay.ui

import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.viewinterop.AndroidView
import kotlin.math.roundToInt

/**
 * @param fill false: the view takes the picture's shape, as large as fits (bars where the shapes differ).
 *             true: the view takes all the space and the renderer crops the picture to cover it.
 */
@Composable
fun MirroringView(
    onSurfaceAvailable: (Surface) -> Unit,
    onSurfaceDestroyed: () -> Unit,
    aspectRatio: Float = 16f / 9f,
    fill: Boolean = false,
    modifier: Modifier = Modifier
) {
    val callbacks = remember {
        object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                onSurfaceAvailable(holder.surface)
            }
            override fun surfaceChanged(holder: SurfaceHolder, fmt: Int, w: Int, h: Int) {}
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                onSurfaceDestroyed()
            }
        }
    }

    AndroidView(
        factory = { ctx ->
            SurfaceView(ctx).also {
                it.holder.addCallback(callbacks)
            }
        },
        modifier = modifier.videoBox(aspectRatio, fill)
    )

    DisposableEffect(Unit) {
        onDispose { onSurfaceDestroyed() }
    }
}

/**
 * Takes all the space on offer and centres the video view in it, fitted to [aspectRatio] or, with [fill],
 * as large as the space. One modifier for both so that switching resizes the same SurfaceView: a new one
 * would mean a new Surface and a decoder restart.
 */
private fun Modifier.videoBox(aspectRatio: Float, fill: Boolean) = layout { measurable, constraints ->
    if (!constraints.hasBoundedWidth || !constraints.hasBoundedHeight || aspectRatio <= 0f) {
        val placeable = measurable.measure(constraints)
        return@layout layout(placeable.width, placeable.height) { placeable.place(0, 0) }
    }
    val boxW = constraints.maxWidth
    val boxH = constraints.maxHeight
    val (w, h) = when {
        fill -> boxW to boxH
        boxW / aspectRatio <= boxH -> boxW to (boxW / aspectRatio).roundToInt()
        else -> (boxH * aspectRatio).roundToInt() to boxH
    }
    val placeable = measurable.measure(Constraints.fixed(w, h))
    layout(boxW, boxH) { placeable.place((boxW - w) / 2, (boxH - h) / 2) }
}
