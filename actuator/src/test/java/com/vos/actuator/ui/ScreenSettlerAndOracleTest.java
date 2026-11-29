package com.vos.actuator.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** M3-SETTLE-01 and M3-DONE-01 pure-JVM tests. */
public class ScreenSettlerAndOracleTest {
    @Test
    public void settlerReachesSettledAfterQuietWindowAndIgnoresAlwaysMovingVideo() {
        ScreenSettler settler = new ScreenSettler(1000L);
        settler.onWindowStateChanged("com.video.app", 1000L);
        assertEquals(ScreenSettler.State.LOADING, settler.state(1200L));
        assertEquals(ScreenSettler.State.SETTLED, settler.state(1300L));

        // Continuous video updates on one region exceed 3 s -> tagged always moving.
        for (long t = 1400L; t <= 4600L; t += 200L) {
            settler.onContentChanged("com.video.app", "video_surface", t);
        }
        assertTrue(settler.alwaysMovingRegions().contains("video_surface"));
        // Subsequent video updates no longer prevent settling.
        long settledAt = 4800L;
        settler.onContentChanged("com.video.app", "video_surface", settledAt);
        assertEquals(ScreenSettler.State.SETTLED, settler.state(settledAt + 50L));

        // Switching to a new app clears always-moving tags and starts fresh.
        settler.onWindowStateChanged("com.android.settings", 5000L);
        assertTrue(settler.alwaysMovingRegions().isEmpty());
        assertEquals(ScreenSettler.State.LOADING, settler.state(5100L));
    }

    @Test
    public void busyIndicatorEscalatesToStillLoadingAndTimeout() {
        ScreenSettler settler = new ScreenSettler(0L);
        settler.setBusyIndicator(true, 1000L);
        assertEquals(ScreenSettler.State.LOADING, settler.state(5_000L));
        assertEquals(ScreenSettler.State.STILL_LOADING, settler.state(11_000L));
        assertEquals(ScreenSettler.State.LOADING_TIMEOUT, settler.state(31_000L));

        settler.setBusyIndicator(false, 31_100L);
        assertEquals(ScreenSettler.State.SETTLED, settler.state(31_400L));
    }

    @Test
    public void doneOracleEvaluatesSystemAndObservationPredicatesAndIgnoresSecureText() {
        ScreenSnapshot snap = ScreenSnapshot.builder()
                .foregroundPackage("com.android.settings")
                .mediaState("paused")
                .addNode(UiNode.builder("e1", new UiRect(0, 200, 1080, 320))
                        .windowPkg("com.android.settings").role("switch")
                        .text("Dark theme").checkable(true).checked(true).build())
                .addNode(UiNode.builder("e2", new UiRect(0, 400, 1080, 500))
                        .windowPkg("com.android.settings").role("text")
                        .text("Secret 999999").secureWindow(true).build())
                .build();

        DoneOracle.Evaluation pkgOk = DoneOracle.packageIs("com.android.settings").evaluate(snap);
        assertEquals(DoneOracle.Status.VERIFIED, pkgOk.status());

        DoneOracle.Evaluation mediaOk = DoneOracle.mediaStateIs("paused").evaluate(snap);
        assertEquals(DoneOracle.Status.VERIFIED, mediaOk.status());

        DoneOracle.Evaluation toggleOk = DoneOracle.toggleIs("dark theme", true).evaluate(snap);
        assertEquals(DoneOracle.Status.SATISFIED, toggleOk.status());

        // Secure-window text is never matched by textVisible.
        assertFalse(DoneOracle.textVisible("999999").evaluate(snap).isDone());

        // Conjunction of VERIFIED + SATISFIED yields SATISFIED (only all-VERIFIED yields VERIFIED).
        DoneOracle.Evaluation both = DoneOracle.and(
                DoneOracle.packageIs("com.android.settings"),
                DoneOracle.toggleIs("dark theme", true)).evaluate(snap);
        assertEquals(DoneOracle.Status.SATISFIED, both.status());
    }
}
