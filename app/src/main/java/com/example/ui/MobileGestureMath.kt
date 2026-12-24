package com.example.ui

/**
 * Pure gesture geometry helpers for mobile touch controls.
 * Kept Android-free so every zone, scaling curve, and pinch decision is unit-testable.
 */
object MobileGestureMath {
    const val BRIGHTNESS_ZONE_RATIO = 0.28f
    const val VOLUME_ZONE_RATIO = 0.72f
    const val LEFT_TAP_ZONE_RATIO = 0.34f
    const val RIGHT_TAP_ZONE_RATIO = 0.68f
    const val MIN_BRIGHTNESS = 0.02f
    const val MAX_BRIGHTNESS = 1.0f
    const val PINCH_ZOOM_IN_THRESHOLD = 1.14f
    const val PINCH_ZOOM_OUT_THRESHOLD = 0.87f

    enum class VerticalDragMode {
        BRIGHTNESS,
        CHANNEL_SWIPE,
        VOLUME
    }

    enum class PinchAction {
        NONE,
        ZOOM_COVER,
        FIT_ORIGINAL
    }

    enum class TapZone {
        LEFT_DRAWER,
        CENTER_CONTROLS,
        RIGHT_CONTROLS
    }

    fun classifyVerticalZone(downX: Float, widthPx: Int): VerticalDragMode {
        if (widthPx <= 0) return VerticalDragMode.CHANNEL_SWIPE
        val ratio = (downX / widthPx.toFloat()).coerceIn(0f, 1f)
        return when {
            ratio < BRIGHTNESS_ZONE_RATIO -> VerticalDragMode.BRIGHTNESS
            ratio > VOLUME_ZONE_RATIO -> VerticalDragMode.VOLUME
            else -> VerticalDragMode.CHANNEL_SWIPE
        }
    }

    fun classifyTapZone(downX: Float, widthPx: Int): TapZone {
        if (widthPx <= 0) return TapZone.CENTER_CONTROLS
        val ratio = (downX / widthPx.toFloat()).coerceIn(0f, 1f)
        return when {
            ratio <= LEFT_TAP_ZONE_RATIO -> TapZone.LEFT_DRAWER
            ratio >= RIGHT_TAP_ZONE_RATIO -> TapZone.RIGHT_CONTROLS
            else -> TapZone.CENTER_CONTROLS
        }
    }

    /**
     * Computes new normalized brightness [0.02, 1.0] where dragging UP (negative deltaY) increases brightness.
     * Full range takes ~62% of screen height for comfortable single-hand control.
     */
    fun computeAdjustedBrightness(startBrightness: Float, deltaY: Float, heightPx: Int): Float {
        if (heightPx <= 0) return startBrightness.coerceIn(MIN_BRIGHTNESS, MAX_BRIGHTNESS)
        val effectiveHeight = heightPx * 0.62f
        val change = -deltaY / effectiveHeight
        return (startBrightness + change).coerceIn(MIN_BRIGHTNESS, MAX_BRIGHTNESS)
    }

    /**
     * Computes new integer media volume [0, maxVolume] where dragging UP (negative deltaY) increases volume.
     */
    fun computeAdjustedVolume(startNormalized: Float, deltaY: Float, heightPx: Int, maxVolume: Int): Int {
        if (maxVolume <= 0) return 0
        if (heightPx <= 0) return (startNormalized * maxVolume).toInt().coerceIn(0, maxVolume)
        val effectiveHeight = heightPx * 0.62f
        val nextNorm = (startNormalized + (-deltaY / effectiveHeight)).coerceIn(0f, 1f)
        return Math.round(nextNorm * maxVolume).coerceIn(0, maxVolume)
    }

    fun computePinchAction(cumulativeScale: Float): PinchAction = when {
        cumulativeScale >= PINCH_ZOOM_IN_THRESHOLD -> PinchAction.ZOOM_COVER
        cumulativeScale <= PINCH_ZOOM_OUT_THRESHOLD -> PinchAction.FIT_ORIGINAL
        else -> PinchAction.NONE
    }
}
