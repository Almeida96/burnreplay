package io.github.almeida96.burnreplay;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

final class Input {
    static final JsonMapper JSON = JsonMapper.builder(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(32)
                    .maxStringLength(1024).maxNumberLength(64).build()).build())
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private Input() {}

    static Config config(Path path) throws IOException {
        Config.check(Files.size(path) <= 2 * 1024 * 1024, "Config exceeds 2 MiB");
        try {
            Config config = JSON.readValue(Files.readString(path), Config.class);
            Config.check(config != null, "Empty configuration");
            return config;
        } catch (JsonProcessingException ex) {
            throw new IllegalArgumentException("Invalid configuration. " + ex.getOriginalMessage(), ex);
        }
    }

    static List<Bucket> csv(Path path) throws IOException {
        Config.check(Files.size(path) <= 48 * 1024 * 1024, "CSV exceeds 48 MiB");
        try (var in = Files.newBufferedReader(path)) {
            String header = in.readLine();
            Config.check("timestamp,requests,errors".equals(header) ||
                    "\uFEFFtimestamp,requests,errors".equals(header), "Expected header timestamp,requests,errors");
            List<Bucket> rows = new ArrayList<>();
            String line;
            while ((line = in.readLine()) != null) {
                try {
                    Config.check(rows.size() < 525600, "More than 525600 rows");
                    Config.check(line.length() <= 96, "Row exceeds 96 characters");
                    String[] pieces = line.split(",", -1);
                    Config.check(pieces.length == 3, "Expected three columns");
                    var bucket = new Bucket(Config.minute(pieces[0]), count(pieces[1]), count(pieces[2]));
                    if (!rows.isEmpty()) Config.check(bucket.minute() > rows.get(rows.size() - 1).minute(),
                            "Duplicate or out-of-order timestamp");
                    rows.add(bucket);
                } catch (IllegalArgumentException e) {
                    throw new IllegalArgumentException("CSV line " + (rows.size() + 2) + ". " + e.getMessage(), e);
                }
            }
            Config.check(!rows.isEmpty(), "CSV contains no minutes");
            return rows;
        }
    }

    private static long count(String field) {
        Config.check(!field.isEmpty() && field.length() <= 10 && field.chars().allMatch(c -> c >= '0' && c <= '9'),
                "Expected unsigned integer count");
        return Long.parseLong(field);
    }
}
