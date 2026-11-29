package com.vos.actuator;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import com.vos.actuator.timer.AlarmScheduler;
import com.vos.actuator.timer.TimerEntry;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * {@link AlarmScheduler} on {@link AlarmManager} (row 23, M2-TIMER-01 #58), with no new manifest permission.
 *
 * <p>The actuator holds neither {@code SCHEDULE_EXACT_ALARM} nor {@code USE_EXACT_ALARM}. When the owner has
 * granted exact alarms through Settings ({@link AlarmManager#canScheduleExactAlarms()}), owner entries use
 * {@code setAlarmClock} and internal ones {@code setExactAndAllowWhileIdle}. Otherwise, or when the exact call
 * throws {@link SecurityException}, the entry falls back to the permission-free inexact
 * {@code setAndAllowWhileIdle} and the downgrade is audited as {@code timer.arm_inexact}. A missing
 * {@code AlarmManager} throws, so {@code TimerScheduler} refuses the set with {@code cannot_arm} rather than
 * persisting an entry that can never fire.
 *
 * <p>Each alarm is an immutable explicit broadcast {@link PendingIntent} to the existing non-exported
 * {@link BootCheck} receiver, keyed by the entry id in the intent data, so arming an id again replaces it.
 * Delivery to {@code TimerScheduler.onAlarmFired} is not wired yet: {@code BootCheck} ignores this action
 * until a timer fire handler exists.
 */
final class AndroidAlarmScheduler implements AlarmScheduler {
    static final String ACTION_TIMER_FIRE = "com.vos.actuator.action.TIMER_FIRE";
    static final String EXTRA_TIMER_ID = "com.vos.actuator.extra.TIMER_ID";
    static final String DATA_SCHEME = "vos-timer";
    private static final Pattern AUDIT_ID = Pattern.compile("[A-Za-z0-9_.:-]{1,64}");

    /** How an entry is armed. */
    enum Strategy { UNAVAILABLE, ALARM_CLOCK, EXACT_WHILE_IDLE, INEXACT_WHILE_IDLE }

    /** The AlarmManager calls this class makes, behind a seam so the fallback rules stay pure-JVM testable. */
    interface Backend {
        boolean available();

        boolean canScheduleExact();

        void setAlarmClock(String id, long atWallMs);

        void setExactAndAllowWhileIdle(String id, long atWallMs);

        void setAndAllowWhileIdle(String id, long atWallMs);

        void cancel(String id);
    }

    private final Backend backend;
    private final Consumer<Map<String, Object>> audit;

    AndroidAlarmScheduler(Backend backend, Consumer<Map<String, Object>> audit) {
        this.backend = Objects.requireNonNull(backend, "backend");
        this.audit = audit == null ? m -> { } : audit;
    }

    static AndroidAlarmScheduler forContext(Context context, Consumer<Map<String, Object>> audit) {
        Context app = context.getApplicationContext() == null ? context : context.getApplicationContext();
        AlarmManager am = app.getSystemService(AlarmManager.class);
        return new AndroidAlarmScheduler(new Backend() {
            @Override
            public boolean available() {
                return am != null;
            }

            @Override
            public boolean canScheduleExact() {
                return am != null && am.canScheduleExactAlarms();
            }

            @Override
            public void setAlarmClock(String id, long atWallMs) {
                am.setAlarmClock(new AlarmManager.AlarmClockInfo(atWallMs, null), pendingIntent(app, id, true));
            }

            @Override
            public void setExactAndAllowWhileIdle(String id, long atWallMs) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atWallMs, pendingIntent(app, id, true));
            }

            @Override
            public void setAndAllowWhileIdle(String id, long atWallMs) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atWallMs, pendingIntent(app, id, true));
            }

            @Override
            public void cancel(String id) {
                if (am == null) {
                    return;
                }
                PendingIntent pi = pendingIntent(app, id, false);
                if (pi != null) {
                    am.cancel(pi);
                    pi.cancel();
                }
            }
        }, audit);
    }

    private static PendingIntent pendingIntent(Context app, String id, boolean create) {
        Intent intent = new Intent(ACTION_TIMER_FIRE)
                .setClass(app, BootCheck.class)
                .setData(Uri.parse(dataUri(id)))
                .putExtra(EXTRA_TIMER_ID, id);
        int flags = PendingIntent.FLAG_IMMUTABLE
                | (create ? PendingIntent.FLAG_UPDATE_CURRENT : PendingIntent.FLAG_NO_CREATE);
        return PendingIntent.getBroadcast(app, requestCode(id), intent, flags);
    }

    /** The intent data that makes each entry's {@code PendingIntent} distinct ({@code Intent.filterEquals}). */
    static String dataUri(String id) {
        return DATA_SCHEME + "://fire/" + URLEncoder.encode(id == null ? "" : id, StandardCharsets.UTF_8);
    }

    static int requestCode(String id) {
        return id == null ? 0 : id.hashCode();
    }

    /** The preferred strategy before any fallback. */
    static Strategy chooseStrategy(boolean available, boolean canScheduleExact, boolean alarmClock) {
        if (!available) {
            return Strategy.UNAVAILABLE;
        }
        if (!canScheduleExact) {
            return Strategy.INEXACT_WHILE_IDLE;
        }
        return alarmClock ? Strategy.ALARM_CLOCK : Strategy.EXACT_WHILE_IDLE;
    }

    @Override
    public void arm(TimerEntry entry, boolean alarmClock) {
        Objects.requireNonNull(entry, "entry");
        armAt(entry.id, entry.triggerAtWallMs, alarmClock);
    }

    /** Arms {@code id} and returns the strategy actually used; throws when no AlarmManager exists. */
    Strategy armAt(String id, long atWallMs, boolean alarmClock) {
        boolean available = backend.available();
        boolean canExact = false;
        if (available) {
            try {
                canExact = backend.canScheduleExact();
            } catch (RuntimeException e) {
                canExact = false;
            }
        }
        Strategy strategy = chooseStrategy(available, canExact, alarmClock);
        String downgradeReason = canExact ? null : "exact_not_granted";
        switch (strategy) {
            case UNAVAILABLE:
                throw new IllegalStateException("alarm_manager_unavailable");
            case ALARM_CLOCK:
            case EXACT_WHILE_IDLE:
                try {
                    if (strategy == Strategy.ALARM_CLOCK) {
                        backend.setAlarmClock(id, atWallMs);
                    } else {
                        backend.setExactAndAllowWhileIdle(id, atWallMs);
                    }
                    return strategy;
                } catch (SecurityException e) {
                    downgradeReason = "exact_security_exception";
                }
                break;
            default:
                break;
        }
        backend.setAndAllowWhileIdle(id, atWallMs);
        audit.accept(inexactAuditLine(id, alarmClock, downgradeReason));
        return Strategy.INEXACT_WHILE_IDLE;
    }

    @Override
    public void disarm(String id) {
        if (id == null || !backend.available()) {
            return;
        }
        backend.cancel(id);
    }

    static Map<String, Object> inexactAuditLine(String id, boolean alarmClock, String reason) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("event", "timer.arm_inexact");
        m.put("audit_class", "timer");
        m.put("id", id != null && AUDIT_ID.matcher(id).matches() ? id : "invalid");
        m.put("alarm_clock", alarmClock);
        m.put("reason", reason == null ? "" : reason);
        return m;
    }
}
