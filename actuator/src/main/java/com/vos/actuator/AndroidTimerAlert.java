package com.vos.actuator;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.os.Handler;
import android.os.Looper;
import com.vos.actuator.timer.TimerEntry;
import com.vos.actuator.timer.TimerScheduler;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * The owner-visible, fully offline presentation of a delivered timer fire (M2-TIMER-01 #58): a local
 * notification on the {@value #CHANNEL} channel for {@code RING}, {@code RING_PLAIN} and {@code MISSED}
 * deliveries ({@code WAKE} / {@code REVERT} are the agent's own and are never shown), plus a brief
 * alarm-stream tone only for a {@code RING} that is not {@code silent_if_quiet} (Full mode).
 *
 * <p>The channel itself is soundless, so Quiet / Paused / {@code RING_PLAIN} / {@code MISSED} never make a
 * sound. The owner's label is shown in the local notification (sanitized and capped) but never written to
 * the {@code timer.alert} audit line, which carries only booleans. Uses only {@code POST_NOTIFICATIONS},
 * already declared; a missing grant, a null {@link NotificationManager} or a device without a tone
 * generator (headless / emulator) degrades to a no-op instead of crashing.
 */
final class AndroidTimerAlert implements TimerFireAudit.AlertSink {
    static final String CHANNEL = "vos_timers";
    static final String CHANNEL_NAME = "VOS timers";
    static final String EVENT = "timer.alert";
    /** The tone pulse length; the generator is released shortly after. */
    static final int TONE_MS = 600;
    private static final int TONE_VOLUME = 80;

    private final Context context;
    private final Consumer<Map<String, Object>> audit;

    AndroidTimerAlert(Context context, Consumer<Map<String, Object>> audit) {
        Context app = Objects.requireNonNull(context, "context").getApplicationContext();
        this.context = app != null ? app : context;
        this.audit = audit == null ? line -> { } : audit;
    }

    @Override
    public void alert(TimerEntry entry, TimerScheduler.Delivery delivery, boolean silentIfQuiet) {
        if (!shouldNotify(entry, delivery)) {
            return;
        }
        boolean posted = postNotification(entry, delivery);
        boolean toned = shouldPlayTone(delivery, silentIfQuiet) && playTone();
        audit.accept(alertAuditLine(entry, delivery, posted, toned));
    }

    // ---------------------------------------------------------------- pure helpers (JVM-tested)

    /** Only owner-visible deliveries of owner kinds are shown. */
    static boolean shouldNotify(TimerEntry entry, TimerScheduler.Delivery delivery) {
        if (entry == null || delivery == null) {
            return false;
        }
        return delivery == TimerScheduler.Delivery.RING
                || delivery == TimerScheduler.Delivery.RING_PLAIN
                || delivery == TimerScheduler.Delivery.MISSED;
    }

    /** A sound is only ever made for a Full-mode {@code RING}. */
    static boolean shouldPlayTone(TimerScheduler.Delivery delivery, boolean silentIfQuiet) {
        return delivery == TimerScheduler.Delivery.RING && !silentIfQuiet;
    }

    static String notificationTitle(TimerEntry entry, TimerScheduler.Delivery delivery) {
        boolean alarm = entry != null && entry.kind == TimerEntry.Kind.OWNER_ALARM;
        if (delivery == TimerScheduler.Delivery.MISSED) {
            return alarm ? "Missed alarm" : "Missed timer";
        }
        return alarm ? "Alarm" : "Timer done";
    }

    /** The owner's label, sanitized; or a generic line when there is none. */
    static String notificationText(TimerEntry entry, TimerScheduler.Delivery delivery) {
        String label = safeLabel(entry == null ? null : entry.label);
        if (!label.isEmpty()) {
            return label;
        }
        boolean alarm = entry != null && entry.kind == TimerEntry.Kind.OWNER_ALARM;
        if (delivery == TimerScheduler.Delivery.MISSED) {
            return alarm ? "Your alarm went off while the phone was off." : "Your timer ended while the phone was off.";
        }
        return alarm ? "Your alarm is ringing." : "Your timer is up.";
    }

    /** Control/format characters removed, whitespace collapsed, capped at {@link TimerEntry#MAX_LABEL}. */
    static String safeLabel(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder b = new StringBuilder(Math.min(raw.length(), TimerEntry.MAX_LABEL + 1));
        boolean space = false;
        for (int i = 0; i < raw.length(); ) {
            int cp = raw.codePointAt(i);
            i += Character.charCount(cp);
            int type = Character.getType(cp);
            if (Character.isWhitespace(cp) || Character.isSpaceChar(cp)) {
                space = b.length() > 0;
                continue;
            }
            if (type == Character.CONTROL || type == Character.FORMAT || type == Character.UNASSIGNED
                    || type == Character.PRIVATE_USE || type == Character.SURROGATE) {
                continue;
            }
            if (space) {
                b.append(' ');
                space = false;
            }
            b.appendCodePoint(cp);
        }
        String s = b.toString();
        if (s.codePointCount(0, s.length()) > TimerEntry.MAX_LABEL) {
            s = s.substring(0, s.offsetByCodePoints(0, TimerEntry.MAX_LABEL - 1)) + "…";
        }
        return s;
    }

    /** The {@code timer.alert} audit line: what was presented, never the label. */
    static Map<String, Object> alertAuditLine(TimerEntry entry, TimerScheduler.Delivery delivery, boolean posted,
            boolean toned) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", EVENT);
        line.put("audit_class", "timer");
        String id = entry == null ? null : entry.id;
        line.put("id", id != null && id.matches("[A-Za-z0-9_.:-]{1,64}") ? id : "invalid");
        line.put("delivery", delivery == null ? "unknown" : delivery.name());
        line.put("notification_posted", posted);
        line.put("tone_played", toned);
        return line;
    }

    // ---------------------------------------------------------------- Android side

    private boolean postNotification(TimerEntry entry, TimerScheduler.Delivery delivery) {
        try {
            NotificationManager nm = context.getSystemService(NotificationManager.class);
            if (nm == null) {
                return false;
            }
            NotificationChannel ch = new NotificationChannel(CHANNEL, CHANNEL_NAME,
                    NotificationManager.IMPORTANCE_HIGH);
            ch.setSound(null, null); // the only sound is the Full-mode tone below
            nm.createNotificationChannel(ch);
            if (!nm.areNotificationsEnabled()) {
                return false;
            }
            Notification n = new Notification.Builder(context, CHANNEL)
                    .setSmallIcon(R.drawable.ic_vos)
                    .setContentTitle(notificationTitle(entry, delivery))
                    .setContentText(notificationText(entry, delivery))
                    .setCategory(delivery == TimerScheduler.Delivery.MISSED
                            ? Notification.CATEGORY_REMINDER : Notification.CATEGORY_ALARM)
                    .setAutoCancel(true)
                    .setWhen(System.currentTimeMillis())
                    .setShowWhen(true)
                    .build();
            nm.notify(entry.id, NotificationIds.TIMER, n);
            return true;
        } catch (RuntimeException e) { // SecurityException included: no grant, or a locked-down device
            return false;
        }
    }

    private boolean playTone() {
        try {
            Looper mainLooper = Looper.getMainLooper();
            if (mainLooper == null) {
                return false;
            }
            Handler main = new Handler(mainLooper);
            if (Looper.myLooper() == mainLooper) {
                return startToneOnMain(main);
            }
            CountDownLatch done = new CountDownLatch(1);
            AtomicBoolean played = new AtomicBoolean(false);
            if (!main.post(() -> {
                try {
                    played.set(startToneOnMain(main));
                } finally {
                    done.countDown();
                }
            })) {
                return false;
            }
            try {
                return done.await(500L, TimeUnit.MILLISECONDS) && played.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        } catch (RuntimeException e) { // no audio HAL (headless / emulator), or SecurityException
            return false;
        }
    }

    /** Creates, starts, and schedules release of {@link ToneGenerator} strictly on the main looper thread. */
    private static boolean startToneOnMain(Handler main) {
        ToneGenerator tone = null;
        try {
            tone = new ToneGenerator(AudioManager.STREAM_ALARM, TONE_VOLUME);
            if (!tone.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, TONE_MS)) {
                safeRelease(tone);
                return false;
            }
            ToneGenerator started = tone;
            if (!main.postDelayed(() -> safeRelease(started), TONE_MS + 200L)) {
                safeRelease(started);
                return false;
            }
            return true;
        } catch (RuntimeException e) {
            safeRelease(tone);
            return false;
        }
    }

    private static void safeRelease(ToneGenerator tone) {
        if (tone != null) {
            try {
                tone.release();
            } catch (RuntimeException ignored) {
                // Already released or the audio service went away.
            }
        }
    }
}
