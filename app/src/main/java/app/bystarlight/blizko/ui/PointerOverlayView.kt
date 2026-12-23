// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0

package app.bystarlight.blizko.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View

/**
 * Draws the viewer's own pointer over High Performance pictures, which are requested without the
 * Mac's cursor composited in them. The Mac still receives every move, so hover states follow.
 */
class PointerOverlayView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : View(context, attrs) {
    private val density = resources.displayMetrics.density
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK; setShadowLayer(3 * density, 0f, 1.5f * density, 0x99000000)
    }
    private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = 1.4f * density; strokeJoin = Paint.Join.ROUND }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.FILL }
    private val path = Path()
    private var rx = Float.NaN
    private var ry = Float.NaN
    private var videoW = 0
    private var videoH = 0
    private var overlayVisible = false

    fun setVideoSize(width: Int, height: Int) {
        if (videoW != width || videoH != height) {
            videoW = width; videoH = height
            if (rx.isNaN()) { rx = width / 2f; ry = height / 2f }
            invalidate()
        }
    }

    fun setPointer(remoteX: Float, remoteY: Float) {
        rx = remoteX; ry = remoteY
        if (overlayVisible) invalidate()
    }

    fun setOverlayVisible(visible: Boolean) {
        if (overlayVisible != visible) { overlayVisible = visible; invalidate() }
    }

    fun currentRemoteX(): Float = if (rx.isNaN()) videoW / 2f else rx
    fun currentRemoteY(): Float = if (ry.isNaN()) videoH / 2f else ry

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!overlayVisible || videoW <= 0 || videoH <= 0) return
        val geometry = VideoGeometry.fit(width, height, videoW, videoH)
        val (vx, vy) = geometry.remoteToView(rx, ry)
        val a = 13f * density
        val b = 19f * density
        path.reset()
        path.moveTo(vx, vy)
        path.lineTo(vx, vy + b)
        path.lineTo(vx + a * 0.28f, vy + b * 0.74f)
        path.lineTo(vx + a * 0.48f, vy + b * 1.08f)
        path.lineTo(vx + a * 0.64f, vy + b * 1.0f)
        path.lineTo(vx + a * 0.44f, vy + b * 0.66f)
        path.lineTo(vx + a * 0.78f, vy + b * 0.64f)
        path.close()
        canvas.drawPath(path, shadowPaint)
        canvas.drawPath(path, fillPaint)
        canvas.drawPath(path, outlinePaint)
    }
}
