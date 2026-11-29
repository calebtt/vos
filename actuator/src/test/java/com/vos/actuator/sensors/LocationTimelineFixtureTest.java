package com.vos.actuator.sensors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

public class LocationTimelineFixtureTest {

    @Test
    public void headingInterpolationTakesShortestArcAcrossNorthWrap() {
        assertEquals(0.0f, LocationTimelineFixture.interpolateHeading(350f, 10f, 0.5), 1e-4f);
        assertEquals(0.0f, LocationTimelineFixture.interpolateHeading(10f, 350f, 0.5), 1e-4f);
        assertEquals(355.0f, LocationTimelineFixture.interpolateHeading(350f, 10f, 0.25), 1e-4f);
        assertEquals(5.0f, LocationTimelineFixture.interpolateHeading(350f, 10f, 0.75), 1e-4f);
        assertEquals(0.0f, LocationTimelineFixture.normalizeHeading(-360f), 1e-4f);
        assertEquals(270.0f, LocationTimelineFixture.normalizeHeading(-90f), 1e-4f);
    }

    @Test
    public void sampleAtInterpolatesLinearlyAndClampsOutOfBounds() {
        LocationTimelineFixture fx = new LocationTimelineFixture("north_wrap", List.of(
                new LocationTimelineFixture.Waypoint(1_000L, 41.0, -87.0, 350f, 10f, 5f),
                new LocationTimelineFixture.Waypoint(3_000L, 42.0, -86.0, 10f, 20f, 3f)));

        LocationTimelineFixture.Waypoint mid = fx.sampleAt(2_000L);
        assertEquals(2_000L, mid.offsetMs());
        assertEquals(41.5, mid.lat(), 1e-6);
        assertEquals(-86.5, mid.lon(), 1e-6);
        assertEquals(0.0f, mid.headingDeg(), 1e-4f);
        assertEquals(15.0f, mid.speedMps(), 1e-4f);
        assertEquals(4.0f, mid.accuracyM(), 1e-4f);

        LocationTimelineFixture.Waypoint before = fx.sampleAt(0L);
        assertEquals(41.0, before.lat(), 1e-6);
        assertEquals(350.0f, before.headingDeg(), 1e-4f);

        LocationTimelineFixture.Waypoint after = fx.sampleAt(9_000L);
        assertEquals(42.0, after.lat(), 1e-6);
        assertEquals(10.0f, after.headingDeg(), 1e-4f);
    }

    @Test
    public void playEmitsDeterministicFixesIncludingEndWaypoint() {
        LocationTimelineFixture fx = LocationTimelineFixture.approachIntersection();
        List<Long> timestamps = new ArrayList<>();
        List<LocationTimelineFixture.Waypoint> fixes = new ArrayList<>();

        int emitted = fx.play(1_700_000_000_000L, 2_000L, (ts, wp) -> {
            timestamps.add(ts);
            fixes.add(wp);
        });

        assertEquals(emitted, fixes.size());
        assertEquals(8, emitted); // 0, 2000, 4000, 6000, 8000, 10000, 12000, 14000
        assertEquals(1_700_000_000_000L, timestamps.get(0).longValue());
        assertEquals(1_700_000_014_000L, timestamps.get(timestamps.size() - 1).longValue());
        // Vehicle slows monotonically as it approaches the intersection
        assertTrue(fixes.get(0).speedMps() > fixes.get(fixes.size() - 1).speedMps());
        // Heading stays near north (358 -> 5 deg)
        LocationTimelineFixture.Waypoint at2s = fixes.get(1);
        assertTrue("heading near north: " + at2s.headingDeg(),
                at2s.headingDeg() >= 355f || at2s.headingDeg() <= 10f);
    }

    @Test
    public void allThreeM3Map03SeedScenariosHaveExpectedGeometry() {
        // 1. approachIntersection moves north (> 100 m)
        LocationTimelineFixture approach = LocationTimelineFixture.approachIntersection();
        assertEquals("approach_intersection", approach.scenarioName());
        LocationTimelineFixture.Waypoint a0 = approach.sampleAt(approach.startOffsetMs());
        LocationTimelineFixture.Waypoint aEnd = approach.sampleAt(approach.endOffsetMs());
        double approachDist = LocationTimelineFixture.distanceMeters(a0.lat(), a0.lon(), aEnd.lat(), aEnd.lon());
        assertTrue("expected > 100 m approach, got " + approachDist, approachDist > 100.0);

        // 2. wrongPin moves monotonically farther from a wrong pin located to the southwest
        LocationTimelineFixture wrongPin = LocationTimelineFixture.wrongPin();
        assertEquals("wrong_pin", wrongPin.scenarioName());
        double pinLat = 41.8800;
        double pinLon = -87.6340;
        double d0 = LocationTimelineFixture.distanceMeters(
                wrongPin.sampleAt(0L).lat(), wrongPin.sampleAt(0L).lon(), pinLat, pinLon);
        double dEnd = LocationTimelineFixture.distanceMeters(
                wrongPin.sampleAt(wrongPin.endOffsetMs()).lat(),
                wrongPin.sampleAt(wrongPin.endOffsetMs()).lon(), pinLat, pinLon);
        assertTrue("expected divergence from wrong pin", dEnd > d0 + 50.0);

        // 3. detourReroute turns from northbound (~0 deg) to westbound (~270 deg)
        LocationTimelineFixture detour = LocationTimelineFixture.detourReroute();
        assertEquals("detour_reroute", detour.scenarioName());
        assertEquals(0.0f, detour.sampleAt(0L).headingDeg(), 1e-4f);
        assertEquals(270.0f, detour.sampleAt(detour.endOffsetMs()).headingDeg(), 1e-4f);
    }

    @Test
    public void invalidCoordinatesNonMonotonicOffsetsAndBadStepAreRejected() {
        expectIae(() -> new LocationTimelineFixture.Waypoint(-1L, 0, 0, 0f, 0f, 5f));
        expectIae(() -> new LocationTimelineFixture.Waypoint(0L, 91.0, 0, 0f, 0f, 5f));
        expectIae(() -> new LocationTimelineFixture.Waypoint(0L, 0, -181.0, 0f, 0f, 5f));
        expectIae(() -> new LocationTimelineFixture.Waypoint(0L, Double.NaN, 0, 0f, 0f, 5f));
        expectIae(() -> new LocationTimelineFixture.Waypoint(0L, 0, 0, Float.NaN, 0f, 5f));
        expectIae(() -> new LocationTimelineFixture.Waypoint(0L, 0, 0, 0f, -1f, 5f));
        expectIae(() -> new LocationTimelineFixture.Waypoint(0L, 0, 0, 0f, 0f, 0f));

        LocationTimelineFixture.Waypoint w1 = new LocationTimelineFixture.Waypoint(1000L, 41.0, -87.0, 0f, 5f, 3f);
        LocationTimelineFixture.Waypoint w2 = new LocationTimelineFixture.Waypoint(1000L, 41.1, -87.0, 0f, 5f, 3f);
        expectIae(() -> new LocationTimelineFixture("dup_offset", List.of(w1, w2)));
        expectIae(() -> new LocationTimelineFixture("too_short", List.of(w1)));
        expectIae(() -> new LocationTimelineFixture("   ", List.of(
                w1, new LocationTimelineFixture.Waypoint(2000L, 41.1, -87.0, 0f, 5f, 3f))));

        LocationTimelineFixture valid = LocationTimelineFixture.wrongPin();
        expectIae(() -> valid.play(0L, 0L, (ts, wp) -> { }));
        expectIae(() -> valid.play(0L, -500L, (ts, wp) -> { }));
    }

    private static void expectIae(Runnable r) {
        try {
            r.run();
            fail("expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // ok
        }
    }
}
