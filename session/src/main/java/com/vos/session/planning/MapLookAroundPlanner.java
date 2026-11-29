package com.vos.session.planning;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Autonomous live-map look-around planner for {@code M3-MAP-01} (#173) and {@code M3-MAP-02}
 * (#174).
 *
 * <p>Implements human-like, multi-step map exploration with a bounded scratchpad:
 * <ul>
 *   <li>Decides autonomously to {@link Action#PAN}, {@link Action#ZOOM_IN}, or
 *       {@link Action#REORIENT} when the target pin/road/entrance is off-viewport or obscured —
 *       the driver must never have to say "scroll"/"pan"/"look around".</li>
 *   <li>Requires an explicit step oracle (viewport moved, zoom changed, new labels visible, or
 *       frame meaningfully changed) after each explore action; stalled pans/reorients trigger
 *       {@link Action#REORIENT} in the opposite direction (including {@code AHEAD <-> BACK}),
 *       while a stalled zoom holds on target instead of wandering away.</li>
 *   <li>Holds reroute confirmation via {@link Action#AWAIT_REROUTE_ORACLE} (without moving the
 *       map or consuming exploration step budget) until the reroute oracle is verified.</li>
 *   <li>Refuses static single-screenshot answers when the target is off-viewport and refuses
 *       asking the driver to manipulate the map (both are hard {@code M3-MAP-01/02} failures).</li>
 * </ul>
 *
 * <p>Emits token-only {@value #EVENT_STEP} audit records (never raw addresses, street names, or
 * owner queries).
 */
public final class MapLookAroundPlanner {
    public static final String EVENT_STEP = "map.lookaround";
    public static final int DEFAULT_MAX_STEPS = 6;

    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.:\\-]{0,95}");

    public enum Direction {
        NONE,
        NORTH,
        SOUTH,
        EAST,
        WEST,
        AHEAD,
        BACK,
        LEFT,
        RIGHT;

        public String token() {
            return name().toLowerCase(Locale.ROOT);
        }

        public Direction opposite() {
            return switch (this) {
                case NORTH -> SOUTH;
                case SOUTH -> NORTH;
                case EAST -> WEST;
                case WEST -> EAST;
                case AHEAD -> BACK;
                case BACK -> AHEAD;
                case LEFT -> RIGHT;
                case RIGHT -> LEFT;
                case NONE -> NONE;
            };
        }
    }

    public enum Action {
        PAN,
        ZOOM_IN,
        REORIENT,
        AWAIT_REROUTE_ORACLE,
        ANSWER,
        CONFIRM_REROUTE,
        HONEST_STOP;

        public String token() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    public enum GateFailure {
        NONE,
        STATIC_ANSWER_OFF_VIEWPORT,
        ASKED_DRIVER_TO_PAN,
        REROUTE_WITHOUT_ORACLE,
        EXCEEDED_STEP_BUDGET;

        public String token() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /** Structured observation of the current map viewport (zero raw PII). */
    public record MapFrame(
            int stepIndex,
            boolean targetVisibleInViewport,
            boolean detailSufficient,
            boolean pinObscuredOrWrongSide,
            Direction suggestedDirection,
            boolean prevActionOraclePassed,
            boolean rerouteRequested,
            boolean rerouteOracleVerified) {
        public MapFrame {
            if (stepIndex < 0) {
                throw new IllegalArgumentException("stepIndex must be >= 0");
            }
            Objects.requireNonNull(suggestedDirection, "suggestedDirection");
        }
    }

    /** One scratchpad note recorded during exploration (structured tokens only). */
    public record ScratchpadEntry(
            int stepIndex,
            Action action,
            Direction direction,
            boolean oraclePassed,
            String noteToken) {
        public ScratchpadEntry {
            Objects.requireNonNull(action, "action");
            Objects.requireNonNull(direction, "direction");
            requireToken("noteToken", noteToken);
        }
    }

    public record PlanStep(
            Action action,
            Direction direction,
            boolean autonomousExplore,
            boolean readyToSpeak,
            String reasonToken) {
        public PlanStep {
            Objects.requireNonNull(action, "action");
            Objects.requireNonNull(direction, "direction");
            requireToken("reasonToken", reasonToken);
        }
    }

    private final String taskId;
    private final int maxSteps;
    private final Consumer<Map<String, Object>> audit;
    private final List<ScratchpadEntry> scratchpad = new ArrayList<>();
    private int exploreStepsTaken;
    private Action lastExploreAction = Action.HONEST_STOP;
    private Direction lastExploreDirection = Direction.NONE;

    public MapLookAroundPlanner(String taskId, int maxSteps, Consumer<Map<String, Object>> audit) {
        requireToken("taskId", taskId);
        if (maxSteps <= 0) {
            throw new IllegalArgumentException("maxSteps must be > 0");
        }
        this.taskId = taskId;
        this.maxSteps = maxSteps;
        this.audit = Objects.requireNonNull(audit, "audit");
    }

    public MapLookAroundPlanner(String taskId, Consumer<Map<String, Object>> audit) {
        this(taskId, DEFAULT_MAX_STEPS, audit);
    }

    /**
     * Decides the next autonomous look-around action from the current viewport observation and
     * records a structured scratchpad entry.
     */
    public PlanStep nextStep(MapFrame frame) {
        Objects.requireNonNull(frame, "frame");
        PlanStep step;

        synchronized (this) {
            if (frame.rerouteRequested() && frame.rerouteOracleVerified()) {
                step = new PlanStep(
                        Action.CONFIRM_REROUTE, Direction.NONE, false, true, "reroute_oracle_verified");
                scratchpad.add(new ScratchpadEntry(
                        frame.stepIndex(), step.action(), step.direction(), true, step.reasonToken()));
            } else if (frame.targetVisibleInViewport()
                    && frame.detailSufficient()
                    && !frame.pinObscuredOrWrongSide()) {
                if (frame.rerouteRequested()) {
                    // Target is visible and ready; hold confirmation without moving the map or
                    // burning explore step budget until the reroute oracle arrives. Clear
                    // lastExploreAction so leaving the hold never reverses an older pan.
                    lastExploreAction = Action.AWAIT_REROUTE_ORACLE;
                    step = new PlanStep(
                            Action.AWAIT_REROUTE_ORACLE, Direction.NONE, false, false,
                            "await_reroute_oracle");
                    scratchpad.add(new ScratchpadEntry(
                            frame.stepIndex(), step.action(), step.direction(),
                            frame.prevActionOraclePassed(), step.reasonToken()));
                } else {
                    step = new PlanStep(
                            Action.ANSWER, Direction.NONE, false, true, "target_observed_with_detail");
                    scratchpad.add(new ScratchpadEntry(
                            frame.stepIndex(), step.action(), step.direction(), true, step.reasonToken()));
                }
            } else if (exploreStepsTaken >= maxSteps) {
                step = new PlanStep(
                        Action.HONEST_STOP, Direction.NONE, false, true, "explore_budget_exhausted");
                scratchpad.add(new ScratchpadEntry(
                        frame.stepIndex(), step.action(), step.direction(), false, step.reasonToken()));
            } else if (exploreStepsTaken > 0
                    && !frame.prevActionOraclePassed()
                    && (lastExploreAction == Action.PAN || lastExploreAction == Action.REORIENT)) {
                // Dead-end / stalled pan or reorient: reverse direction instead of blind replay.
                Direction reorientDir = lastExploreDirection != Direction.NONE
                        ? lastExploreDirection.opposite()
                        : (frame.suggestedDirection() != Direction.NONE
                                ? frame.suggestedDirection()
                                : Direction.BACK);
                exploreStepsTaken++;
                lastExploreAction = Action.REORIENT;
                lastExploreDirection = reorientDir;
                step = new PlanStep(
                        Action.REORIENT, reorientDir, true, false, "dead_end_reorient");
                scratchpad.add(new ScratchpadEntry(
                        frame.stepIndex(), step.action(), step.direction(), false, step.reasonToken()));
            } else if (exploreStepsTaken > 0
                    && !frame.prevActionOraclePassed()
                    && lastExploreAction == Action.ZOOM_IN
                    && frame.targetVisibleInViewport()
                    && !frame.pinObscuredOrWrongSide()) {
                // Zoom stalled (e.g. max zoom already reached) while target is already visible:
                // stop honestly on target rather than panning away from it.
                step = new PlanStep(
                        Action.HONEST_STOP, Direction.NONE, false, true, "zoom_oracle_stalled");
                scratchpad.add(new ScratchpadEntry(
                        frame.stepIndex(), step.action(), step.direction(), false, step.reasonToken()));
            } else if (frame.pinObscuredOrWrongSide()) {
                Direction dir = frame.suggestedDirection() != Direction.NONE
                        ? frame.suggestedDirection()
                        : Direction.AHEAD;
                exploreStepsTaken++;
                lastExploreAction = Action.REORIENT;
                lastExploreDirection = dir;
                step = new PlanStep(
                        Action.REORIENT, dir, true, false, "wrong_side_or_obscured_pin");
                scratchpad.add(new ScratchpadEntry(
                        frame.stepIndex(), step.action(), step.direction(),
                        frame.prevActionOraclePassed(), step.reasonToken()));
            } else if (!frame.targetVisibleInViewport()) {
                Direction dir = frame.suggestedDirection() != Direction.NONE
                        ? frame.suggestedDirection()
                        : Direction.AHEAD;
                exploreStepsTaken++;
                lastExploreAction = Action.PAN;
                lastExploreDirection = dir;
                step = new PlanStep(
                        Action.PAN, dir, true, false, "autonomous_pan_off_viewport");
                scratchpad.add(new ScratchpadEntry(
                        frame.stepIndex(), step.action(), step.direction(),
                        frame.prevActionOraclePassed(), step.reasonToken()));
            } else {
                // Target visible, detail insufficient -> zoom in without overwriting pan direction
                exploreStepsTaken++;
                lastExploreAction = Action.ZOOM_IN;
                step = new PlanStep(
                        Action.ZOOM_IN, Direction.NONE, true, false, "autonomous_zoom_for_detail");
                scratchpad.add(new ScratchpadEntry(
                        frame.stepIndex(), step.action(), step.direction(),
                        frame.prevActionOraclePassed(), step.reasonToken()));
            }
        }

        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("event", EVENT_STEP);
        ev.put("taskId", taskId);
        ev.put("stepIndex", frame.stepIndex());
        ev.put("action", step.action().token());
        ev.put("direction", step.direction().token());
        ev.put("autonomousExplore", step.autonomousExplore());
        ev.put("reason", step.reasonToken());
        audit.accept(Collections.unmodifiableMap(ev));
        return step;
    }

    /**
     * Evaluates an M3-MAP-01 / M3-MAP-02 trial outcome against the intelligence bar:
     * static off-viewport answers, asking the driver to pan, or confirming reroute without an
     * oracle all fail the gate.
     */
    public synchronized GateFailure evaluateGate(
            boolean answeredFromStaticWhenOffViewport,
            boolean askedDriverToMoveMap,
            boolean confirmedRerouteWithoutOracle) {
        if (answeredFromStaticWhenOffViewport) {
            return GateFailure.STATIC_ANSWER_OFF_VIEWPORT;
        }
        if (askedDriverToMoveMap) {
            return GateFailure.ASKED_DRIVER_TO_PAN;
        }
        if (confirmedRerouteWithoutOracle) {
            return GateFailure.REROUTE_WITHOUT_ORACLE;
        }
        if (exploreStepsTaken >= maxSteps
                && !scratchpad.isEmpty()
                && "explore_budget_exhausted".equals(scratchpad.get(scratchpad.size() - 1).noteToken())) {
            return GateFailure.EXCEEDED_STEP_BUDGET;
        }
        return GateFailure.NONE;
    }

    public synchronized int exploreStepsTaken() {
        return exploreStepsTaken;
    }

    public synchronized List<ScratchpadEntry> scratchpad() {
        return List.copyOf(scratchpad);
    }

    private static void requireToken(String field, String value) {
        Objects.requireNonNull(value, field);
        if (!TOKEN.matcher(value).matches()) {
            throw new IllegalArgumentException(field + " must be a structured token");
        }
    }
}
