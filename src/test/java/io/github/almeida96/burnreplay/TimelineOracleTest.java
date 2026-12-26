package io.github.almeida96.burnreplay;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class TimelineOracleTest {
    private enum Signal { UNKNOWN, QUIET, HIGH }

    @Test
    void checksEveryIntervalAgainstDirectWindowScans() {
        var random = new Random(541792);
        for (int trial = 0; trial < 100; trial++) {
            var rules = List.of(
                    new Config.Rule("fast", 1, 3, new BigDecimal("12.5"), 1, 1 + random.nextInt(3)),
                    new Config.Rule("slow", 3, 7, new BigDecimal("8.25"), 2000, 2));
            var samples = new Bucket[48];
            var rows = new ArrayList<Bucket>();
            for (int i = 0; i < samples.length; i++) {
                if (i > 0 && i < samples.length - 1 && random.nextInt(12) == 0) continue;
                int requests = random.nextInt(5) * 1000;
                samples[i] = new Bucket(100 + i, requests, random.nextInt(requests / 40 + 1));
                rows.add(samples[i]);
            }

            var replay = new Timeline(rows, new BigDecimal("99.9")).evaluate(new Config.Policy("test", rules));
            var expected = new Signal[samples.length];
            for (int i = 0; i < samples.length; i++) expected[i] = decision(samples, i, rules);

            var alerts = replay.alerts().iterator();
            var gaps = replay.unknown().iterator();
            String context = "trial " + trial;
            for (int i = 0, end; i < expected.length; i = end) {
                end = i + 1;
                while (end < expected.length && expected[end] == expected[i]) end++;
                // The sample starting at minute 100 yields a decision at minute 101.
                var range = new Timeline.Interval(101 + i, 101 + end);
                if (expected[i] == Signal.UNKNOWN) assertEquals(range, gaps.next(), context);
                if (expected[i] == Signal.HIGH) {
                    var alert = alerts.next();
                    assertEquals(range, new Timeline.Interval(alert.from(), alert.to()), context);
                    assertEquals(end == expected.length ? "END_OF_INPUT"
                            : expected[end] == Signal.UNKNOWN ? "DATA_GAP" : "CLEARED", alert.reason(), context);
                }
            }
            assertFalse(alerts.hasNext(), context);
            assertFalse(gaps.hasNext(), context);
        }
    }

    // Recompute every hold period from scratch, without rolling totals or streak counters.
    private static Signal decision(Bucket[] rows, int i, List<Config.Rule> rules) {
        Signal result = Signal.QUIET;
        for (var rule : rules) {
            Signal current = condition(rows, i, rule);
            if (current == Signal.UNKNOWN) result = Signal.UNKNOWN;
            if (current != Signal.HIGH) continue;
            boolean held = true;
            for (int age = 1; age < rule.holdMinutes(); age++) {
                if (condition(rows, i - age, rule) != Signal.HIGH) held = false;
            }
            if (held) return Signal.HIGH;
        }
        return result;
    }

    private static Signal condition(Bucket[] rows, int i, Config.Rule rule) {
        long requests = 0, errors = 0;
        boolean high = true;
        for (int age = 0; age < rule.longMinutes(); age++) {
            if (i < age || rows[i - age] == null) return Signal.UNKNOWN;
            requests += rows[i - age].requests();
            errors += rows[i - age].errors();
            if (age + 1 == rule.shortMinutes() || age + 1 == rule.longMinutes()) {
                if (requests < rule.minRequests()) return Signal.UNKNOWN;
                // At 99.9%, the burn rate is 1000 times the error fraction.
                high &= BigDecimal.valueOf(errors * 1000).compareTo(rule.threshold().multiply(BigDecimal.valueOf(requests))) >= 0;
            }
        }
        return high ? Signal.HIGH : Signal.QUIET;
    }

    @Test
    void keepsExactEqualityWhenBothCrossProductsOverflowLong() {
        var cutoff = new Timeline.Cutoff(new BigDecimal("0.9999999999"));
        assertFalse(cutoff.met(9_999_999_998_999L, 10_000_000_000_000L));
        assertTrue(cutoff.met(9_999_999_999_000L, 10_000_000_000_000L));
    }
}
