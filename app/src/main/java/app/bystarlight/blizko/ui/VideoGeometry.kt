// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0

package app.bystarlight.blizko.ui

import kotlin.math.min

/** How the remote picture is fitted (aspect preserved, centred) inside a view. */
data class VideoGeometry(
    val viewWidth: Int,
    val viewHeight: Int,
    val videoWidth: Int,
    val videoHeight: Int,
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float,
) {
    val viewPerVideoPixel: Float get() = if (videoWidth > 0) width / videoWidth else 1f
    val videoPixelsPerViewPixel: Float get() = if (width > 0) videoWidth / width else 1f

    fun viewToRemote(x: Float, y: Float): Pair<Float, Float> {
        if (width <= 0f || height <= 0f) return 0f to 0f
        val rx = ((x - left) / width * videoWidth).coerceIn(0f, (videoWidth - 1).coerceAtLeast(0).toFloat())
        val ry = ((y - top) / height * videoHeight).coerceIn(0f, (videoHeight - 1).coerceAtLeast(0).toFloat())
        return rx to ry
    }

    fun remoteToView(rx: Float, ry: Float): Pair<Float, Float> {
        val x = left + rx / videoWidth.coerceAtLeast(1) * width
        val y = top + ry / videoHeight.coerceAtLeast(1) * height
        return x to y
    }

    companion object {
        fun fit(viewWidth: Int, viewHeight: Int, videoWidth: Int, videoHeight: Int): VideoGeometry {
            if (viewWidth <= 0 || viewHeight <= 0 || videoWidth <= 0 || videoHeight <= 0) {
                return VideoGeometry(viewWidth, viewHeight, videoWidth, videoHeight, 0f, 0f, viewWidth.toFloat(), viewHeight.toFloat())
            }
            val scale = min(viewWidth.toFloat() / videoWidth, viewHeight.toFloat() / videoHeight)
            val w = videoWidth * scale
            val h = videoHeight * scale
            return VideoGeometry(viewWidth, viewHeight, videoWidth, videoHeight, (viewWidth - w) / 2f, (viewHeight - h) / 2f, w, h)
        }
    }
}
