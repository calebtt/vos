package com.vos.actuator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.view.InputDevice;
import android.view.MotionEvent;
import org.junit.Test;

public class HandsAndWave15WiringTest {

    @Test
    public void s09PanelTouchFilterAcceptsRealTouchscreenDownAndCancelOnly() {
        assertTrue("real panel ACTION_DOWN must forward",
                HandsService.shouldForwardPanelTouch(
                        InputDevice.SOURCE_TOUCHSCREEN, 4, MotionEvent.ACTION_DOWN));
        assertTrue("real panel ACTION_CANCEL (palm) must forward",
                HandsService.shouldForwardPanelTouch(
                        InputDevice.SOURCE_TOUCHSCREEN, 4, MotionEvent.ACTION_CANCEL));

        assertFalse("virtual/injected deviceId=0 must never forward (§5.7 panel-only)",
                HandsService.shouldForwardPanelTouch(
                        InputDevice.SOURCE_TOUCHSCREEN, 0, MotionEvent.ACTION_DOWN));
        assertFalse("virtual/injected deviceId=-1 must never forward",
                HandsService.shouldForwardPanelTouch(
                        InputDevice.SOURCE_TOUCHSCREEN, -1, MotionEvent.ACTION_DOWN));
        assertFalse("non-touchscreen mouse event must not forward",
                HandsService.shouldForwardPanelTouch(
                        InputDevice.SOURCE_MOUSE, 4, MotionEvent.ACTION_DOWN));
        assertFalse("ACTION_MOVE must not spam takeover controller",
                HandsService.shouldForwardPanelTouch(
                        InputDevice.SOURCE_TOUCHSCREEN, 4, MotionEvent.ACTION_MOVE));
        assertFalse("ACTION_UP must not trigger takeover",
                HandsService.shouldForwardPanelTouch(
                        InputDevice.SOURCE_TOUCHSCREEN, 4, MotionEvent.ACTION_UP));
    }

    @Test
    public void s10ScreenshotProbeResultCarriesMetadataOnly() {
        HandsService.ScreenshotProbeResult ok =
                new HandsService.ScreenshotProbeResult(true, 0, 42L, 1080, 2400, true);
        assertTrue(ok.ok());
        assertTrue(ok.nonEmptyBuffer());
        assertEquals(42L, ok.elapsedMs());
        assertEquals(1080, ok.width());
        assertEquals(2400, ok.height());

        HandsService.ScreenshotProbeResult rateLimited =
                new HandsService.ScreenshotProbeResult(false, 5, 3L, 0, 0, false);
        assertFalse(rateLimited.ok());
        assertEquals(5, rateLimited.errorCode());
        assertFalse(rateLimited.nonEmptyBuffer());
    }
}
