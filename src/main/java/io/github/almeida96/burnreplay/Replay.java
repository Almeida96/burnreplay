package io.github.almeida96.burnreplay;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;

import static io.github.almeida96.burnreplay.Config.*;
import static io.github.almeida96.burnreplay.Report.*;

final class Replay {
    private Replay() {}

    static Report run(Config config, List<Bucket> rows) {
        var timeline = new Timeline(rows, config.sloPercent());
        var data = timeline.data();
        long start = minute(data.start());
        long end = minute(data.end());
        var base = new Matches(timeline, config.baseline());
        var next = new Matches(timeline, config.candidate());
        var incidents = new ArrayList<IncidentResult>();
        var counts = new EnumMap<Change, Integer>(Change.class);
        long duration = 0;
        for (var label : config.incidents()) {
            long from = minute(label.start());
            long to = minute(label.end());
            check(from >= start && to <= end, "Incident " + label.id()
                    + " is outside the decision range [" + data.start() + ", " + data.end() + ")");
            duration += to - from;
            check(duration <= 2102400, "Combined incident duration exceeds 2102400 minutes");
            var a = base.match(label.id(), from, to);
            var b = next.match(label.id(), from, to);
            var change = compare(a, b);
            incidents.add(new IncidentResult(label.id(), label.start(), label.end(), a, b, change));
            counts.merge(change, 1, Integer::sum);
        }
        var baseline = base.result(!incidents.isEmpty());
        var candidate = next.result(!incidents.isEmpty());
        var diff = new Comparison(candidate.summary().alertCount() - baseline.summary().alertCount(),
                candidate.summary().firingMinutes() - baseline.summary().firingMinutes(),
                counts.getOrDefault(Change.GAINED, 0), counts.getOrDefault(Change.LOST, 0),
                counts.getOrDefault(Change.FASTER, 0), counts.getOrDefault(Change.SLOWER, 0),
                counts.getOrDefault(Change.INCONCLUSIVE, 0));
        return new Report(1, config.service(), config.sloPercent(), data, baseline, candidate, incidents, diff);
    }

    private static Change compare(Detection a, Detection b) {
        if (a.status() == Status.UNKNOWN || b.status() == Status.UNKNOWN) return Change.INCONCLUSIVE;
        if (a.status() != b.status()) return b.status() == Status.MISSED ? Change.LOST : Change.GAINED;
        if (a.status() == Status.MISSED || a.delayMinutes().equals(b.delayMinutes())) return Change.UNCHANGED;
        return a.delayMinutes() < b.delayMinutes() ? Change.SLOWER : Change.FASTER;
    }

    private static final class Matches {
        private final Timeline source;
        private final Config.Policy policy;
        private final Timeline.Result timeline;
        private final List<List<String>> labels = new ArrayList<>();
        private int pairs;
        private int detected;
        private int missed;
        private Long maxDelay;

        Matches(Timeline source, Config.Policy policy) {
            this.source = source;
            this.policy = policy;
            timeline = source.evaluate(policy);
            for (int i = 0; i < timeline.alerts().size(); i++) labels.add(new ArrayList<>());
        }

        Detection match(String id, long from, long to) {
            Detection first = null;
            var alerts = timeline.alerts();
            int begin = firstEndingAfter(alerts, Timeline.Firing::to, from);
            for (int i = begin; i < alerts.size() && alerts.get(i).from() < to; i++) {
                check(++pairs <= 50000, "More than 50000 incident-alert overlaps for one policy");
                labels.get(i).add(id);
                if (first == null) {
                    long delay = Math.max(0, alerts.get(i).from() - from);
                    first = new Detection(Status.DETECTED, delay, i + 1, List.of());
                    maxDelay = maxDelay == null ? delay : Math.max(delay, maxDelay);
                    detected++;
                }
            }
            if (first != null) return first;
            var gaps = timeline.unknown();
            int gap = firstEndingAfter(gaps, Timeline.Interval::to, from);
            if (gap < gaps.size() && gaps.get(gap).from() < to) return new Detection(Status.UNKNOWN, null, null, List.of());
            missed++;
            return new Detection(Status.MISSED, null, null, source.explainMiss(policy, from, to));
        }

        private static <T> int firstEndingAfter(List<T> ranges, java.util.function.ToLongFunction<T> end, long from) {
            int lo = 0;
            int hi = ranges.size();
            while (lo < hi) {
                int mid = (lo + hi) >>> 1;
                if (end.applyAsLong(ranges.get(mid)) <= from) lo = mid + 1;
                else hi = mid;
            }
            return lo;
        }

        PolicyResult result(boolean labeled) {
            long firing = 0;
            int unmatched = 0;
            var alerts = new ArrayList<Alert>();
            for (int i = 0; i < timeline.alerts().size(); i++) {
                var page = timeline.alerts().get(i);
                if (labels.get(i).isEmpty()) unmatched++;
                firing += page.to() - page.from();
                alerts.add(new Alert(i + 1, iso(page.from()), iso(page.to()), page.reason(),
                        labels.get(i), page.evidence()));
            }
            long unknown = timeline.unknown().stream().mapToLong(g -> g.to() - g.from()).sum();
            var gaps = timeline.unknown().stream().map(g -> new Range(iso(g.from()), iso(g.to()))).toList();
            var summary = new Summary(alerts.size(), firing, unknown, labeled ? unmatched : null,
                    labeled ? detected : null, labeled ? missed : null, maxDelay);
            return new PolicyResult(policy.name(), policy.rules(), summary, alerts, gaps);
        }
    }
}
