package io.github.almeida96.burnreplay;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

class InputTest {
    @TempDir Path folder;

    @Test void normalizesTimeZonesBeforeCheckingOrdering() throws IOException {
        Path file = Files.writeString(folder.resolve("t.csv"), "\uFEFFtimestamp,requests,errors\r\n"
                + "2026-04-15T07:00:00+01:00,10,2\r\n2026-04-15T06:01Z,1,0\r\n");
        var samples = Input.csv(file);
        assertEquals(1, samples.get(1).minute() - samples.get(0).minute());
        Files.writeString(file, "2026-04-15T04:01:00-02:00,10,2", java.nio.file.StandardOpenOption.APPEND);
        assertTrue(assertThrows(IllegalArgumentException.class, () -> Input.csv(file)).getMessage().contains("line 4"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "bad,1,0", "1970-01-01T01:00,1,0", "1970-01-01T01:00:01Z,1,0",
            "1970-01-01T01:00Z,1,2", "1970-01-01T01:00Z,1,-1", "1970-01-01T01:00Z,1.5,0",
            "1970-01-01T01:00Z,1000000001,0", "1970-01-01T01:00Z,2,0,", "1969-12-31T23:59Z,1,1"})
    void badCsv(String row) throws IOException {
        var file = Files.writeString(folder.resolve("t.csv"), "timestamp,requests,errors\n" + row);
        assertThrows(IllegalArgumentException.class, () -> Input.csv(file));
    }

    @ParameterizedTest
    @ValueSource(strings = {"100", "0", "-1", "1e-1000000", "99.99999", "\"99.9\"", "null", "98,\"typo\":1",
            "98,\"sloPercent\":99.9", "NaN"})
    void invalidConfigIsNeverSilentlyAccepted(String replacement) throws IOException {
        String source = Files.readString(Path.of("examples/policy.json")).replace("99.9", replacement);
        Path file = Files.writeString(folder.resolve("config.json"), source);
        assertThrows(IllegalArgumentException.class, () -> Input.config(file));
    }

    @Test void failOnBadRulesOrIds() throws IOException {
        String source = Files.readString(Path.of("examples/policy.json"));
        for (String bad : new String[] {source.replace("issuer-declines", "checkout-timeouts"),
                source.replace("sustained", "rapid"), source.replace("14.4", "0"),
                source.replace("\"holdMinutes\":2", "\"holdMinutes\":1.5"),
                source.replace("\"longMinutes\":30", "\"longMinutes\":5")}) {
            var file = Files.writeString(folder.resolve("policy.json"), bad);
            assertThrows(IllegalArgumentException.class, () -> Input.config(file));
        }
    }
}
