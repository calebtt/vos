package com.vos.actuator;

import com.vos.actuator.mode.AgentMode;
import com.vos.actuator.timer.TimerEntry;
import com.vos.actuator.timer.TimerScheduler;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * The actuator's {@link TimerScheduler.FireHandler} (M2-TIMER-01 #58): records each delivered fire as a
 * {@code timer.delivered} audit line. The scheduler has already decided the {@link TimerScheduler.Delivery}
 * under decision 20 (and written its own {@code timer.fired} line); this handler adds the presentation the
 * Android side applies: {@code silent_if_quiet} says a ring is sound + notification only (no house voice),
 * which holds whenever the scheduler chose {@code RING_PLAIN} / {@code MISSED} or the owner's mode is Quiet
 * or Paused at delivery time.
 *
 * <p>Audit lines never carry the owner's label (the scheduler's own rule): only whether one is set and its
 * length. Ids failing the timer id grammar are recorded as {@code invalid}. A throw from the audit sink
 * propagates to the scheduler, which records {@code timer.deliver_failed}.
 *
 * <p>After the audit line, the fire is handed to an {@link AlertSink} (the owner-visible local alert, see
 * {@link AndroidTimerAlert}). A sink that throws is audited as {@code timer.alert_failed} and never undoes
 * the delivery.
 */
final class TimerFireAudit implements TimerScheduler.FireHandler {
    static final String EVENT = "timer.delivered";
    private static final Pattern AUDIT_ID = Pattern.compile("[A-Za-z0-9_.:-]{1,64}");

    static final String ALERT_FAILED_EVENT = "timer.alert_failed";

    /** Presents a delivered fire to the owner (notification, tone). Called after the audit line. */
    interface AlertSink {
        void alert(TimerEntry entry, TimerScheduler.Delivery delivery, boolean silentIfQuiet);
    }

    /** The sink for the 2-arg constructor: audit only, no presentation. */
    static final AlertSink NO_ALERT = (entry, delivery, silentIfQuiet) -> { };

    private final Consumer<Map<String, Object>> audit;
    private final Supplier<AgentMode> mode;
    private final AlertSink alert;

    TimerFireAudit(Consumer<Map<String, Object>> audit, Supplier<AgentMode> mode) {
        this(audit, mode, NO_ALERT);
    }

    TimerFireAudit(Consumer<Map<String, Object>> audit, Supplier<AgentMode> mode, AlertSink alert) {
        this.audit = Objects.requireNonNull(audit, "audit");
        this.mode = mode == null ? () -> AgentMode.FULL : mode;
        this.alert = alert == null ? NO_ALERT : alert;
    }

    @Override
    public void fire(TimerEntry entry, TimerScheduler.Delivery delivery, boolean overdue) {
        if (entry == null) {
            return;
        }
        AgentMode m;
        try {
            m = mode.get();
        } catch (RuntimeException e) {
            m = null;
        }
        Map<String, Object> line = deliveredLine(entry, delivery, overdue, m);
        audit.accept(line);
        try {
            alert.alert(entry, delivery, Boolean.TRUE.equals(line.get("silent_if_quiet")));
        } catch (RuntimeException e) {
            Map<String, Object> failed = new LinkedHashMap<>();
            failed.put("event", ALERT_FAILED_EVENT);
            failed.put("audit_class", "timer");
            failed.put("id", line.get("id"));
            failed.put("delivery", line.get("delivery"));
            failed.put("error", e.getClass().getSimpleName());
            audit.accept(failed);
        }
    }

    /** The {@code timer.delivered} line; pure so it is JVM-testable. */
    static Map<String, Object> deliveredLine(TimerEntry entry, TimerScheduler.Delivery delivery, boolean overdue,
            AgentMode mode) {
        AgentMode m = mode == null ? AgentMode.PAUSED : mode; // unknown mode: most restrictive
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", EVENT);
        line.put("audit_class", "timer");
        line.put("id", entry.id != null && AUDIT_ID.matcher(entry.id).matches() ? entry.id : "invalid");
        line.put("kind", entry.kind == null ? "unknown" : entry.kind.name());
        line.put("delivery", delivery == null ? "unknown" : delivery.name());
        line.put("overdue", overdue);
        line.put("mode", m.wireValue());
        String label = entry.label == null ? "" : entry.label;
        line.put("has_label", !label.isEmpty());
        line.put("label_len", label.length());
        line.put("silent_if_quiet", silentIfQuiet(delivery, m));
        return line;
    }

    /** Whether a fire is presented without the house voice (decision 20). */
    static boolean silentIfQuiet(TimerScheduler.Delivery delivery, AgentMode mode) {
        if (delivery != TimerScheduler.Delivery.RING) {
            return true; // RING_PLAIN / MISSED never speak; WAKE / REVERT are not spoken rings
        }
        return mode != AgentMode.FULL;
    }

    /** {@link AgentMode} to the scheduler's own {@link TimerScheduler.Mode}; null fails closed to PAUSED. */
    static TimerScheduler.Mode schedulerMode(AgentMode mode) {
        if (mode == null) {
            return TimerScheduler.Mode.PAUSED;
        }
        return switch (mode) {
            case FULL -> TimerScheduler.Mode.FULL;
            case QUIET -> TimerScheduler.Mode.QUIET;
            case PAUSED -> TimerScheduler.Mode.PAUSED;
        };
    }
}
