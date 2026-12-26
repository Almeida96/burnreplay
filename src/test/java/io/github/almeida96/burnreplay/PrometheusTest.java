package io.github.almeida96.burnreplay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PrometheusTest {
    @TempDir Path dir;

    private static String matrix(String values) {
        return """
                {"status":"success","data":{"resultType":"matrix",
                "result":[{"metric":{},"values":[%s]}]}}
                """.formatted(values);
    }

    private List<Bucket> read(String total, String failed) throws IOException {
        return Prometheus.read(Files.writeString(dir.resolve("total.json"), total),
                Files.writeString(dir.resolve("errors.json"), failed));
    }

    @Test
    void usesMinuteStartsAndPreservesSharedHolesAndExplicitZeroes() throws IOException {
        String total = """
                {"data":{"result":[{"values":[[60.0,"4.000"],[180,"1e9"],[240,"0"]],
                   "metric":{"service":"checkout"}}],"stats":{"samples":{"totalQueryableSamples":30}},
                   "resultType":"matrix"},"warnings":[],"status":"success"}
                """;
        String failed = matrix("[60,\"2\"],[180,\"0\"],[240,\"0\"]");
        assertEquals(List.of(new Bucket(0, 4, 2), new Bucket(2, 1_000_000_000, 0), new Bucket(3, 0, 0)),
                read(total, failed));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "[60,\"0\"],[120,\"0\"]",
            "[60,\"0\"],[180,\"0\"],[240,\"0\"]",
            "[60,\"0\"]",
            "[60,\"0\"],[60,\"0\"]",
            "[180,\"0\"],[60,\"0\"]"
    })
    void refusesUnpairedOrReorderedSamplesOnEitherSide(String values) {
        String full = matrix("[60,\"2\"],[180,\"2\"]");
        String other = matrix(values);
        assertThrows(IllegalArgumentException.class, () -> read(full, other));
        assertThrows(IllegalArgumentException.class, () -> read(other, matrix("[60,\"0\"],[180,\"0\"]")));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "[61,\"1\"]", "[60.000000000000000000001,\"1\"]", "[\"60\",\"1\"]",
            "[60,1]", "[60,\"1\",2]", "[60]", "[]", "null", "[60,null]",
            "[60,\"NaN\"]", "[60,\"+Inf\"]", "[60,\"-1\"]", "[60,\"1000000001\"]",
            "[60,\"1.00000000000000000001\"]", "[60,\"1e-2147483647\"]", "[60,\" \"]"
    })
    void rejectsBadSampleEvenInTwoIdenticalFiles(String value) {
        assertThrows(IllegalArgumentException.class, () -> read(matrix(value), matrix(value)));
    }

    @Test
    void checksCalendarAndDenominator() {
        String one = matrix("[60,\"1\"]");
        assertThrows(IllegalArgumentException.class, () -> read(one, matrix("[60,\"2\"]")));
        for (String row : List.of("[0,\"1\"]", "[1735689600000,\"1\"]")) {
            assertThrows(IllegalArgumentException.class, () -> read(matrix(row), matrix(row)));
        }
    }

    @Test
    void requiresOneSuccessfulMatrixWithoutWarningsOrHistograms() {
        String valid = matrix("[60,\"1\"]");
        for (String response : List.of(
                "", "{", valid + valid, matrix(""), valid.replace("success", "error"),
                valid.replace("matrix", "vector"), valid.replace("\"status\":", "\"warnings\":[\"partial\"],\"status\":"),
                valid.replace("\"metric\":{}", "\"histograms\":[[1,{}]]"),
                valid.replace("\"values\":", "\"values\":[],\"values\":"),
                valid.replace("\"metric\":{}", "\"values\":[[60,\"0\"]]},{\"metric\":{}"))) {
            var error = assertThrows(IllegalArgumentException.class, () -> read(valid, response));
            assertTrue(error.getMessage().contains("errors"), error::getMessage);
        }
    }

    @Test
    void refusesMoreThanOneYearOfMinuteCounts() throws IOException {
        Path path = dir.resolve("large.json");
        try (var out = Files.newBufferedWriter(path)) {
            out.write("{\"status\":\"success\",\"data\":{\"resultType\":\"matrix\",\"result\":[{\"values\":[");
            for (int minute = 1; minute <= 525_601; minute++) {
                if (minute > 1) out.write(',');
                out.write("[" + (60L * minute) + ",\"1\"]");
            }
            out.write("]}]}}");
        }
        var error = assertThrows(IllegalArgumentException.class, () -> Prometheus.read(path, path));
        assertTrue(error.getMessage().contains("525600"), error::getMessage);
    }
}
