package io.github.almeida96.burnreplay;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class MainTest {
    @TempDir Path folder;

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    private int run(String... args) {
        return Main.run(args, new ByteArrayInputStream(new byte[0]), out, new PrintStream(err));
    }

    private int replay(Path config, String gate) {
        return run("replay", "--csv", "examples/minutes.csv", "--config", config.toString(),
                "--gate", gate, "--out", folder.resolve("run").toString());
    }

    @Test void gateFailsAfterWritingIdenticalEvidenceToBothFormats() throws IOException {
        assertEquals(2, replay(Path.of("examples/policy.json"), "1"));
        assertTrue(out.toString().contains("issuer-declines  LOST"));
        byte[] json = Files.readAllBytes(folder.resolve("run/report.json"));
        String html = Files.readString(folder.resolve("run/report.html"));
        var embedded = Pattern.compile("atob\\(\"([A-Za-z0-9+/=]+)\"\\)").matcher(html);
        assertTrue(embedded.find());
        assertArrayEquals(json, Base64.getDecoder().decode(embedded.group(1)));
        assertEquals(1, replay(Path.of("examples/revised.json"), "1"));
        assertArrayEquals(json, Files.readAllBytes(folder.resolve("run/report.json")));
    }

    @Test void oneMinuteToleranceAcceptsTheRevisedPolicy() throws IOException {
        assertEquals(0, replay(Path.of("examples/revised.json"), "1"));
        assertTrue(out.toString().contains("PASS"));
        var report = Input.JSON.readValue(folder.resolve("run/report.json").toFile(), Report.class);
        assertEquals(-2, report.comparison().alertDelta());
        assertEquals(3, report.candidate().summary().detectedIncidents());
        assertEquals(3, report.comparison().slower());
    }

    @Test void missingLabelsProduceAnInconclusiveGateAndServiceTextIsEmbeddedAsData() throws IOException {
        var policy = Input.JSON.readTree(Path.of("examples/policy.json").toFile());
        var root = (com.fasterxml.jackson.databind.node.ObjectNode) policy;
        root.remove("incidents");
        String label = "</script><strong>store</strong>";
        root.put("service", label);
        Path config = Files.writeString(folder.resolve("unlabeled.json"), root.toString());
        assertEquals(3, replay(config, "1"));
        assertFalse(Files.readString(folder.resolve("run/report.html")).contains(label));
        assertTrue(Files.readString(folder.resolve("run/report.json")).contains(label));
    }

    @Test void badOptionsDoNotWriteOutput() {
        assertEquals(1, replay(Path.of("examples/policy.json"), "-1"));
        assertEquals(1, run("replay", "--out", "out", "--out", "again"));
        assertEquals(1, run("replay", "--csv", "a", "--errors", "b", "--out", "out"));
        assertEquals(1, run("replay", "--confg", "x"));
        assertEquals(1, run("mcp", "--report"));
        assertEquals("", out.toString(StandardCharsets.UTF_8));
        assertFalse(Files.exists(folder.resolve("run")));
    }

    @Test void mcpRejectsAnUnrelatedJsonFileBeforeWritingToStdout() {
        assertEquals(1, run("mcp", "--report", "examples/policy.json"));
        assertEquals(0, out.size());
        assertTrue(err.size() > 0);
    }
}
