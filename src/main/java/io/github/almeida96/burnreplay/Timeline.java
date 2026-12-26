package io.github.almeida96.burnreplay;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;

import static io.github.almeida96.burnreplay.Config.check;
import static io.github.almeida96.burnreplay.Config.iso;

/** Evaluate at the close of each minute. Each decision lasts until the next clock tick. */
final class Timeline {
    private final long start;
    private final int length;
    private final long[] requests;
    private final long[] errors;
    private final int[] present;
    private final BigDecimal allowance;

    Timeline(List<Bucket> rows, BigDecimal sloPercent) {
        check(!rows.isEmpty(), "No samples to replay");
        start = rows.get(0).minute() + 1;
        long span = rows.get(rows.size() - 1).minute() - rows.get(0).minute() + 1;
        check(span > 0 && span <= 525600, "Input must span 1 to 525600 minutes");
        length = (int) span;
        allowance = BigDecimal.valueOf(100).subtract(sloPercent).movePointLeft(2);
        requests = new long[length + 1];
        errors = new long[length + 1];
        present = new int[length + 1];
        int previous = 0;
        for (var row : rows) {
            long index = row.minute() + 2 - start;
            check(index > previous && index <= length, "Expected distinct minutes in chronological order");
            int i = (int) index;
            requests[i] = row.requests();
            errors[i] = row.errors();
            present[i] = 1;
            previous = i;
        }
        for (int i = 1; i <= length; i++) {
            requests[i] += requests[i - 1];
            errors[i] += errors[i - 1];
            present[i] += present[i - 1];
        }
    }

    record Data(String start, String end, int observedMinutes, int missingMinutes,
                long requests, long errors, Double burnRate) {}
    record Window(long requests, long errors, double burnRate) {}
    record Evidence(String ruleId, Window shortWindow, Window longWindow) {}
    record Interval(long from, long to) {}
    record Firing(long from, long to, String reason, List<Evidence> evidence) {}
    record Result(List<Firing> alerts, List<Interval> unknown) {}
    record Miss(String ruleId, String peakAt, double peakPairedBurnRate, BigDecimal threshold,
                int longestStreak, int holdMinutes) {}

    /** Called only for fully observed incidents with no alert. The weaker window limits the pair. */
    List<Miss> explainMiss(Config.Policy policy, long from, long to) {
        int begin = Math.toIntExact(from - start + 1);
        int end = Math.toIntExact(to - start + 1);
        var results = new ArrayList<Miss>();
        for (var rule : policy.rules()) {
            var state = new State(rule);
            double peak = -1;
            int at = 0;
            int longest = 0;
            // Count consecutive qualifying evaluations that began before the label.
            for (int i = Math.max(1, begin - rule.holdMinutes() + 1); i < end; i++) {
                state.advance(i);
                if (i < begin) continue;
                longest = Math.max(longest, state.streak);
                double paired = Math.min(window(i, rule.shortMinutes()).burnRate, window(i, rule.longMinutes()).burnRate);
                if (paired > peak) {
                    peak = paired;
                    at = i;
                }
            }
            results.add(new Miss(rule.id(), iso(start + at - 1), peak, rule.threshold(), longest, rule.holdMinutes()));
        }
        return results;
    }

    Data data() {
        return new Data(iso(start), iso(start + length), present[length], length - present[length],
                requests[length], errors[length], requests[length] == 0 ? null : window(length, length).burnRate);
    }

    Result evaluate(Config.Policy policy) {
        var rules = policy.rules().stream().map(State::new).toList();
        var alerts = new ArrayList<Firing>();
        var unknown = new ArrayList<Interval>();
        List<Evidence> opening = null;
        long opened = -1;
        long gap = -1;
        for (int i = 1; i <= length; i++) {
            long now = start + i - 1;
            boolean active = false;
            boolean incomplete = false;
            for (var rule : rules) {
                rule.advance(i);
                active |= rule.firing();
                incomplete |= rule.unknown;
            }
            // A known firing rule settles the OR even if another rule needs more data.
            boolean uncertain = incomplete && !active;
            if (uncertain && gap < 0) gap = now;
            if (!uncertain && gap >= 0) {
                unknown.add(new Interval(gap, now));
                gap = -1;
            }
            if (active && opening == null) {
                check(alerts.size() < 10000, "More than 10000 alerts in one policy. Shorten the replay.");
                opening = new ArrayList<>();
                for (var state : rules) {
                    if (state.firing()) opening.add(state.evidence(i));
                }
                opened = now;
            } else if (!active && opening != null) {
                alerts.add(new Firing(opened, now, uncertain ? "DATA_GAP" : "CLEARED", opening));
                opening = null;
            }
            check(unknown.size() < 25000, "Too many intervals with insufficient data. Shorten the replay.");
        }
        if (opening != null) alerts.add(new Firing(opened, start + length, "END_OF_INPUT", opening));
        if (gap >= 0) unknown.add(new Interval(gap, start + length));
        return new Result(alerts, unknown);
    }

    private Window window(int end, int size) {
        long total = requests[end] - requests[end - size];
        long failed = errors[end] - errors[end - size];
        return new Window(total, failed, (double) failed / total / allowance.doubleValue());
    }

    private final class State {
        private final Config.Rule rule;
        private final Cutoff cutoff;
        private int streak;
        private boolean unknown;

        State(Config.Rule rule) {
            this.rule = rule;
            cutoff = new Cutoff(rule.threshold().multiply(allowance));
        }

        void advance(int i) {
            int from = i - rule.longMinutes();
            int recent = i - rule.shortMinutes();
            // The short interval is nested. Its minimum count implies the same floor for the long one.
            unknown = from < 0 || present[i] - present[from] != rule.longMinutes()
                    || requests[i] - requests[recent] < rule.minRequests();
            if (!unknown && over(i, recent) && over(i, from)) streak++;
            else streak = 0;
        }

        boolean firing() { return streak >= rule.holdMinutes(); }

        private boolean over(int end, int begin) {
            return cutoff.met(errors[end] - errors[begin], requests[end] - requests[begin]);
        }

        Evidence evidence(int i) {
            return new Evidence(rule.id(), window(i, rule.shortMinutes()), window(i, rule.longMinutes()));
        }
    }

    /** Compare integer counts against the exact decimal threshold, including at equality. */
    static final class Cutoff {
        private final long numerator;
        private final long denominator;
        private final long maxFastErrors;
        private final long maxFastRequests;

        Cutoff(BigDecimal value) {
            var normalized = value.stripTrailingZeros();
            var fraction = normalized.setScale(Math.max(0, normalized.scale()));
            var n = fraction.unscaledValue();
            var d = BigInteger.TEN.pow(fraction.scale());
            var divisor = n.gcd(d);
            numerator = n.divide(divisor).longValueExact();
            denominator = d.divide(divisor).longValueExact();
            maxFastErrors = Long.MAX_VALUE / denominator;
            maxFastRequests = Long.MAX_VALUE / numerator;
        }

        boolean met(long failed, long total) {
            if (failed <= maxFastErrors && total <= maxFastRequests) {
                return failed * denominator >= total * numerator;
            }
            return BigInteger.valueOf(failed).multiply(BigInteger.valueOf(denominator))
                    .compareTo(BigInteger.valueOf(total).multiply(BigInteger.valueOf(numerator))) >= 0;
        }
    }
}
