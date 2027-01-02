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
        assertEquals(MobileGestureMath.TapZone.LEFT_DRAWER, MobileGestureMath.classifyTapZone(400f, width))
        assertEquals(MobileGestureMath.TapZone.CENTER_CONTROLS, MobileGestureMath.classifyTapZone(400f, width, isTablet = true))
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

    @Test
    fun `tablet zones keep wider center area for channel swipe and controls`() {
        val width = 1000
        // 25% is brightness on phone, but center channel swipe on tablet
        assertEquals(MobileGestureMath.VerticalDragMode.BRIGHTNESS, MobileGestureMath.classifyVerticalZone(250f, width, isTablet = false))
        assertEquals(MobileGestureMath.VerticalDragMode.CHANNEL_SWIPE, MobileGestureMath.classifyVerticalZone(250f, width, isTablet = true))
        // 75% is volume on phone, but center channel swipe on tablet
        assertEquals(MobileGestureMath.VerticalDragMode.VOLUME, MobileGestureMath.classifyVerticalZone(750f, width, isTablet = false))
        assertEquals(MobileGestureMath.VerticalDragMode.CHANNEL_SWIPE, MobileGestureMath.classifyVerticalZone(750f, width, isTablet = true))
        // 30% is drawer on phone, center controls on tablet
        assertEquals(MobileGestureMath.TapZone.LEFT_DRAWER, MobileGestureMath.classifyTapZone(300f, width, isTablet = false))
        assertEquals(MobileGestureMath.TapZone.CENTER_CONTROLS, MobileGestureMath.classifyTapZone(300f, width, isTablet = true))
    }

    @Test
    fun `shouldCloseDrawerOnSwipe requires deliberate horizontal left drag`() {
        assertEquals(true, MobileGestureMath.shouldCloseDrawerOnSwipe(dxPx = -120f, dyPx = 15f, thresholdPx = 64f))
        assertEquals(false, MobileGestureMath.shouldCloseDrawerOnSwipe(dxPx = -50f, dyPx = 5f, thresholdPx = 64f))
        assertEquals(false, MobileGestureMath.shouldCloseDrawerOnSwipe(dxPx = -100f, dyPx = 80f, thresholdPx = 64f))
        assertEquals(false, MobileGestureMath.shouldCloseDrawerOnSwipe(dxPx = 120f, dyPx = 0f, thresholdPx = 64f))
    }

    @Test
    fun `adaptive QR and dialog widths fit short landscape phones and large tablets`() {
        val d = 2f
        val shortPhoneQr = MobileGestureMath.computeAdaptiveQrSizePx(
            windowHeightPx = (360 * d).toInt(),
            windowWidthPx = (800 * d).toInt(),
            density = d
        )
        assertEquals((164 * d).toInt(), shortPhoneQr)

        val tabletQr = MobileGestureMath.computeAdaptiveQrSizePx(
            windowHeightPx = (800 * d).toInt(),
            windowWidthPx = (1280 * d).toInt(),
            density = d
        )
        assertEquals((260 * d).toInt(), tabletQr)

        val tabletImportW = MobileGestureMath.computeDialogCardWidthPx(
            windowWidthPx = (1280 * d).toInt(),
            maxDp = 640f,
            ratio = 0.92f,
            density = d
        )
        assertEquals((640 * d).toInt(), tabletImportW)
    }
}
