package com.vos.actuator.ui;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Machine-checkable {@code success_when} predicate oracle (decision 25, P3 oracle-over-confession,
 * M3-DONE-01). Evaluated by the actuator on every fresh {@link ScreenSnapshot} <em>before</em>
 * calling any step model, eliminating overshoot and re-toggle loops.
 */
public final class DoneOracle {
    public enum Status {
        /** Actuator system/hardware oracle confirmed (e.g. MediaSession or foreground package). */
        VERIFIED,
        /** Observation-only predicate holds on the screen tree. */
        SATISFIED,
        /** Not yet met. */
        PENDING
    }

    public record Evaluation(Status status, String detail) {
        public boolean isDone() {
            return status == Status.VERIFIED || status == Status.SATISFIED;
        }
    }

    public interface Predicate {
        Evaluation evaluate(ScreenSnapshot snapshot);
    }

    private DoneOracle() {
    }

    /** Matches when the foreground package equals {@code pkg} (actuator oracle → VERIFIED). */
    public static Predicate packageIs(String pkg) {
        return snap -> pkg.equals(snap.foregroundPackage)
                ? new Evaluation(Status.VERIFIED, "foreground package is " + pkg)
                : new Evaluation(Status.PENDING, "foreground is " + snap.foregroundPackage);
    }

    /** Matches when the active MediaSession state equals {@code want} (actuator oracle → VERIFIED). */
    public static Predicate mediaStateIs(String want) {
        return snap -> want.equalsIgnoreCase(snap.mediaState == null ? "" : snap.mediaState)
                ? new Evaluation(Status.VERIFIED, "media state is " + want)
                : new Evaluation(Status.PENDING, "media state is " + snap.mediaState);
    }

    /**
     * Matches when a visible checkable control matching {@code labelSubstring} (case-insensitive)
     * has {@code checked == wantOn}.
     */
    public static Predicate toggleIs(String labelSubstring, boolean wantOn) {
        String needle = labelSubstring.toLowerCase(Locale.ROOT);
        return snap -> {
            for (UiNode n : snap.nodes) {
                if (!n.visible || !n.checkable) {
                    continue;
                }
                if (n.label().toLowerCase(Locale.ROOT).contains(needle)) {
                    if (n.checked == wantOn) {
                        return new Evaluation(Status.SATISFIED,
                                "toggle \"" + n.label() + "\" is " + (wantOn ? "on" : "off"));
                    }
                    return new Evaluation(Status.PENDING,
                            "toggle \"" + n.label() + "\" is " + (n.checked ? "on" : "off"));
                }
            }
            return new Evaluation(Status.PENDING, "toggle \"" + labelSubstring + "\" not visible");
        };
    }

    /** Matches when visible non-secure text matches regex {@code pattern}. */
    public static Predicate textVisible(String regex) {
        Pattern p = Pattern.compile(regex, Pattern.CASE_INSENSITIVE);
        return snap -> {
            for (UiNode n : snap.nodes) {
                if (!n.visible || n.secureWindow || n.password) {
                    continue;
                }
                if (p.matcher(n.label()).find()) {
                    return new Evaluation(Status.SATISFIED, "text matched /" + regex + "/");
                }
            }
            return new Evaluation(Status.PENDING, "text /" + regex + "/ not visible");
        };
    }

    /** Matches when no visible non-secure node matches {@code regex}. */
    public static Predicate textAbsent(String regex) {
        Predicate vis = textVisible(regex);
        return snap -> vis.evaluate(snap).isDone()
                ? new Evaluation(Status.PENDING, "text /" + regex + "/ still visible")
                : new Evaluation(Status.SATISFIED, "text /" + regex + "/ absent");
    }

    /** Matches when an editable node matching {@code fieldHint} contains {@code substring}. */
    public static Predicate fieldContains(String fieldHint, String substring) {
        String hint = fieldHint.toLowerCase(Locale.ROOT);
        String want = substring.toLowerCase(Locale.ROOT);
        return snap -> {
            for (UiNode n : snap.nodes) {
                if (!n.visible || !n.editable || n.password || n.secureWindow) {
                    continue;
                }
                boolean matchField = n.resourceId.toLowerCase(Locale.ROOT).contains(hint)
                        || n.contentDesc.toLowerCase(Locale.ROOT).contains(hint)
                        || n.text.toLowerCase(Locale.ROOT).contains(hint);
                if (matchField && n.text.toLowerCase(Locale.ROOT).contains(want)) {
                    return new Evaluation(Status.SATISFIED, "field contains expected text");
                }
            }
            return new Evaluation(Status.PENDING, "field does not contain expected text");
        };
    }

    /** Conjunction: all child predicates must hold; VERIFIED only if every child is VERIFIED. */
    public static Predicate and(Predicate... children) {
        List<Predicate> list = List.of(children);
        return snap -> {
            boolean allVerified = !list.isEmpty();
            StringBuilder details = new StringBuilder();
            for (Predicate p : list) {
                Evaluation e = p.evaluate(snap);
                if (!e.isDone()) {
                    return e;
                }
                if (e.status() != Status.VERIFIED) {
                    allVerified = false;
                }
                if (details.length() > 0) {
                    details.append("; ");
                }
                details.append(e.detail());
            }
            return new Evaluation(allVerified ? Status.VERIFIED : Status.SATISFIED, details.toString());
        };
    }

    /** Disjunction: first holding child wins. */
    public static Predicate or(Predicate... children) {
        List<Predicate> list = List.of(children);
        return snap -> {
            for (Predicate p : list) {
                Evaluation e = p.evaluate(snap);
                if (e.isDone()) {
                    return e;
                }
            }
            return new Evaluation(Status.PENDING, "no branch satisfied");
        };
    }
}
