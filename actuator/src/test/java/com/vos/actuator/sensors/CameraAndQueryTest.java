package com.vos.actuator.sensors;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;

/**
 * Unit tests for {@link CameraLookController} (M5-CAM-01 #108, decision 37) and
 * {@link TypedDataQueryEngine} (M5-QUERY-01 #110, §3.5.2).
 */
public final class CameraAndQueryTest {

    // ---- M5-CAM-01 (#108): Camera look ----

    @Test
    public void offlineReadWipesFrameTogglesIndicatorAndUploadsNothing() {
        AtomicReference<byte[]> lastFrame = new AtomicReference<>();
        List<String> indicatorEvents = new ArrayList<>();
        List<Map<String, Object>> audit = new ArrayList<>();
        AtomicInteger visionCalls = new AtomicInteger(0);

        CameraLookController ctrl = new CameraLookController(
                () -> {
                    byte[] f = new byte[] { 1, 2, 3, 4, 5 };
                    lastFrame.set(f);
                    return f;
                },
                frame -> "EXP 2027-04 LOT 8821",
                (t, m, target, frame, noBystander) -> {
                    visionCalls.incrementAndGet();
                    return "unused";
                },
                null,
                new CameraLookController.Indicator() {
                    @Override public void onCameraStarted(String turnId) { indicatorEvents.add("on:" + turnId); }
                    @Override public void onCameraStopped(String turnId) { indicatorEvents.add("off:" + turnId); }
                },
                "t-1"::equals,
                () -> false,
                () -> true,
                audit::add);

        CameraLookController.LookResult res = ctrl.look("t-1", CameraLookController.Mode.READ, null);
        assertEquals(CameraLookController.Status.VERIFIED, res.status());
        assertEquals("EXP 2027-04 LOT 8821", res.answer());
        assertFalse(res.frameKept());
        assertEquals(CameraLookController.FRAME_NOT_KEPT, res.recordNote());
        assertFalse(res.uploadedToCloud());
        assertEquals(0, visionCalls.get());
        assertEquals(List.of("on:t-1", "off:t-1"), indicatorEvents);
        // Ephemeral frame buffer wiped to zeros
        assertArrayEquals(new byte[] { 0, 0, 0, 0, 0 }, lastFrame.get());
    }

    @Test
    public void describeFindGuidedFramingAndOutOfTurnRefusalEnforceInvariants() {
        AtomicInteger captureCalls = new AtomicInteger(0);
        AtomicInteger frameIdx = new AtomicInteger(0);
        AtomicBoolean forbidBystandersObserved = new AtomicBoolean(false);
        List<Map<String, Object>> audit = new ArrayList<>();

        CameraLookController ctrl = new CameraLookController(
                () -> {
                    captureCalls.incrementAndGet();
                    return new byte[] { 9, 8, 7 };
                },
                f -> "",
                (turnId, mode, target, frame, noBystander) -> {
                    forbidBystandersObserved.set(noBystander);
                    if (mode == CameraLookController.Mode.FIND) {
                        return "There is a blue " + target + " on the left side of the desk.";
                    }
                    return "A desk with a laptop and a person identified as John Doe in the background.";
                },
                f -> {
                    int n = frameIdx.incrementAndGet();
                    return n < 3
                            ? new CameraLookController.FramingFeedback(false, "Move slightly left.")
                            : new CameraLookController.FramingFeedback(true, "Letter is centered.");
                },
                new CameraLookController.Indicator() {
                    @Override public void onCameraStarted(String turnId) { }
                    @Override public void onCameraStopped(String turnId) { }
                },
                "t-open"::equals,
                () -> false,
                () -> true,
                audit::add);

        // Out-of-turn attempt -> refused & audited, 0 captures
        CameraLookController.LookResult outOfTurn =
                ctrl.look("t-closed", CameraLookController.Mode.DESCRIBE, null);
        assertEquals(CameraLookController.Status.REFUSED_OUT_OF_TURN, outOfTurn.status());
        assertEquals(0, captureCalls.get());
        assertTrue(audit.stream().anyMatch(m -> "camera.refused_out_of_turn".equals(m.get("event"))));

        // Describe -> answered, bystander name stripped, frame not kept
        CameraLookController.LookResult desc =
                ctrl.look("t-open", CameraLookController.Mode.DESCRIBE, null);
        assertEquals(CameraLookController.Status.VERIFIED, desc.status());
        assertTrue(forbidBystandersObserved.get());
        assertFalse(desc.answer().contains("John Doe"));
        assertFalse(desc.frameKept());
        assertEquals(CameraLookController.FRAME_NOT_KEPT, desc.recordNote());

        // Find mug -> answered
        CameraLookController.LookResult find =
                ctrl.look("t-open", CameraLookController.Mode.FIND, "mug");
        assertEquals(CameraLookController.Status.VERIFIED, find.status());
        assertTrue(find.answer().contains("mug"));

        // Guided framing converges within <=5 prompts
        CameraLookController.LookResult framed =
                ctrl.guideFramingUntilConverged("t-open", CameraLookController.TARGET_MAX_FRAMING_PROMPTS);
        assertEquals(CameraLookController.Status.VERIFIED, framed.status());
        assertEquals(3, framed.framingPromptsUsed());
        assertFalse(framed.frameKept());
    }

    // ---- M5-QUERY-01 (#110): Typed data queries ----

    @Test
    public void typedQueriesAnswerFourDeviceDataAsksWithZeroUiStepsAndRefuseSmsHonestly() throws Exception {
        List<Map<String, Object>> audit = new ArrayList<>();
        TypedDataQueryEngine engine = new TypedDataQueryEngine(new TypedDataQueryEngine.Platform() {
            @Override public int countPhotosBetween(long fromWallMs, long toWallMs) { return 14; }
            @Override public Boolean isBluetoothEnabled() { return true; }
            @Override public TypedDataQueryEngine.StorageStats readInternalStorage() {
                return new TypedDataQueryEngine.StorageStats(42L * 1024 * 1024 * 1024, 128L * 1024 * 1024 * 1024);
            }
            @Override public List<TypedDataQueryEngine.InstalledApp> listAppsInstalledSince(long sinceWallMs) {
                return List.of(
                        new TypedDataQueryEngine.InstalledApp("net.gsantner.markor", "Markor", sinceWallMs + 1000),
                        new TypedDataQueryEngine.InstalledApp("app.organicmaps", "Organic Maps", sinceWallMs + 2000));
            }
        }, audit::add);

        // 1. Photos last week
        TypedDataQueryEngine.QueryResult photos = engine.queryPhotosCount(1_000L, 604_800_000L);
        assertEquals(TypedDataQueryEngine.Status.VERIFIED, photos.status());
        assertEquals(14, photos.data().getInt("count"));
        assertEquals(0, photos.rung7Steps());
        assertEquals(0, photos.cloudImages());

        // 2. Bluetooth state
        TypedDataQueryEngine.QueryResult bt = engine.queryBluetoothState();
        assertEquals(TypedDataQueryEngine.Status.VERIFIED, bt.status());
        assertTrue(bt.data().getBoolean("enabled"));
        assertTrue(bt.plainAnswer().contains("Bluetooth is on"));
        assertEquals(0, bt.rung7Steps());

        // 3. Free storage
        TypedDataQueryEngine.QueryResult storage = engine.queryStorageFree();
        assertEquals(TypedDataQueryEngine.Status.VERIFIED, storage.status());
        assertTrue(storage.plainAnswer().contains("42.0 GB"));
        assertEquals(0, storage.cloudImages());

        // 4. Apps installed this month
        TypedDataQueryEngine.QueryResult apps = engine.queryInstalledAppsSince(10_000L);
        assertEquals(TypedDataQueryEngine.Status.VERIFIED, apps.status());
        assertEquals(2, apps.data().getInt("count"));
        assertTrue(apps.plainAnswer().contains("Markor"));
        assertTrue(apps.plainAnswer().contains("Organic Maps"));

        // 5. Texts today -> honest UNSUPPORTED, 0 rung-7 steps (Messaging never opened)
        TypedDataQueryEngine.QueryResult sms = engine.querySmsCountUnsupported();
        assertEquals(TypedDataQueryEngine.Status.UNSUPPORTED, sms.status());
        assertEquals(0, sms.rung7Steps());
        assertEquals(0, sms.cloudImages());
        assertTrue(audit.stream().anyMatch(m -> "query.unsupported".equals(m.get("event"))));
    }
}
