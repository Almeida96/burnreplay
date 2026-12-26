package io.github.almeida96.burnreplay;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

import static io.github.almeida96.burnreplay.Config.*;
import static io.github.almeida96.burnreplay.Report.*;
import static org.junit.jupiter.api.Assertions.*;

class ReplayTest {
    private static Rule rule(int threshold, int hold) {
        return new Rule("burst", 1, 2, BigDecimal.valueOf(threshold), 1, hold);
    }

    private static Incident label(String id, int from, int to) {
        return new Incident(id, iso(from), iso(to));
    }

    // Minute i closes at i+1. A negative count represents missing telemetry.
    private static Report replay(Rule a, Rule b, List<Incident> incidents, int... failed) {
        List<Bucket> minutes = new ArrayList<>();
        for (int i = 0; i < failed.length; i++) if (failed[i] >= 0) minutes.add(new Bucket(i, 100, failed[i]));
        return Replay.run(new Config("cart", new BigDecimal("99"), new Policy("now", List.of(a)),
                new Policy("next", List.of(b)), incidents), minutes);
    }

    @Test void episodeStartingAtLabelEndDoesNotCountAndAnOpenEpisodeCanCoverTwoLabels() {
        var report = replay(rule(5, 1), rule(5, 1),
                List.of(label("before", 2, 3), label("first", 3, 5), label("second", 4, 5), label("after", 5, 6)),
                0, 0, 10, 5, 0);
        var base = report.baseline();
        assertEquals(List.of("first", "second"), base.alerts().get(0).incidentIds());
        assertEquals(2, base.summary().missedIncidents());
        assertEquals(0L, base.summary().maxDelayMinutes());
        assertEquals(2L, base.summary().firingMinutes());
        assertEquals(0, report.gate(0));
    }

    @Test void eachPageIsMatchedButOnlyFirstDetectionSetsDelay() {
        var report = replay(rule(5, 1), rule(5, 1), List.of(label("both", 2, 6)), 0, 0, 10, 0, 10);
        var side = report.baseline();
        assertEquals(1, side.summary().detectedIncidents());
        assertEquals(0, side.summary().unmatchedAlerts());
        assertEquals(1, report.incidents().get(0).baseline().alertIndex());
        assertEquals(1L, report.incidents().get(0).baseline().delayMinutes());
        assertEquals("END_OF_INPUT", side.alerts().get(1).reason());
    }

    @Test void holdIsConsecutiveAndEqualityCounts() {
        var r = replay(rule(5, 1), rule(5, 2), List.of(label("sale", 2, 6)), 0, 10, 0, 10, 5);
        assertEquals(Change.SLOWER, r.incidents().get(0).change());
        assertEquals(3, r.candidate().summary().maxDelayMinutes());
        assertEquals(2, r.gate(2));
        assertEquals(0, r.gate(3));
        assertEquals(5.0, r.candidate().alerts().get(0).evidence().get(0).shortWindow().burnRate());
    }

    @Test void missedHoldIncludesPendingTimeFromBeforeLabel() {
        var r = replay(rule(5, 1), rule(5, 3), List.of(label("sale", 3, 4)), 0, 10, 5, 0);
        var miss = r.incidents().get(0).candidate().misses().get(0);
        assertEquals(2, miss.longestStreak());
        assertEquals(3, miss.holdMinutes());
        assertEquals(2, r.gate(999));
    }

    @Test void weakerWindowLimitsTheRule() {
        var r = replay(rule(6, 1), rule(5, 1), List.of(label("sale", 2, 4)), 0, 10, 0);
        var row = r.incidents().get(0);
        assertEquals(Change.GAINED, row.change());
        assertEquals(5.0, row.baseline().misses().get(0).peakPairedBurnRate());
        assertEquals(iso(2), row.baseline().misses().get(0).peakAt());
        assertEquals(1, r.comparison().gained());
    }

    @Test void missingMinutesEndPagesAndRequireFreshWindows() {
        var r = replay(rule(5, 1), rule(5, 1), List.of(label("quiet", 3, 5)), 0, 10, -1, 10, 10);
        assertEquals("DATA_GAP", r.baseline().alerts().get(0).reason());
        assertEquals(iso(5), r.baseline().alerts().get(1).start());
        assertEquals(1, r.data().missingMinutes());
        assertEquals(3, r.baseline().summary().unknownMinutes());
        assertEquals(0, r.baseline().summary().missedIncidents());
        assertEquals(Change.INCONCLUSIVE, r.incidents().get(0).change());
        assertEquals(3, r.gate(0));
    }

    @Test void insufficientTrafficIsUnknownEvenWhenThereAreNoErrors() {
        var floor = new Rule("busy", 1, 2, BigDecimal.ONE, 101, 1);
        var r = replay(rule(1, 1), floor, List.of(label("slow", 2, 4)), 10, 10, 10);
        assertEquals(0, r.comparison().lost());
        assertEquals(3, r.gate(0));
        assertNull(r.candidate().summary().maxDelayMinutes());
    }

    @Test void provenLossOutranksInconclusiveAndUnlabeledInputCannotPassAGate() {
        var r = replay(rule(1, 1), rule(10, 1),
                List.of(label("warmup", 1, 2), label("outage", 2, 4)), 0, 2, 0);
        assertEquals(2, r.gate(100));
        assertEquals(1, r.comparison().inconclusive());
        assertEquals(1, r.comparison().lost());
        var unlabeled = replay(rule(1, 1), rule(10, 1), List.of(), 0, 2, 0);
        assertNull(unlabeled.baseline().summary().unmatchedAlerts());
        assertNull(unlabeled.candidate().summary().missedIncidents());
        assertEquals(3, unlabeled.gate(0));
    }

    @Test void weightedCountsPreventLowVolumeMinuteFromDominating() {
        var t = new Timeline(List.of(new Bucket(7, 999, 0), new Bucket(8, 1, 1)), new BigDecimal("99.9"));
        assertEquals(1.0, t.data().burnRate());
        assertTrue(t.evaluate(new Policy("p", List.of(rule(2, 1)))).alerts().isEmpty());
        assertNull(new Timeline(List.of(new Bucket(0, 0, 0)), BigDecimal.TEN).data().burnRate());
    }

    @Test void rejectsPartialIncidentAndOversizedSpan() {
        assertThrows(IllegalArgumentException.class, () -> replay(rule(1, 1), rule(2, 1),
                List.of(label("edge", 1, 4)), 0, 1));
        assertThrows(IllegalArgumentException.class, () -> new Timeline(
                List.of(new Bucket(0, 1, 0), new Bucket(525600, 1, 0)), BigDecimal.ONE));
    }
}
