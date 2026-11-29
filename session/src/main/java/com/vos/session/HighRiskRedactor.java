package com.vos.session;

import java.util.ArrayList;
import java.util.List;

/**
 * Package-private adapter delegating to {@link com.vos.ipc.HighRiskRedactor} so both
 * {@code com.vos.session} and {@code com.vos.actuator} share the exact same decision 32
 * normalization and boundary rules (decision 46, #276).
 */
final class HighRiskRedactor {
    record Released(String text, String sourceApp) {
        String placeholder() {
            return toShared().placeholder();
        }

        com.vos.ipc.HighRiskRedactor.Released toShared() {
            return new com.vos.ipc.HighRiskRedactor.Released(text, sourceApp);
        }
    }

    record Result(String text, int count) { }

    record TurnsResult(List<String> turns, int count) { }

    static String normalize(String s) {
        return com.vos.ipc.HighRiskRedactor.normalize(s);
    }

    static Result redact(String text, List<Released> released) {
        com.vos.ipc.HighRiskRedactor.Result r =
                com.vos.ipc.HighRiskRedactor.redact(text, convert(released));
        return new Result(r.text(), r.count());
    }

    static TurnsResult redactTurns(List<String> turns, List<Released> released) {
        com.vos.ipc.HighRiskRedactor.TurnsResult r =
                com.vos.ipc.HighRiskRedactor.redactTurns(turns, convert(released));
        return new TurnsResult(r.turns(), r.count());
    }

    private static List<com.vos.ipc.HighRiskRedactor.Released> convert(List<Released> released) {
        if (released == null) {
            return null;
        }
        List<com.vos.ipc.HighRiskRedactor.Released> out = new ArrayList<>(released.size());
        for (Released r : released) {
            out.add(r == null ? null : r.toShared());
        }
        return out;
    }

    private HighRiskRedactor() { }
}
