package com.vos.actuator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.view.InputDevice;
import android.view.MotionEvent;
import com.vos.actuator.worklog.TakeoverController;
import org.junit.Test;

public class HandsAndWave15WiringTest {

    @Test
    public void s09PanelTouchFilterAcceptsRealTouchscreenAndClassifiesStrayVsRealTakeover() {
        assertTrue("real panel touchscreen must pass filter",
                HandsService.isPanelTouchscreenEvent(InputDevice.SOURCE_TOUCHSCREEN, 4));
        assertFalse("virtual/injected deviceId=0 must never forward (§5.7 panel-only)",
                HandsService.isPanelTouchscreenEvent(InputDevice.SOURCE_TOUCHSCREEN, 0));
        assertFalse("virtual/injected deviceId=-1 must never forward",
                HandsService.isPanelTouchscreenEvent(InputDevice.SOURCE_TOUCHSCREEN, -1));
        assertFalse("non-touchscreen mouse event must not forward",
                HandsService.isPanelTouchscreenEvent(InputDevice.SOURCE_MOUSE, 4));

        // Initial ACTION_DOWN or brief ACTION_MOVE does not prematurely cancel
        assertNull(HandsService.classifyPanelTouch(MotionEvent.ACTION_DOWN, 0L, "com.android.settings"));
        assertNull(HandsService.classifyPanelTouch(MotionEvent.ACTION_MOVE, 50L, "com.android.settings"));

        // Brief < 100 ms tap -> STRAY_TOUCH (pauses 1.5 s, never cancels)
        TakeoverController.Touch briefTap =
                HandsService.classifyPanelTouch(MotionEvent.ACTION_UP, 40L, "com.android.settings");
        assertNotNull(briefTap);
        assertEquals(TakeoverController.Classification.STRAY_TOUCH, TakeoverController.classify(briefTap));

        // ACTION_CANCEL -> palm -> STRAY_TOUCH
        TakeoverController.Touch palm =
                HandsService.classifyPanelTouch(MotionEvent.ACTION_CANCEL, 20L, "com.android.settings");
        assertNotNull(palm);
        assertEquals(TakeoverController.Classification.STRAY_TOUCH, TakeoverController.classify(palm));

        // Sustained >= 100 ms tap or drag -> REAL_TAKEOVER (cancels task)
        TakeoverController.Touch sustainedTap =
                HandsService.classifyPanelTouch(MotionEvent.ACTION_UP, 150L, "com.android.settings");
        assertNotNull(sustainedTap);
        assertEquals(TakeoverController.Classification.REAL_TAKEOVER, TakeoverController.classify(sustainedTap));

        TakeoverController.Touch sustainedMove =
                HandsService.classifyPanelTouch(MotionEvent.ACTION_MOVE, 120L, "com.android.settings");
        assertNotNull(sustainedMove);
        assertEquals(TakeoverController.Classification.REAL_TAKEOVER, TakeoverController.classify(sustainedMove));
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

        // S-10 cooldown pacer boundary checks
        assertEquals(0L, HandsService.screenshotCooldownRemainingMs(1_000L, Long.MIN_VALUE, 1_000L));
        assertEquals(750L, HandsService.screenshotCooldownRemainingMs(1_250L, 1_000L, 1_000L));
        assertEquals(0L, HandsService.screenshotCooldownRemainingMs(2_000L, 1_000L, 1_000L));
        assertEquals(0L, HandsService.screenshotCooldownRemainingMs(2_500L, 1_000L, 1_000L));
    }
}
