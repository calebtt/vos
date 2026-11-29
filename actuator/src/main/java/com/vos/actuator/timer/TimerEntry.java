package com.vos.actuator.timer;

import java.util.regex.Pattern;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * One scheduled item held by the actuator's {@link TimerScheduler} (Shell Contract row 23, #57). Immutable;
 * the scheduler replaces an entry to change it. Times are wall-clock milliseconds, because a trigger must
 * survive a reboot and the monotonic clock restarts at boot.
 *
 * <p>The {@link #label} is the owner's words ("pasta") and is never written to the audit; {@link #goalId}
 * and {@link #tag} are short identifiers checked against {@link #ID_CHARS}, so they may be.
 */
public final class TimerEntry {
    /** What the entry is, which decides how it fires in each agent mode (decision 20). */
    public enum Kind {
        /** A countdown the owner set ("a 10 minute timer"): rings, snoozes, cancels. Rings plain in Quiet/Paused. */
        OWNER_TIMER,
        /** A wall-clock alarm the owner set ("alarm at 6:30"): rings, snoozes, cancels. Rings plain in Quiet/Paused. */
        OWNER_ALARM,
        /** {@code timer.internal} wake_role or deadline: held in Paused, fired once at resume if overdue. */
        INTERNAL_WAKEUP,
        /** {@code timer.internal} revert_change (keep-awake, brightness boost, DND for an hour): fires in every mode. */
        AUTO_REVERT;

        /** Owner-facing kinds ring and may be snoozed; the agent's own kinds never ring. */
        public boolean owner() {
            return this == OWNER_TIMER || this == OWNER_ALARM;
        }
    }

    /** Where the entry is in its life. A fired internal or revert entry is removed, not kept in a state. */
    public enum State {
        /** Armed in the {@link AlarmScheduler}, waiting for its trigger. */
        SCHEDULED,
        /** An owner timer or alarm that has rung and waits for snooze or cancel (dismiss). */
        RINGING,
        /** An internal wakeup that came due while Paused; it fires once at resume. */
        HELD
    }

    /** The characters an id, goal id or tag may use; anything else is refused, so audit lines stay clean. */
    static final Pattern ID_CHARS = Pattern.compile("[A-Za-z0-9_.:-]{1,64}");
    /** The longest label kept; longer labels are cut, control characters removed. */
    public static final int MAX_LABEL = 64;

    public final String id;
    public final Kind kind;
    public final State state;
    /** The owner's name for it, or "" (owner kinds only). Never audited. */
    public final String label;
    /** When it fires next (wall clock, ms). */
    public final long triggerAtWallMs;
    /** When it was set (wall clock, ms). */
    public final long createdWallMs;
    /** The countdown length for an owner timer, else 0. */
    public final long durationMs;
    /** How many times it was snoozed. */
    public final int snoozes;
    /** The goal an internal or revert entry belongs to, or null. */
    public final String goalId;
    /** INTERNAL_WAKEUP: {@code wake_role} or {@code deadline}; AUTO_REVERT: the pre-registered revert key; else null. */
    public final String tag;

    TimerEntry(String id, Kind kind, State state, String label, long triggerAtWallMs, long createdWallMs,
            long durationMs, int snoozes, String goalId, String tag) {
        this.id = id;
        this.kind = kind;
        this.state = state;
        this.label = label == null ? "" : label;
        this.triggerAtWallMs = triggerAtWallMs;
        this.createdWallMs = createdWallMs;
        this.durationMs = durationMs;
        this.snoozes = snoozes;
        this.goalId = goalId;
        this.tag = tag;
    }

    TimerEntry withState(State s) {
        return new TimerEntry(id, kind, s, label, triggerAtWallMs, createdWallMs, durationMs, snoozes, goalId, tag);
    }

    TimerEntry snoozedUntil(long wallMs) {
        return new TimerEntry(id, kind, State.SCHEDULED, label, wallMs, createdWallMs, durationMs, snoozes + 1,
                goalId, tag);
    }

    /** Whether {@code s} is an acceptable id, goal id or tag. */
    static boolean validIdent(String s) {
        return s != null && ID_CHARS.matcher(s).matches();
    }

    /** {@code raw} with control characters removed and cut to {@link #MAX_LABEL}; null becomes "". */
    static String cleanLabel(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder b = new StringBuilder();
        raw.codePoints().filter(c -> !Character.isISOControl(c)).forEach(b::appendCodePoint);
        String s = b.toString().trim();
        return s.length() > MAX_LABEL ? s.substring(0, MAX_LABEL) : s;
    }

    JSONObject toJson() throws JSONException {
        JSONObject o = new JSONObject();
        o.put("id", id);
        o.put("kind", kind.name());
        o.put("state", state.name());
        o.put("label", label);
        o.put("at", triggerAtWallMs);
        o.put("created", createdWallMs);
        o.put("duration", durationMs);
        o.put("snoozes", snoozes);
        if (goalId != null) {
            o.put("goal", goalId);
        }
        if (tag != null) {
            o.put("tag", tag);
        }
        return o;
    }

    /** Parses one stored entry, or returns null if any field is missing or out of range (dropped, audited). */
    static TimerEntry fromJson(JSONObject o) {
        try {
            String id = o.getString("id");
            Kind kind = Kind.valueOf(o.getString("kind"));
            State state = State.valueOf(o.getString("state"));
            String label = o.optString("label", "");
            long at = o.getLong("at");
            long created = o.getLong("created");
            long duration = o.getLong("duration");
            int snoozes = o.getInt("snoozes");
            String goal = o.has("goal") ? o.getString("goal") : null;
            String tag = o.has("tag") ? o.getString("tag") : null;
            if (!validIdent(id) || at <= 0 || created <= 0 || duration < 0 || snoozes < 0
                    || (goal != null && !validIdent(goal)) || (tag != null && !validIdent(tag))
                    || !cleanLabel(label).equals(label)) {
                return null;
            }
            if (state == State.RINGING && !kind.owner()) {
                return null;
            }
            if (state == State.HELD && kind != Kind.INTERNAL_WAKEUP) {
                return null;
            }
            if (kind == Kind.INTERNAL_WAKEUP && !TimerScheduler.INTERNAL_ACTIONS.contains(tag)) {
                return null;
            }
            if (kind == Kind.AUTO_REVERT && tag == null) {
                return null;
            }
            return new TimerEntry(id, kind, state, label, at, created, duration, snoozes, goal, tag);
        } catch (JSONException | IllegalArgumentException e) {
            return null;
        }
    }

    @Override
    public String toString() {
        // No label: toString can end up in a log line.
        return "TimerEntry{" + id + " " + kind + " " + state + " at=" + triggerAtWallMs + "}";
    }
}
