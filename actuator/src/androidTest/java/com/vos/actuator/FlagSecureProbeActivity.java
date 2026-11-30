package com.vos.actuator;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.view.View;
import android.view.WindowManager;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Instrumentation-only {@code FLAG_SECURE} test activity (S-10 #20).
 *
 * <p>Lives strictly under {@code actuator/src/androidTest/} (never packaged into debug or release
 * {@code com.vos.actuator} APKs). Draws a solid bright green ({@code #FF00FF00}) full-screen view
 * behind {@link WindowManager.LayoutParams#FLAG_SECURE} so {@link ActuatorAdapterProbe} can verify
 * empirically that {@code AccessibilityService.takeScreenshot} never exposes secure window pixels.
 */
public final class FlagSecureProbeActivity extends Activity {
    private static volatile CountDownLatch focusLatch = new CountDownLatch(1);
    private static volatile FlagSecureProbeActivity active;

    static void resetLatch() {
        focusLatch = new CountDownLatch(1);
    }

    static boolean awaitFocused(long timeoutMs) throws InterruptedException {
        return focusLatch.await(timeoutMs, TimeUnit.MILLISECONDS);
    }

    static void finishActive() {
        FlagSecureProbeActivity act = active;
        if (act != null) {
            act.runOnUiThread(act::finish);
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        View v = new View(this);
        v.setBackgroundColor(Color.GREEN);
        setContentView(v);
        active = this;
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            focusLatch.countDown();
        }
    }

    @Override
    protected void onDestroy() {
        if (active == this) {
            active = null;
        }
        super.onDestroy();
    }
}
