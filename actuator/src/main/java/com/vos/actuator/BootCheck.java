package com.vos.actuator;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import com.vos.actuator.mode.AgentMode;
import com.vos.actuator.timer.TimerScheduler;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;

/**
 * Non-exported receiver for two broadcasts: after boot it checks the assistant role (decision 45) and
 * re-arms / settles the timer file ({@link TimerScheduler#onBootCompleted}); and it receives the explicit,
 * immutable {@link AndroidAlarmScheduler#ACTION_TIMER_FIRE} {@code PendingIntent}s armed by
 * {@link AndroidAlarmScheduler}, delivering each to {@link TimerScheduler#onAlarmFired} under the owner's
 * current agent mode (decision 20: Paused holds internal wakeups until resume).
 *
 * <p>The alarm action needs no intent filter: the {@code PendingIntent} names this class explicitly, and
 * the receiver stays {@code exported=false}, so no other app can forge a fire.
 */
public final class BootCheck extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) {
            return;
        }
        ActuatorApp app = (ActuatorApp) context.getApplicationContext();
        String action = intent.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(action)) {
            app.roleWatch().check("boot");
            AgentMode mode = app.modeController().mode();
            app.timerScheduler().onBootCompleted(System.currentTimeMillis(), SystemClock.elapsedRealtime(),
                    TimerFireAudit.schedulerMode(mode), app.timerFireHandler());
        } else if (AndroidAlarmScheduler.ACTION_TIMER_FIRE.equals(action)) {
            String id = timerIdFrom(intent.getStringExtra(AndroidAlarmScheduler.EXTRA_TIMER_ID),
                    intent.getDataString());
            dispatchTimerFire(app.timerScheduler(), id, app.modeController().mode(), app.timerFireHandler());
        }
    }

    /**
     * The timer id from the {@link AndroidAlarmScheduler#EXTRA_TIMER_ID} extra, else decoded from the
     * {@link AndroidAlarmScheduler#dataUri} intent data; null when neither carries a non-blank id.
     */
    static String timerIdFrom(String extraId, String dataUri) {
        if (extraId != null && !extraId.isBlank()) {
            return extraId.trim();
        }
        String prefix = AndroidAlarmScheduler.DATA_SCHEME + "://fire/";
        if (dataUri == null || !dataUri.startsWith(prefix)) {
            return null;
        }
        String encoded = dataUri.substring(prefix.length());
        try {
            String id = URLDecoder.decode(encoded, StandardCharsets.UTF_8);
            return id.isBlank() ? null : id.trim();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * Delivers one alarm to {@code scheduler}. A missing id is ignored without touching the scheduler; an
     * unknown, stale or early id is audited and ignored by the scheduler itself. Returns whether anything
     * fired or was held.
     */
    static boolean dispatchTimerFire(TimerScheduler scheduler, String id, AgentMode mode,
            TimerScheduler.FireHandler handler) {
        if (scheduler == null || handler == null || id == null || id.isBlank()) {
            return false;
        }
        return scheduler.onAlarmFired(id, TimerFireAudit.schedulerMode(mode), handler);
    }
}
