package io.github.almeida96.burnreplay;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Merge two ordered query_range exports without building either JSON tree in memory. */
final class Prometheus {
    private static final int MAX_ROWS = 525_600;
    private static final int MAX_BYTES = 32 * 1024 * 1024;
    private static final JsonFactory JSON = JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .streamReadConstraints(StreamReadConstraints.builder()
                    .maxNestingDepth(24).maxNameLength(256).maxNumberLength(64).maxStringLength(4096)
                    .maxDocumentLength(MAX_BYTES).maxTokenCount(4L * MAX_ROWS + 8192).build())
            .build();

    private Prometheus() {}

    static List<Bucket> read(Path requests, Path errors) throws IOException {
        List<Bucket> buckets = new ArrayList<>();
        parse(requests, "requests", (index, minute, count) -> buckets.add(new Bucket(minute, count, 0)));
        int matched = parse(errors, "errors", (index, minute, count) -> {
            if (index >= buckets.size() || buckets.get(index).minute() != minute) {
                throw new IllegalArgumentException("timestamps differ at sample " + (index + 1));
            }
            buckets.set(index, new Bucket(minute, buckets.get(index).requests(), count));
        });
        require(matched == buckets.size(), "Prometheus errors export ends before the requests export");
        return buckets;
    }

    @FunctionalInterface
    private interface Sample {
        void accept(int index, long minute, long count);
    }

    private static int parse(Path file, String kind, Sample sample) throws IOException {
        try {
            require(Files.isRegularFile(file), "expected a regular JSON file");
            require(Files.size(file) <= MAX_BYTES, "file exceeds 32 MiB");
            try (var stream = Files.newInputStream(file); var parser = JSON.createParser(stream)) {
                require(parser.nextToken() == JsonToken.START_OBJECT, "expected a query_range response");
                boolean success = false;
                int rows = 0;
                while (parser.nextToken() != JsonToken.END_OBJECT) {
                    String key = parser.currentName();
                    JsonToken type = parser.nextToken();
                    switch (key) {
                        case "status" -> {
                            require(type == JsonToken.VALUE_STRING && "success".equals(parser.getText()),
                                    "query failed");
                            success = true;
                        }
                        case "data" -> rows = matrix(parser, sample);
                        case "warnings" -> require(type == JsonToken.START_ARRAY && parser.nextToken() == JsonToken.END_ARRAY,
                                "resolve query warnings before replay");
                        default -> parser.skipChildren();
                    }
                }
                require(success && rows > 0, "expected a successful response with samples");
                require(parser.nextToken() == null, "unexpected data after response");
                return rows;
            }
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Prometheus " + kind + " export has invalid or oversized JSON", e);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Prometheus " + kind + " export: " + e.getMessage(), e);
        }
    }

    private static int matrix(JsonParser parser, Sample sample) throws IOException {
        require(parser.currentToken() == JsonToken.START_OBJECT, "expected a data object");
        boolean matrix = false;
        int rows = 0;
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            String key = parser.currentName();
            JsonToken type = parser.nextToken();
            switch (key) {
                case "resultType" -> {
                    require(type == JsonToken.VALUE_STRING && "matrix".equals(parser.getText()), "expected a matrix");
                    matrix = true;
                }
                case "result" -> {
                    require(type == JsonToken.START_ARRAY && parser.nextToken() == JsonToken.START_OBJECT,
                            "expected one aggregated series");
                    rows = series(parser, sample);
                    require(parser.nextToken() == JsonToken.END_ARRAY, "aggregate to a single series in PromQL");
                }
                default -> parser.skipChildren();
            }
        }
        require(matrix, "missing matrix result type");
        return rows;
    }

    private static int series(JsonParser parser, Sample sample) throws IOException {
        int rows = 0;
        long previous = Long.MIN_VALUE;
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            String key = parser.currentName();
            JsonToken type = parser.nextToken();
            if ("histograms".equals(key) || "histogram".equals(key)) {
                throw new IllegalArgumentException("native histograms are unsupported");
            }
            if (!"values".equals(key)) {
                parser.skipChildren();
                continue;
            }
            require(type == JsonToken.START_ARRAY, "expected a values array");
            while (parser.nextToken() != JsonToken.END_ARRAY) {
                require(rows < MAX_ROWS, "more than 525600 samples");
                require(parser.currentToken() == JsonToken.START_ARRAY && parser.nextToken().isNumeric(),
                        "expected [Unix seconds, \"count\"]");
                long end = integer(parser.getText(), "Unix timestamp");
                require(end % 60 == 0, "timestamps must land on minute boundaries in seconds");
                require(end > previous, "timestamps must be unique and strictly increasing");
                require(parser.nextToken() == JsonToken.VALUE_STRING, "expected a quoted count");
                long count = integer(parser.getText(), "count");
                require(parser.nextToken() == JsonToken.END_ARRAY, "expected two fields per sample");
                // PromQL evaluates the preceding minute. BurnReplay indexes its beginning.
                sample.accept(rows++, end / 60 - 1, count);
                previous = end;
            }
        }
        return rows;
    }

    private static long integer(String text, String field) {
        try {
            if (text.length() <= 64) {
                // Parsing as double could silently round a fractional count or move a timestamp.
                BigDecimal value = new BigDecimal(text);
                if (value.scale() >= -64 && value.scale() <= 64) return value.longValueExact();
            }
        } catch (NumberFormatException | ArithmeticException ignored) {
            // Non-finite, fractional or out of range.
        }
        throw new IllegalArgumentException("expected a finite whole " + field);
    }

    private static void require(boolean valid, String message) {
        if (!valid) throw new IllegalArgumentException(message);
    }
}
