package com.vos.actuator.worklog;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Test seams: a manual clock and scheduler, recording sinks and audit. */
final class Fakes {
    private Fakes() { }

    static final class ManualClock implements WorkLog.Clock {
        long ms = 1_000_000L;
        long nanos = 5_000_000_000L;
        /** Added to {@link #nanos} on every read, to simulate a slow halt. */
        long nanosPerRead;

        @Override
        public long millis() {
            return ms;
        }

        @Override
        public long nanos() {
            long n = nanos;
            nanos += nanosPerRead;
            return n;
        }

        void advance(long deltaMs) {
            ms += deltaMs;
            nanos += deltaMs * 1_000_000L;
        }
    }

    static final class ManualScheduler implements TakeoverController.Scheduler {
        final ManualClock clock;
        final List<Job> jobs = new ArrayList<>();

        ManualScheduler(ManualClock clock) {
            this.clock = clock;
        }

        final class Job implements TakeoverController.Cancellable {
            final long due;
            final Runnable r;
            boolean cancelled;
            boolean ran;

            Job(long due, Runnable r) {
                this.due = due;
                this.r = r;
            }

            @Override
            public void cancel() {
                cancelled = true;
            }
        }

        @Override
        public TakeoverController.Cancellable schedule(long delayMs, Runnable r) {
            Job j = new Job(clock.ms + delayMs, r);
            jobs.add(j);
            return j;
        }

        void advance(long deltaMs) {
            long target = clock.ms + deltaMs;
            while (true) {
                Job next = null;
                for (Job j : jobs) {
                    if (!j.cancelled && !j.ran && j.due <= target && (next == null || j.due < next.due)) {
                        next = j;
                    }
                }
                if (next == null) {
                    break;
                }
                clock.advance(next.due - clock.ms);
                next.ran = true;
                next.r.run();
            }
            clock.advance(target - clock.ms);
        }

        long pending() {
            return jobs.stream().filter(j -> !j.cancelled && !j.ran).count();
        }
    }

    static final class Sink implements WorkLog.LineSink {
        final List<String> lines = new ArrayList<>();

        @Override
        public void line(String taskId, String line) {
            lines.add(line);
        }

        String last() {
            return lines.isEmpty() ? null : lines.get(lines.size() - 1);
        }
    }

    static final class Audit implements WorkLog.Audit {
        final List<String> names = new ArrayList<>();
        final List<Map<String, Object>> fields = new ArrayList<>();

        @Override
        public void event(String name, Map<String, Object> f) {
            names.add(name);
            fields.add(new LinkedHashMap<>(f));
        }

        long count(String name) {
            return names.stream().filter(name::equals).count();
        }

        Map<String, Object> last(String name) {
            for (int i = names.size() - 1; i >= 0; i--) {
                if (names.get(i).equals(name)) {
                    return fields.get(i);
                }
            }
            return null;
        }

        String dump() {
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < names.size(); i++) {
                b.append(names.get(i)).append(fields.get(i)).append('\n');
            }
            return b.toString();
        }
    }

    static final class Injection implements TakeoverController.Injection {
        int halts;
        int resumes;
        boolean halted;

        @Override
        public void halt() {
            halts++;
            halted = true;
        }

        @Override
        public void resume() {
            resumes++;
            halted = false;
        }
    }
}
