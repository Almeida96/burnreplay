package io.github.almeida96.burnreplay;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.HashSet;
import java.util.List;

record Config(String service, BigDecimal sloPercent, Policy baseline, Policy candidate, List<Incident> incidents) {
    Config {
        label(service, "service");
        decimal(sloPercent, 4, "sloPercent");
        check(sloPercent.compareTo(BigDecimal.valueOf(100)) < 0, "sloPercent must be below 100");
        check(baseline != null && candidate != null, "Both baseline and candidate policies are required");
        check(!baseline.name.equals(candidate.name), "Give the two policies distinct names");
        incidents = incidents == null ? List.of() : List.copyOf(incidents);
        check(incidents.size() <= 2000, "At most 2000 incidents are supported");
        var seen = new HashSet<String>();
        for (var incident : incidents) check(seen.add(incident.id), "Duplicate incident ID " + incident.id);
    }

    record Policy(String name, List<Rule> rules) {
        Policy {
            label(name, "policy name");
            check(rules != null && !rules.isEmpty() && rules.size() <= 12, "Expected 1 to 12 rules per policy");
            rules = List.copyOf(rules);
            var seen = new HashSet<String>();
            for (var rule : rules) check(seen.add(rule.id), "Duplicate rule ID " + rule.id);
        }
    }

    record Rule(String id, int shortMinutes, int longMinutes, BigDecimal threshold, long minRequests, int holdMinutes) {
        Rule {
            label(id, "rule ID");
            check(shortMinutes > 0 && shortMinutes < longMinutes && longMinutes <= 10080,
                    "Expected 0 < shortMinutes < longMinutes <= 10080");
            decimal(threshold, 4, "threshold");
            check(threshold.compareTo(BigDecimal.valueOf(1_000_000)) <= 0, "threshold exceeds 1000000");
            check(minRequests > 0 && minRequests <= 1_000_000_000L * shortMinutes,
                    "minRequests must be positive and feasible in the short window");
            check(holdMinutes >= 1 && holdMinutes <= 10080, "holdMinutes must be in 1..10080");
        }
    }

    record Incident(String id, String start, String end) {
        Incident {
            label(id, "incident ID");
            long from = minute(start);
            long to = minute(end);
            check(from < to, "Incident must have positive duration");
            start = iso(from);
            end = iso(to);
        }
    }

    static long minute(String time) {
        check(time != null, "Missing timestamp");
        try {
            var t = OffsetDateTime.parse(time);
            check(t.getSecond() == 0 && t.getNano() == 0 && t.toEpochSecond() % 60 == 0,
                    "Timestamps must be aligned to the minute");
            return t.toEpochSecond() / 60;
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("Expected ISO 8601 timestamp with UTC offset");
        }
    }

    static String iso(long minute) { return Instant.ofEpochSecond(minute * 60).toString(); }

    private static void label(String value, String field) {
        check(value != null && !value.isBlank() && value.length() <= 80 && value.equals(value.strip())
                && value.chars().noneMatch(Character::isISOControl), "Invalid " + field + " (1 to 80 characters)");
    }

    private static void decimal(BigDecimal value, int precision, String field) {
        check(value != null && value.signum() > 0 && value.scale() >= -10 && value.scale() <= precision,
                field + " must be positive with at most " + precision + " decimal places");
    }

    static void check(boolean condition, String message) {
        if (!condition) throw new IllegalArgumentException(message);
    }
}
