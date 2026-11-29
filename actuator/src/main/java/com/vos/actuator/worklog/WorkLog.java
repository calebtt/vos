package com.vos.actuator.worklog;

import com.vos.ipc.HighRiskRedactor;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The work log (decision 34, §3.7, #99). Each executed step becomes one plain line built only from
 * the action, the element label and the oracle diff, with no model call: "Opened Settings &gt;
 * Display", "Dark theme: off -&gt; on (checked)". Lines go to the chat thread and, as a live view,
 * to the persistent notification. They are spoken on every step while step narration is on (on by
 * default when a screen reader is active) and on demand ("what are you doing?").
 *
 * <p>Results name their check ("Bluetooth is off. I checked the setting."), a
 * {@link Verdict#SATISFIED} result says "it looks like…", and no line ever carries a confidence
 * number: {@link #stripConfidence} removes any that a caller passes in.
 *
 * <p>Everything stored or emitted first goes through {@link #redact}: strings released during the
 * task ({@link #release}) are replaced by {@link HighRiskRedactor}, OTP-like codes next to a code
 * label are caught even if nobody registered them, and labeled secrets ({@code password: ...}) are
 * masked. A typed value into a password-like field is never written at all.
 *
 * <p>The durable task record (goal, status, entries, thermal samples) is written to an optional
 * JSON file: a temp file in the same directory, fsynced, then moved with
 * {@link StandardCopyOption#ATOMIC_MOVE}, so a crash cannot leave a torn record. A save that fails
 * is audited ({@code worklog.save_failed}) and the in-memory record is kept.
 *
 * <p>Every public method is synchronized on this log. Sinks are called under that lock and must
 * not call back into the log.
 */
public final class WorkLog {
    public static final String SCHEMA = "vos.worklog/0";
    /** Finished tasks kept in the record; the oldest finished one is dropped past this. */
    public static final int MAX_TASKS = 64;

    public static final String AUDIT_STEP = "worklog.step";
    public static final String AUDIT_SAVE_FAILED = "worklog.save_failed";

    /** Placeholder for a labeled secret value. */
    public static final String MASK = "[hidden]";

    /** The task's status in its durable record. */
    public enum Status { RUNNING, COMPLETED, FAILED, CANCELLED_BY_OWNER, STOPPED_THERMAL }

    /** The oracle verdict on a step or result. */
    public enum Verdict {
        /** The oracle read the state back and it matches. */
        VERIFIED,
        /** The oracle's done condition holds, but only by a softer check: "it looks like…". */
        SATISFIED,
        /** The oracle read the state back and it does not match. */
        FAILED,
        /** No check could be made. */
        UNVERIFIED
    }

    /** What an agent step did. */
    public enum Action { OPEN, TAP, TOGGLE, SET, TYPE, SCROLL, BACK, HOME, WAIT }

    /** A line consumer: the chat thread, or the persistent notification's live view. */
    public interface LineSink {
        void line(String taskId, String line);
    }

    /** The audit callback. Fields hold only redacted text. */
    public interface Audit {
        void event(String name, Map<String, Object> fields);

        Audit NONE = (name, fields) -> { };
    }

    /** Wall and monotonic time, a seam for tests. */
    public interface Clock {
        long millis();

        long nanos();

        Clock SYSTEM = new Clock() {
            @Override
            public long millis() {
                return System.currentTimeMillis();
            }

            @Override
            public long nanos() {
                return System.nanoTime();
            }
        };
    }

    /**
     * One executed agent step. {@code path} names what was opened ({@code Settings}, {@code Display});
     * {@code element} is the label acted on; {@code before}/{@code after} is the oracle diff.
     */
    public record Step(int number, Action action, List<String> path, String element,
            String before, String after, String check, Verdict verdict) {
        public Step {
            Objects.requireNonNull(action, "action");
            path = path == null ? List.of() : List.copyOf(path);
            verdict = verdict == null ? Verdict.UNVERIFIED : verdict;
        }

        public static Step open(int number, String check, Verdict verdict, String... path) {
            return new Step(number, Action.OPEN, List.of(path), path.length == 0 ? null : path[path.length - 1],
                    null, null, check, verdict);
        }

        public static Step change(int number, Action action, String element, String before, String after,
                String check, Verdict verdict) {
            return new Step(number, action, List.of(), element, before, after, check, verdict);
        }

        public static Step tap(int number, String element, String check, Verdict verdict) {
            return new Step(number, Action.TAP, List.of(), element, null, null, check, verdict);
        }
    }

    /** One thermal reading attached to the task record (M3-THERM-01). */
    public record ThermalSample(int step, float headroom, String status, long atMs) { }

    /** A read-only view of one task record. */
    public record TaskView(String taskId, String parentTaskId, String goal, Status status, int lastStep,
            String endReason, List<WorkLogEntry> entries, List<ThermalSample> thermal) { }

    private static final class Task {
        final String taskId;
        final String parentTaskId;
        final String goal;
        Status status = Status.RUNNING;
        int lastStep;
        String endReason;
        String phase; // transient: "paused", "waiting for the screen to settle"
        final List<WorkLogEntry> entries = new ArrayList<>();
        final List<ThermalSample> thermal = new ArrayList<>();

        Task(String taskId, String parentTaskId, String goal) {
            this.taskId = taskId;
            this.parentTaskId = parentTaskId;
            this.goal = goal;
        }

        TaskView view() {
            return new TaskView(taskId, parentTaskId, goal, status, lastStep, endReason,
                    List.copyOf(entries), List.copyOf(thermal));
        }
    }

    // --- Redaction ----------------------------------------------------------------------------

    private static final Pattern CODE_LABEL = Pattern.compile(
            "(?i)\\b(?:code|otp|pin|passcode|token|password|verification|2fa)\\b");
    private static final Pattern LABELED_SECRET = Pattern.compile(
            "(?i)\\b(password|passcode|passphrase|pin|token|secret|api[ _-]?key|otp|code)"
                    + "(\\s*[:=]\\s*|\\s+is\\s+)([^\\s,;)]+)");
    /** Values after a secret-ish label that are state words or placeholders, not secrets. */
    private static final Pattern BENIGN_VALUE = Pattern.compile(
            "(?i)a|an|the|on|off|true|false|enabled|disabled|set|unset|required|hidden|->");
    private static final Pattern SECRET_FIELD = Pattern.compile(
            "(?i)password|passcode|passphrase|\\bpin\\b|secret|token|\\bcvv\\b|security code|one[- ]time");

    /**
     * Confidence numbers in any form a model or classifier may produce: "(confidence 0.93)",
     * "confidence: 87%", "93% confident", "p=0.81", "score 0.7", "with 0.9 certainty".
     */
    private static final Pattern[] CONFIDENCE = {
        Pattern.compile("(?i)[\\[(]?\\s*\\b(?:confidence|conf|certainty|probability|likelihood)"
                + "\\b\\s*(?:of|is|was|=|:)?\\s*~?\\d+(?:[.,]\\d+)?\\s*%?\\s*[\\])]?"),
        Pattern.compile("(?i)[\\[(]?\\s*\\b(?:score|p)\\s*[=:]\\s*~?\\d+(?:[.,]\\d+)?\\s*%?\\s*[\\])]?"),
        Pattern.compile("(?i)[\\[(]?\\s*(?:with\\s+)?~?\\d+(?:[.,]\\d+)?\\s*%?\\s*"
                + "(?:confident|confidence|certain|certainty|sure|probability)\\b\\s*[\\])]?"),
    };

    // --- State --------------------------------------------------------------------------------

    private final Clock clock;
    private final Audit audit;
    private final LineSink chat;
    private final LineSink notification;
    private final Consumer<String> voice;
    private final File file;
    private boolean narration;
    private final List<HighRiskRedactor.Released> released = new ArrayList<>();
    private final LinkedHashMap<String, Task> tasks = new LinkedHashMap<>();
    private String currentTaskId;

    private WorkLog(Builder b) {
        this.clock = b.clock;
        this.audit = b.audit;
        this.chat = b.chat;
        this.notification = b.notification;
        this.voice = b.voice;
        this.file = b.file;
        this.narration = b.narration != null ? b.narration : b.screenReaderActive;
    }

    public static Builder builder() {
        return new Builder();
    }

    /** Builds a work log. Every seam is optional. */
    public static final class Builder {
        private Clock clock = Clock.SYSTEM;
        private Audit audit = Audit.NONE;
        private LineSink chat = (t, l) -> { };
        private LineSink notification = (t, l) -> { };
        private Consumer<String> voice = s -> { };
        private File file;
        private boolean screenReaderActive;
        private Boolean narration;

        public Builder clock(Clock c) {
            clock = Objects.requireNonNull(c);
            return this;
        }

        public Builder audit(Audit a) {
            audit = Objects.requireNonNull(a);
            return this;
        }

        public Builder chat(LineSink s) {
            chat = Objects.requireNonNull(s);
            return this;
        }

        public Builder notification(LineSink s) {
            notification = Objects.requireNonNull(s);
            return this;
        }

        /** Speech out: step narration and one-time announcements. */
        public Builder voice(Consumer<String> v) {
            voice = Objects.requireNonNull(v);
            return this;
        }

        /** Durable task record file; null keeps the record in memory only. */
        public Builder file(File f) {
            file = f;
            return this;
        }

        /** Step narration defaults to on when a screen reader is active. */
        public Builder screenReaderActive(boolean on) {
            screenReaderActive = on;
            return this;
        }

        /** The owner's explicit step-narration setting (P16), overriding the screen-reader default. */
        public Builder narration(boolean on) {
            narration = on;
            return this;
        }

        public WorkLog build() {
            return new WorkLog(this);
        }

        /** Builds and loads the durable record from {@link #file(File)} if it exists. */
        public WorkLog buildAndLoad() throws IOException {
            WorkLog log = new WorkLog(this);
            log.load();
            return log;
        }
    }

    // --- Redaction API ------------------------------------------------------------------------

    /** Registers a high-risk string released during a task (decision 32), redacted everywhere from now. */
    public synchronized void release(String text, String sourceApp) {
        if (text != null && !HighRiskRedactor.normalize(text).isEmpty()) {
            released.add(new HighRiskRedactor.Released(text, sourceApp));
        }
    }

    /** Registers every OTP-like code in untrusted text from a high-risk app. */
    public synchronized void releaseFrom(String untrusted, String sourceApp) {
        released.addAll(HighRiskRedactor.extractOtpCodes(untrusted, sourceApp));
    }

    /** Redacts released strings, labeled codes and secrets, and confidence numbers. Null stays null. */
    public synchronized String redact(String s) {
        if (s == null) {
            return null;
        }
        String out = HighRiskRedactor.redact(s, released).text();
        if (CODE_LABEL.matcher(out).find()) {
            out = HighRiskRedactor.redact(out, HighRiskRedactor.extractOtpCodes(out, "")).text();
        }
        Matcher m = LABELED_SECRET.matcher(out);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String value = m.group(3);
            boolean already = value.startsWith("[") || BENIGN_VALUE.matcher(value).matches();
            m.appendReplacement(sb, Matcher.quoteReplacement(
                    m.group(1) + m.group(2) + (already ? value : MASK)));
        }
        m.appendTail(sb);
        return stripConfidence(sb.toString());
    }

    /** Removes any confidence number from a line. VOS never reports one (decision 34). */
    public static String stripConfidence(String s) {
        if (s == null) {
            return null;
        }
        String out = s;
        for (Pattern p : CONFIDENCE) {
            out = p.matcher(out).replaceAll("");
        }
        if (out.equals(s)) {
            return s;
        }
        return out.replaceAll("\\s{2,}", " ")
                .replaceAll("\\s+([.,;:!?])", "$1")
                .replaceAll("[,;:]+(?=[.!?]|$)", "")
                .trim();
    }

    // --- Line building (pure, no model call) --------------------------------------------------

    /** The one plain work-log line for an executed step, built from action, element and oracle diff. */
    public static String stepLine(Step s) {
        String label = s.element() == null || s.element().isBlank() ? "the screen" : s.element();
        String line;
        if (s.action() == Action.TYPE) {
            if (SECRET_FIELD.matcher(label).find() || s.after() == null) {
                line = "Typed into " + label + (s.after() == null ? "" : " (hidden)");
            } else {
                line = "Typed \"" + s.after() + "\" into " + label;
            }
        } else if (s.before() != null && s.after() != null) {
            line = label + ": " + s.before() + " -> " + s.after();
        } else {
            switch (s.action()) {
                case OPEN:
                    line = "Opened " + (s.path().isEmpty() ? label : String.join(" > ", s.path()));
                    break;
                case TAP:
                    line = "Tapped " + label;
                    break;
                case TOGGLE:
                    line = "Switched " + label + (s.after() == null ? "" : " " + s.after());
                    break;
                case SET:
                    line = "Set " + label + (s.after() == null ? "" : " to " + s.after());
                    break;
                case SCROLL:
                    line = "Scrolled " + label;
                    break;
                case BACK:
                    line = "Went back";
                    break;
                case HOME:
                    line = "Went to the home screen";
                    break;
                case WAIT:
                default:
                    line = "Waited for the screen to settle";
                    break;
            }
        }
        return line + verdictSuffix(s.verdict(), s.check());
    }

    private static String verdictSuffix(Verdict v, String check) {
        if (check == null || check.isBlank()) {
            return "";
        }
        switch (v) {
            case VERIFIED:
                return " (checked)";
            case SATISFIED:
                return " (it looks like it worked)";
            case FAILED:
                return " (check failed: " + check + ")";
            default:
                return "";
        }
    }

    /**
     * A spoken or shown result that names its check: "Bluetooth is off. I checked the setting.";
     * a SATISFIED result says "It looks like Bluetooth is off. I checked the setting.".
     */
    public static String resultLine(String statement, String check, Verdict verdict) {
        String st = trimPeriod(stripConfidence(statement == null ? "" : statement));
        String checked = check == null || check.isBlank() ? "" : " I checked " + trimPeriod(check) + ".";
        String out;
        switch (verdict == null ? Verdict.UNVERIFIED : verdict) {
            case VERIFIED:
                out = st + "." + checked;
                break;
            case SATISFIED:
                out = "It looks like " + st + "." + checked;
                break;
            case FAILED:
                out = "I couldn't confirm that " + st + "." + checked;
                break;
            default:
                out = st + ". I couldn't check it.";
                break;
        }
        return stripConfidence(out);
    }

    private static String trimPeriod(String s) {
        String t = s.trim();
        while (t.endsWith(".")) {
            t = t.substring(0, t.length() - 1).trim();
        }
        return t;
    }

    // --- Recording ----------------------------------------------------------------------------

    public synchronized boolean isNarrationOn() {
        return narration;
    }

    /** The owner's step-narration setting (P16). */
    public synchronized void setNarration(boolean on) {
        narration = on;
    }

    /** Opens a task record. A non-null {@code parentTaskId} links it to a cancelled task. */
    public synchronized void startTask(String taskId, String goal, String parentTaskId) {
        Objects.requireNonNull(taskId, "taskId");
        if (tasks.containsKey(taskId)) {
            throw new IllegalStateException("task already exists: " + taskId);
        }
        Task t = new Task(taskId, parentTaskId, redact(goal == null ? "" : goal));
        tasks.put(taskId, t);
        currentTaskId = taskId;
        if (parentTaskId != null) {
            add(t, WorkLogEntry.Kind.CONTINUED_FROM, parentTaskId, 0,
                    "Continuing from the task you took over", null, null, null, true, false);
        }
        trim();
        save();
    }

    /**
     * Records one executed agent step and emits its line. Returns the line, or null when the task is
     * not running (a cancelled or stopped task takes no more agent steps).
     */
    public synchronized String agentStep(String taskId, Step step) {
        Task t = tasks.get(taskId);
        if (t == null || t.status != Status.RUNNING) {
            return null;
        }
        int n = step.number() > 0 ? step.number() : t.lastStep + 1;
        String line = redact(stepLine(step));
        t.lastStep = Math.max(t.lastStep, n);
        add(t, WorkLogEntry.Kind.AGENT_STEP, null, n, line, step.action().name(),
                redact(step.element()), redact(step.check()), narration, false);
        Map<String, Object> f = fields(t);
        f.put("step", n);
        f.put("line", line);
        f.put("action", step.action().name());
        f.put("verdict", step.verdict().name());
        audit.event(AUDIT_STEP, f);
        save();
        return line;
    }

    /** Records an action the owner took by hand ({@code owner_step}). Never spoken. */
    public synchronized String ownerStep(String taskId, String description) {
        Task t = tasks.get(taskId);
        if (t == null) {
            return null;
        }
        String line = redact("You: " + (description == null || description.isBlank() ? "touched the screen" : description));
        add(t, WorkLogEntry.Kind.OWNER_STEP, null, 0, line, null, null, null, false, false);
        save();
        return line;
    }

    /** A plain status line in the thread and notification (and narration, when on). */
    public synchronized String statusNote(String taskId, String text) {
        Task t = tasks.get(taskId);
        if (t == null) {
            return null;
        }
        String line = redact(text);
        add(t, WorkLogEntry.Kind.STATUS_NOTE, null, 0, line, null, null, null, narration, false);
        save();
        return line;
    }

    /** A status line that is always spoken once, whatever the narration setting (the plan summary). */
    public synchronized String announce(String taskId, String text) {
        Task t = tasks.get(taskId);
        if (t == null) {
            return null;
        }
        String line = redact(text);
        add(t, WorkLogEntry.Kind.STATUS_NOTE, null, 0, line, null, null, null, false, true);
        save();
        return line;
    }

    /** A thermal notice, spoken once when {@code speak}. */
    public synchronized String thermalNotice(String taskId, String text, boolean speak) {
        Task t = tasks.get(taskId);
        if (t == null) {
            return null;
        }
        String line = redact(text);
        add(t, WorkLogEntry.Kind.THERMAL_NOTICE, null, t.lastStep, line, null, null, null, false, speak);
        save();
        return line;
    }

    /** Attaches a thermal reading to the task record. */
    public synchronized void recordThermal(String taskId, int step, float headroom, String status) {
        Task t = tasks.get(taskId);
        if (t != null) {
            t.thermal.add(new ThermalSample(step, headroom, status, clock.millis()));
            save();
        }
    }

    /**
     * Closes the task as {@link Status#CANCELLED_BY_OWNER}: "Stopped: you took over at step N",
     * spoken once. Returns the line, or null when the task was not running.
     */
    public synchronized String cancelledByOwner(String taskId, int atStep) {
        Task t = tasks.get(taskId);
        if (t == null || t.status != Status.RUNNING) {
            return null;
        }
        String line = "Stopped: you took over at step " + atStep;
        t.status = Status.CANCELLED_BY_OWNER;
        t.endReason = line;
        t.phase = null;
        add(t, WorkLogEntry.Kind.CANCELLED_BY_OWNER, null, atStep, line, null, null, null, false, true);
        save();
        return line;
    }

    /** Closes the task as done; the result names its check. Returns the result line. */
    public synchronized String complete(String taskId, String statement, String check, Verdict verdict) {
        Task t = tasks.get(taskId);
        if (t == null || t.status != Status.RUNNING) {
            return null;
        }
        String line = redact(resultLine(statement, check, verdict));
        t.status = verdict == Verdict.FAILED ? Status.FAILED : Status.COMPLETED;
        t.endReason = line;
        t.phase = null;
        add(t, verdict == Verdict.FAILED ? WorkLogEntry.Kind.FAILED : WorkLogEntry.Kind.COMPLETED,
                null, t.lastStep, line, null, null, redact(check), false, true);
        save();
        return line;
    }

    /** Closes the task as failed with a plain reason. */
    public synchronized String fail(String taskId, String reason) {
        Task t = tasks.get(taskId);
        if (t == null || t.status != Status.RUNNING) {
            return null;
        }
        String line = redact("I couldn't finish: " + trimPeriod(reason == null ? "something went wrong" : reason) + ".");
        t.status = Status.FAILED;
        t.endReason = line;
        t.phase = null;
        add(t, WorkLogEntry.Kind.FAILED, null, t.lastStep, line, null, null, null, false, true);
        save();
        return line;
    }

    /** Stops the task honestly for heat ({@link Status#STOPPED_THERMAL}), keeping its record. */
    public synchronized String stopThermal(String taskId, String reason) {
        Task t = tasks.get(taskId);
        if (t == null || t.status != Status.RUNNING) {
            return null;
        }
        String line = redact(reason);
        t.status = Status.STOPPED_THERMAL;
        t.endReason = line;
        t.phase = null;
        add(t, WorkLogEntry.Kind.THERMAL_NOTICE, null, t.lastStep, line, null, null, null, false, true);
        save();
        return line;
    }

    /** Sets or clears a transient phase ("paused for a moment"), used by "what are you doing?". */
    synchronized void setPhase(String taskId, String phase) {
        Task t = tasks.get(taskId);
        if (t != null) {
            t.phase = phase;
        }
    }

    private void add(Task t, WorkLogEntry.Kind kind, String parent, int step, String line, String action,
            String element, String check, boolean narrate, boolean speak) {
        WorkLogEntry e = new WorkLogEntry(kind, t.taskId, parent, step, line, action, element, check, clock.millis());
        t.entries.add(e);
        chat.line(t.taskId, line);
        notification.line(t.taskId, line);
        if (narrate || speak) {
            voice.accept(line);
        }
    }

    private static Map<String, Object> fields(Task t) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("taskId", t.taskId);
        if (t.parentTaskId != null) {
            f.put("parentTaskId", t.parentTaskId);
        }
        return f;
    }

    // --- Queries ------------------------------------------------------------------------------

    public synchronized TaskView task(String taskId) {
        Task t = tasks.get(taskId);
        return t == null ? null : t.view();
    }

    public synchronized String currentTaskId() {
        return currentTaskId;
    }

    public synchronized List<TaskView> tasks() {
        List<TaskView> out = new ArrayList<>();
        for (Task t : tasks.values()) {
            out.add(t.view());
        }
        return Collections.unmodifiableList(out);
    }

    /** "What are you doing?": the current task and step, in plain words. */
    public synchronized String whatAreYouDoing() {
        Task t = currentTaskId == null ? null : tasks.get(currentTaskId);
        if (t == null) {
            return "Nothing right now.";
        }
        if (t.status == Status.RUNNING) {
            WorkLogEntry last = lastOf(t, WorkLogEntry.Kind.AGENT_STEP, 0);
            StringBuilder b = new StringBuilder("I'm working on: ").append(trimPeriod(t.goal)).append('.');
            if (t.phase != null) {
                b.append(" Right now I'm ").append(t.phase).append('.');
            }
            if (last != null) {
                b.append(" Step ").append(last.step()).append(": ").append(trimPeriod(last.text())).append('.');
            } else if (t.phase == null) {
                b.append(" I'm just starting.");
            }
            return b.toString();
        }
        return "Nothing right now. The last task, " + trimPeriod(t.goal) + ", " + endedPhrase(t) + ".";
    }

    private static String endedPhrase(Task t) {
        switch (t.status) {
            case COMPLETED:
                return "is done";
            case CANCELLED_BY_OWNER:
                WorkLogEntry c = lastOf(t, WorkLogEntry.Kind.CANCELLED_BY_OWNER, 0);
                return c == null ? "stopped when you took over" : "stopped when you took over at step " + c.step();
            case STOPPED_THERMAL:
                return "stopped because the phone got too hot";
            case FAILED:
            default:
                return "didn't finish";
        }
    }

    /** "Why did you do that?" about the last agent step, answered from the durable task record. */
    public synchronized String whyDidYouDoThat() {
        return whyDidYouDoThat(0);
    }

    /** "Why did you do that?" about agent step {@code step} (0 = the last one), from the task record. */
    public synchronized String whyDidYouDoThat(int step) {
        List<Task> order = new ArrayList<>(tasks.values());
        Collections.reverse(order);
        for (Task t : order) {
            WorkLogEntry e = lastOf(t, WorkLogEntry.Kind.AGENT_STEP, step);
            if (e == null) {
                continue;
            }
            StringBuilder b = new StringBuilder("You asked me to ").append(trimPeriod(t.goal)).append('.');
            b.append(" At step ").append(e.step()).append(" I did this: ").append(trimPeriod(e.text()));
            if (e.element() != null && !e.text().contains(e.element())) {
                b.append(", on ").append(e.element());
            }
            b.append('.');
            if (e.check() != null) {
                b.append(" Then I checked ").append(trimPeriod(e.check())).append('.');
            }
            return b.toString();
        }
        return "I haven't done anything I can explain yet.";
    }

    private static WorkLogEntry lastOf(Task t, WorkLogEntry.Kind kind, int step) {
        for (int i = t.entries.size() - 1; i >= 0; i--) {
            WorkLogEntry e = t.entries.get(i);
            if (e.kind() == kind && (step <= 0 || e.step() == step)) {
                return e;
            }
        }
        return null;
    }

    // --- Persistence --------------------------------------------------------------------------

    private void trim() {
        while (tasks.size() > MAX_TASKS) {
            String drop = null;
            for (Task t : tasks.values()) {
                if (t.status != Status.RUNNING && !t.taskId.equals(currentTaskId)) {
                    drop = t.taskId;
                    break;
                }
            }
            if (drop == null) {
                return;
            }
            tasks.remove(drop);
        }
    }

    private void save() {
        if (file == null) {
            return;
        }
        File parent = file.getParentFile();
        File tmp = new File(parent, file.getName() + ".tmp");
        try {
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                throw new IOException("cannot create " + parent);
            }
            byte[] bytes = toJson().toString().getBytes(StandardCharsets.UTF_8);
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(bytes);
                out.getFD().sync();
            }
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | JSONException | RuntimeException e) {
            tmp.delete();
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("error", e.getClass().getSimpleName());
            audit.event(AUDIT_SAVE_FAILED, f);
        }
    }

    private JSONObject toJson() throws JSONException {
        JSONObject root = new JSONObject();
        root.put("schema", SCHEMA);
        if (currentTaskId != null) {
            root.put("current", currentTaskId);
        }
        JSONArray arr = new JSONArray();
        for (Task t : tasks.values()) {
            JSONObject o = new JSONObject();
            o.put("taskId", t.taskId);
            if (t.parentTaskId != null) {
                o.put("parentTaskId", t.parentTaskId);
            }
            o.put("goal", t.goal);
            o.put("status", t.status.name());
            o.put("lastStep", t.lastStep);
            if (t.endReason != null) {
                o.put("endReason", t.endReason);
            }
            JSONArray es = new JSONArray();
            for (WorkLogEntry e : t.entries) {
                es.put(e.toJson());
            }
            o.put("entries", es);
            JSONArray th = new JSONArray();
            for (ThermalSample s : t.thermal) {
                JSONObject so = new JSONObject();
                so.put("step", s.step());
                so.put("headroom", Float.isFinite(s.headroom()) ? (double) s.headroom() : JSONObject.NULL);
                so.put("status", s.status());
                so.put("atMs", s.atMs());
                th.put(so);
            }
            o.put("thermal", th);
            arr.put(o);
        }
        root.put("tasks", arr);
        return root;
    }

    private void load() throws IOException {
        if (file == null || !file.exists()) {
            return;
        }
        String text = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
        try {
            JSONObject root = new JSONObject(text);
            if (!SCHEMA.equals(root.optString("schema"))) {
                throw new IOException("work log has an unknown schema");
            }
            JSONArray arr = root.getJSONArray("tasks");
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                Task t = new Task(o.getString("taskId"), WorkLogEntry.optNull(o, "parentTaskId"), o.optString("goal", ""));
                t.status = Status.valueOf(o.getString("status"));
                t.lastStep = o.optInt("lastStep", 0);
                t.endReason = WorkLogEntry.optNull(o, "endReason");
                JSONArray es = o.getJSONArray("entries");
                for (int k = 0; k < es.length(); k++) {
                    t.entries.add(WorkLogEntry.fromJson(es.getJSONObject(k)));
                }
                JSONArray th = o.optJSONArray("thermal");
                for (int k = 0; th != null && k < th.length(); k++) {
                    JSONObject so = th.getJSONObject(k);
                    float h = so.isNull("headroom") ? Float.NaN : (float) so.getDouble("headroom");
                    t.thermal.add(new ThermalSample(so.optInt("step"), h, so.optString("status"), so.optLong("atMs")));
                }
                tasks.put(t.taskId, t);
            }
            currentTaskId = WorkLogEntry.optNull(root, "current");
        } catch (JSONException | IllegalArgumentException e) {
            tasks.clear();
            throw new IOException("work log unreadable", e);
        }
    }

    @Override
    public String toString() {
        return String.format(Locale.ROOT, "WorkLog[%d tasks]", tasks.size());
    }
}
