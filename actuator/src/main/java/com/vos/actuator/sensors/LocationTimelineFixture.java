package com.vos.actuator.sensors;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * Pure-JVM scripted GPS/heading/speed timeline fixture for {@code M3-MAP-03} (refs #175).
 *
 * <p>Interpolates scripted {@link Waypoint}s deterministically and feeds them into a pluggable
 * {@link LocationSink} (so JVM tests and Android instrumentation {@code LocationManager} test
 * providers share the exact same trajectories without adding {@code ACCESS_MOCK_LOCATION} to the
 * release actuator APK).
 *
 * <p>Includes the three {@code M3-MAP-03} seed scenarios:
 * <ul>
 *   <li>{@link #approachIntersection()} — approaching an intersection ("can I turn right here?").</li>
 *   <li>{@link #wrongPin()} — trajectory diverging from a wrong destination pin.</li>
 *   <li>{@link #detourReroute()} — turning off the active route onto a side street to trigger re-route.</li>
 * </ul>
 */
public final class LocationTimelineFixture {
    /** Mean Earth radius in meters (WGS-84 spherical approximation for Haversine checks). */
    public static final double EARTH_RADIUS_M = 6_371_008.8;

    /** One scripted fix along a timeline. */
    public record Waypoint(
            long offsetMs,
            double lat,
            double lon,
            float headingDeg,
            float speedMps,
            float accuracyM) {
        public Waypoint {
            if (offsetMs < 0) {
                throw new IllegalArgumentException("offsetMs must be >= 0");
            }
            if (!Double.isFinite(lat) || lat < -90.0 || lat > 90.0) {
                throw new IllegalArgumentException("lat out of range [-90, 90]: " + lat);
            }
            if (!Double.isFinite(lon) || lon < -180.0 || lon > 180.0) {
                throw new IllegalArgumentException("lon out of range [-180, 180]: " + lon);
            }
            if (!Float.isFinite(headingDeg)) {
                throw new IllegalArgumentException("headingDeg must be finite: " + headingDeg);
            }
            if (!Float.isFinite(speedMps) || speedMps < 0f) {
                throw new IllegalArgumentException("speedMps must be finite and >= 0: " + speedMps);
            }
            if (!Float.isFinite(accuracyM) || accuracyM <= 0f) {
                throw new IllegalArgumentException("accuracyM must be finite and > 0: " + accuracyM);
            }
            headingDeg = normalizeHeading(headingDeg);
        }
    }

    /** Receiver for interpolated fixes (mock-location provider on Android, recorder in JVM tests). */
    @FunctionalInterface
    public interface LocationSink {
        void emit(long timestampMs, Waypoint fix);
    }

    private final String scenarioName;
    private final List<Waypoint> waypoints;

    public LocationTimelineFixture(String scenarioName, List<Waypoint> waypoints) {
        if (scenarioName == null || scenarioName.isBlank()) {
            throw new IllegalArgumentException("scenarioName is required");
        }
        Objects.requireNonNull(waypoints, "waypoints");
        if (waypoints.size() < 2) {
            throw new IllegalArgumentException("at least 2 waypoints are required");
        }
        List<Waypoint> copy = new ArrayList<>(waypoints.size());
        long prevOffset = -1L;
        for (Waypoint wp : waypoints) {
            Objects.requireNonNull(wp, "waypoint");
            if (wp.offsetMs() <= prevOffset) {
                throw new IllegalArgumentException(
                        "waypoint offsetMs must be strictly increasing: " + wp.offsetMs() + " <= " + prevOffset);
            }
            prevOffset = wp.offsetMs();
            copy.add(wp);
        }
        this.scenarioName = scenarioName;
        this.waypoints = Collections.unmodifiableList(copy);
    }

    public String scenarioName() {
        return scenarioName;
    }

    public List<Waypoint> waypoints() {
        return waypoints;
    }

    public long startOffsetMs() {
        return waypoints.get(0).offsetMs();
    }

    public long endOffsetMs() {
        return waypoints.get(waypoints.size() - 1).offsetMs();
    }

    /**
     * Samples the timeline at {@code offsetMs}, clamping at the first/last waypoint outside the
     * timeline bounds and interpolating linearly on lat/lon/speed/accuracy with shortest-arc
     * circular interpolation on {@code headingDeg}.
     */
    public Waypoint sampleAt(long offsetMs) {
        Waypoint first = waypoints.get(0);
        if (offsetMs <= first.offsetMs()) {
            return new Waypoint(Math.max(0L, offsetMs), first.lat(), first.lon(),
                    first.headingDeg(), first.speedMps(), first.accuracyM());
        }
        Waypoint last = waypoints.get(waypoints.size() - 1);
        if (offsetMs >= last.offsetMs()) {
            return new Waypoint(offsetMs, last.lat(), last.lon(),
                    last.headingDeg(), last.speedMps(), last.accuracyM());
        }
        int lo = 0;
        int hi = waypoints.size() - 1;
        while (lo + 1 < hi) {
            int mid = (lo + hi) >>> 1;
            if (waypoints.get(mid).offsetMs() <= offsetMs) {
                lo = mid;
            } else {
                hi = mid;
            }
        }
        Waypoint a = waypoints.get(lo);
        Waypoint b = waypoints.get(hi);
        double frac = (double) (offsetMs - a.offsetMs()) / (double) (b.offsetMs() - a.offsetMs());
        double lat = a.lat() + (b.lat() - a.lat()) * frac;
        double lon = interpolateLongitude(a.lon(), b.lon(), frac);
        float heading = interpolateHeading(a.headingDeg(), b.headingDeg(), frac);
        float speed = (float) (a.speedMps() + (b.speedMps() - a.speedMps()) * frac);
        float acc = (float) (a.accuracyM() + (b.accuracyM() - a.accuracyM()) * frac);
        return new Waypoint(offsetMs, lat, lon, heading, speed, acc);
    }

    /**
     * Deterministically plays the entire timeline from {@link #startOffsetMs()} to
     * {@link #endOffsetMs()} (inclusive) in increments of {@code stepMs}, emitting each fix with
     * {@code baseTimestampMs + offsetMs} to {@code sink}. Returns the number of emitted fixes.
     */
    public int play(long baseTimestampMs, long stepMs, LocationSink sink) {
        Objects.requireNonNull(sink, "sink");
        if (stepMs <= 0L) {
            throw new IllegalArgumentException("stepMs must be > 0");
        }
        long start = startOffsetMs();
        long end = endOffsetMs();
        int count = 0;
        long t = start;
        while (t < end) {
            sink.emit(baseTimestampMs + t, sampleAt(t));
            count++;
            if (end - t < stepMs) {
                break;
            }
            t += stepMs;
        }
        sink.emit(baseTimestampMs + end, sampleAt(end));
        return count + 1;
    }

    /** Normalizes any finite heading angle to {@code [0, 360)}. */
    public static float normalizeHeading(float deg) {
        if (!Float.isFinite(deg)) {
            throw new IllegalArgumentException("heading must be finite");
        }
        float m = deg % 360f;
        if (m < 0f) {
            m += 360f;
        }
        return m == 360f ? 0f : m;
    }

    /**
     * Shortest-angular-arc interpolation between two bearings in degrees (wrapping cleanly across
     * north: e.g., {@code 350° -> 10°} at {@code frac=0.5} yields {@code 0°}).
     */
    public static float interpolateHeading(float fromDeg, float toDeg, double frac) {
        double a = normalizeHeading(fromDeg);
        double b = normalizeHeading(toDeg);
        double diff = ((b - a + 540.0) % 360.0) - 180.0;
        if (diff == -180.0) {
            diff = 180.0;
        }
        return normalizeHeading((float) (a + diff * frac));
    }

    /** Shortest-arc longitude interpolation across the ±180° antimeridian. */
    static double interpolateLongitude(double fromLon, double toLon, double frac) {
        double diff = toLon - fromLon;
        if (diff > 180.0) {
            diff -= 360.0;
        } else if (diff < -180.0) {
            diff += 360.0;
        }
        double res = fromLon + diff * frac;
        if (res > 180.0) {
            res -= 360.0;
        } else if (res < -180.0) {
            res += 360.0;
        }
        return res;
    }

    /** Great-circle Haversine distance in meters between two WGS-84 coordinates. */
    public static double distanceMeters(double lat1, double lon1, double lat2, double lon2) {
        double rLat1 = Math.toRadians(lat1);
        double rLat2 = Math.toRadians(lat2);
        double dLat = rLat2 - rLat1;
        double dLon = Math.toRadians(lon2 - lon1);
        double sinLat = Math.sin(dLat / 2.0);
        double sinLon = Math.sin(dLon / 2.0);
        double h = sinLat * sinLat + Math.cos(rLat1) * Math.cos(rLat2) * sinLon * sinLon;
        double c = 2.0 * Math.atan2(Math.sqrt(h), Math.sqrt(Math.max(0.0, 1.0 - h)));
        return EARTH_RADIUS_M * c;
    }

    // --- M3-MAP-03 Seed Scenarios -------------------------------------------------------------

    /**
     * Seed 1: Approaching an urban 4-way intersection northbound, slowing down for a "can I turn
     * right here?" mid-drive spatial ask (crossing from 358° through 0° to 2° heading).
     */
    public static LocationTimelineFixture approachIntersection() {
        return new LocationTimelineFixture("approach_intersection", List.of(
                new Waypoint(0L, 41.8800, -87.6298, 358.0f, 13.4f, 4.0f),
                new Waypoint(5_000L, 41.8806, -87.6298, 0.0f, 10.0f, 3.5f),
                new Waypoint(10_000L, 41.8810, -87.6298, 2.0f, 4.5f, 3.0f),
                new Waypoint(14_000L, 41.88115, -87.62978, 5.0f, 1.0f, 3.0f)));
    }

    /**
     * Seed 2: Vehicle heading eastbound while the selected pin lies south-west (wrong-pin detection
     * scenario: distance to wrong pin increases monotonically while heading stays ~90°).
     */
    public static LocationTimelineFixture wrongPin() {
        return new LocationTimelineFixture("wrong_pin", List.of(
                new Waypoint(0L, 41.8820, -87.6320, 88.0f, 11.0f, 5.0f),
                new Waypoint(6_000L, 41.88202, -87.6312, 90.0f, 11.5f, 4.5f),
                new Waypoint(12_000L, 41.88204, -87.6304, 91.0f, 12.0f, 4.0f)));
    }

    /**
     * Seed 3: Vehicle traveling north turns sharply west onto a side street (heading 0° -> 270°)
     * to force an active navigation app to trigger a detour/re-route.
     */
    public static LocationTimelineFixture detourReroute() {
        return new LocationTimelineFixture("detour_reroute", List.of(
                new Waypoint(0L, 41.8830, -87.6280, 0.0f, 12.0f, 4.0f),
                new Waypoint(5_000L, 41.8835, -87.6280, 355.0f, 8.0f, 4.0f),
                new Waypoint(9_000L, 41.8836, -87.6284, 275.0f, 7.5f, 4.0f),
                new Waypoint(15_000L, 41.8836, -87.6293, 270.0f, 10.5f, 4.0f)));
    }
}
