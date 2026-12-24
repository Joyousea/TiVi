package com.example

import com.example.ui.MobileGestureMath
import org.junit.Assert.assertEquals
import org.junit.Test

class MobileGestureMathTest {

    @Test
    fun `classifyVerticalZone maps left brightness, center channel swipe, right volume`() {
        val width = 1000
        assertEquals(MobileGestureMath.VerticalDragMode.BRIGHTNESS, MobileGestureMath.classifyVerticalZone(100f, width))
        assertEquals(MobileGestureMath.VerticalDragMode.CHANNEL_SWIPE, MobileGestureMath.classifyVerticalZone(500f, width))
        assertEquals(MobileGestureMath.VerticalDragMode.VOLUME, MobileGestureMath.classifyVerticalZone(900f, width))
    }

    @Test
    fun `classifyTapZone keeps left drawer zone and splits center and right`() {
        val width = 1000
        assertEquals(MobileGestureMath.TapZone.LEFT_DRAWER, MobileGestureMath.classifyTapZone(320f, width))
        assertEquals(MobileGestureMath.TapZone.CENTER_CONTROLS, MobileGestureMath.classifyTapZone(500f, width))
        assertEquals(MobileGestureMath.TapZone.RIGHT_CONTROLS, MobileGestureMath.classifyTapZone(850f, width))
    }

    @Test
    fun `computeAdjustedBrightness drags up to brighten and clamps safely`() {
        val h = 1000
        val brighter = MobileGestureMath.computeAdjustedBrightness(0.5f, deltaY = -310f, heightPx = h)
        assertEquals(1.0f, brighter, 0.01f)
        val clampedLow = MobileGestureMath.computeAdjustedBrightness(0.1f, deltaY = 600f, heightPx = h)
        assertEquals(MobileGestureMath.MIN_BRIGHTNESS, clampedLow, 0.001f)
    }

    @Test
    fun `computeAdjustedVolume drags up to increase and clamps between 0 and max`() {
        val h = 1000
        val louder = MobileGestureMath.computeAdjustedVolume(0.5f, deltaY = -310f, heightPx = h, maxVolume = 15)
        assertEquals(15, louder)
        val muted = MobileGestureMath.computeAdjustedVolume(0.2f, deltaY = 500f, heightPx = h, maxVolume = 15)
        assertEquals(0, muted)
    }

    @Test
    fun `computePinchAction triggers zoom cover on spread and fit original on pinch`() {
        assertEquals(MobileGestureMath.PinchAction.ZOOM_COVER, MobileGestureMath.computePinchAction(1.2f))
        assertEquals(MobileGestureMath.PinchAction.FIT_ORIGINAL, MobileGestureMath.computePinchAction(0.8f))
        assertEquals(MobileGestureMath.PinchAction.NONE, MobileGestureMath.computePinchAction(1.0f))
    }
}
