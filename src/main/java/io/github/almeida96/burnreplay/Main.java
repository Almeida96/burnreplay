package io.github.almeida96.burnreplay;

import com.fasterxml.jackson.databind.DeserializationFeature;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import static io.github.almeida96.burnreplay.Config.check;

public final class Main {
    private static final String USAGE = """
            BurnReplay 0.1.0
              burnreplay replay --csv minutes.csv --config policy.json --out results [--gate MINUTES]
              burnreplay replay --requests total.json --errors failed.json --config policy.json --out results [--gate MINUTES]
              burnreplay mcp --report results/report.json

            Use a fresh output directory. --gate sets the maximum allowed increase in detection delay.
            Exit 0 completed, 1 invalid input or I/O, 2 lost or late detection, 3 inconclusive gate.
            """;

    private Main() {}

    public static void main(String[] args) {
        int status = run(args, System.in, System.out, System.err);
        if (status != 0) System.exit(status);
    }

    static int run(String[] args, InputStream in, OutputStream out, PrintStream err) {
        try {
            if (args.length == 0 || args.length == 1 && args[0].equals("--help")) {
                out.write(USAGE.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                return 0;
            }
            if (args[0].equals("mcp")) {
                Map<String, String> flags = parse(args, Set.of("--report"));
                Path file = required(flags, "--report");
                check(Files.isRegularFile(file) && Files.size(file) <= Exports.MAX_BYTES, "Expected report.json up to 64 MiB");
                Report report = Input.JSON.readerFor(Report.class)
                        .with(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES).readValue(file.toFile());
                check(report != null && report.schemaVersion() == 1, "Expected a BurnReplay v1 report");
                new McpServer(Input.JSON.valueToTree(report)).serve(in, out);
                return 0;
            }
            check(args[0].equals("replay"), "Unknown command. See --help.");
            var flags = parse(args, Set.of("--csv", "--config", "--out", "--requests", "--errors", "--gate"));
            Path directory = required(flags, "--out");
            boolean csv = flags.containsKey("--csv");
            check(!csv || !(flags.containsKey("--requests") || flags.containsKey("--errors")),
                    "Choose CSV or Prometheus exports");
            Integer tolerance = null;
            if (flags.containsKey("--gate")) {
                check(flags.get("--gate").matches("[0-9]{1,6}"), "--gate expects a nonnegative integer in minutes");
                tolerance = Integer.valueOf(flags.get("--gate"));
            }
            var config = Input.config(required(flags, "--config"));
            var buckets = csv ? Input.csv(required(flags, "--csv"))
                    : Prometheus.read(required(flags, "--requests"), required(flags, "--errors"));
            var report = Replay.run(config, buckets);
            Exports.write(directory, report);
            int status = tolerance == null ? 0 : report.gate(tolerance);
            var console = new PrintStream(out, true, java.nio.charset.StandardCharsets.UTF_8);
            console.printf("%s | %s%% SLO | %d observed minutes, %d missing%n", report.service(), report.sloPercent(),
                    report.data().observedMinutes(), report.data().missingMinutes());
            print(console, report.baseline());
            print(console, report.candidate());
            for (var row : report.incidents()) {
                console.printf("%s  %s  %s -> %s%n", row.id(), row.change(), describe(row.baseline()), describe(row.candidate()));
            }
            console.println("Report written to " + directory.resolve("report.html"));
            if (tolerance != null) {
                String limit = tolerance + (tolerance == 1 ? " minute" : " minutes");
                console.println(switch (status) {
                    case 2 -> "FAIL | lost detection or delay increase above " + limit;
                    case 3 -> "INCONCLUSIVE | missing labels or insufficient evidence";
                    default -> "PASS | no detection regression beyond " + limit;
                });
            }
            return status;
        } catch (IOException | IllegalArgumentException ex) {
            err.println("burnreplay: " + ex.getMessage());
            return 1;
        }
    }

    private static void print(PrintStream out, Report.PolicyResult policy) {
        var s = policy.summary();
        out.printf("%s | %d alerts, %d firing minutes, %d unknown minutes", policy.name(), s.alertCount(),
                s.firingMinutes(), s.unknownMinutes());
        if (s.detectedIncidents() != null) out.printf(", %d detected, %d missed, %d unmatched alerts",
                s.detectedIncidents(), s.missedIncidents(), s.unmatchedAlerts());
        out.println();
    }

    private static String describe(Report.Detection detection) {
        return detection.delayMinutes() == null ? detection.status().name() : detection.delayMinutes() + "m";
    }

    private static Map<String, String> parse(String[] args, Set<String> allowed) {
        var flags = new HashMap<String, String>();
        for (int i = 1; i < args.length; i += 2) {
            String flag = args[i];
            check(allowed.contains(flag), "Unknown flag " + flag);
            check(i + 1 < args.length && !args[i + 1].isBlank() && !args[i + 1].startsWith("--"), "Missing value for " + flag);
            check(flags.putIfAbsent(flag, args[i + 1]) == null, "Repeated flag " + flag);
        }
        return flags;
    }

    private static Path required(Map<String, String> flags, String key) {
        check(flags.containsKey(key), "Missing " + key);
        Path path = Path.of(flags.get(key));
        if (!key.equals("--out")) check(Files.isRegularFile(path), "Expected a file for " + key);
        return path;
    }
}
