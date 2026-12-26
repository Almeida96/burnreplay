package io.github.almeida96.burnreplay;

import java.math.BigDecimal;
import java.util.List;

record Report(int schemaVersion, String service, BigDecimal sloPercent, Timeline.Data data,
              PolicyResult baseline, PolicyResult candidate, List<IncidentResult> incidents, Comparison comparison) {
    record PolicyResult(String name, List<Config.Rule> rules, Summary summary, List<Alert> alerts, List<Range> unknown) {}
    record Summary(int alertCount, long firingMinutes, long unknownMinutes, Integer unmatchedAlerts,
                   Integer detectedIncidents, Integer missedIncidents, Long maxDelayMinutes) {}
    record Alert(int index, String start, String end, String reason, List<String> incidentIds,
                 List<Timeline.Evidence> evidence) {}
    record Range(String start, String end) {}
    enum Status { DETECTED, MISSED, UNKNOWN }
    record Detection(Status status, Long delayMinutes, Integer alertIndex, List<Timeline.Miss> misses) {}
    enum Change { FASTER, SLOWER, UNCHANGED, GAINED, LOST, INCONCLUSIVE }
    record IncidentResult(String id, String start, String end, Detection baseline, Detection candidate, Change change) {}
    record Comparison(int alertDelta, long firingMinutesDelta, int gained, int lost, int faster,
                      int slower, int inconclusive) {}

    int gate(int tolerance) {
        if (incidents.isEmpty()) return 3;
        for (var row : incidents) {
            if (row.change == Change.LOST || row.change == Change.SLOWER &&
                    row.candidate.delayMinutes - row.baseline.delayMinutes > tolerance) return 2;
        }
        return comparison.inconclusive > 0 ? 3 : 0;
    }
}
