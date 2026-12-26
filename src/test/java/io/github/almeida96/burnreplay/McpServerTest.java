package io.github.almeida96.burnreplay;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class McpServerTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String INIT = """
            {"jsonrpc":"2.0","id":"init","method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"test","version":"1"}}}
            """;
    private static final String READY = """
            {"jsonrpc":"2.0","method":"notifications/initialized"}
            """;
    private static final String LIST = """
            {"jsonrpc":"2.0","id":1,"method":"tools/list"}
            """;

    private static ObjectNode report() throws IOException {
        return (ObjectNode) JSON.readTree("""
                {"schemaVersion":1,"service":"checkout","sloPercent":99.9,
                 "data":{"start":"2026-06-01T00:00:00Z","end":"2026-06-01T06:00:00Z","missingMinutes":10},
                 "baseline":{
                   "name":"Current",
                   "rules":[{"id":"fast","longMinutes":60,"shortMinutes":5,"threshold":14.4}],
                   "summary":{"alertCount":3,"unmatchedAlerts":2},
                   "unknown":[{"start":"2026-06-01T00:00:00Z","end":"2026-06-01T01:00:00Z"}],
                   "alerts":[
                     {"index":1,"start":"2026-06-01T01:15:00Z","end":"2026-06-01T01:30:00Z",
                      "reason":"CLEARED","incidentIds":["inc-1"],
                      "evidence":[{"ruleId":"fast","shortWindow":{"burnRate":44.0},"longWindow":{"burnRate":16.0}}]},
                     {"index":2,"start":"2026-06-01T03:10:00Z","end":"2026-06-01T03:16:00Z",
                      "reason":"DATA_GAP","incidentIds":[],"evidence":[{"ruleId":"fast"}]},
                     {"index":3,"start":"2026-06-01T05:45:00Z","end":"2026-06-01T06:00:00Z",
                      "reason":"END_OF_INPUT","incidentIds":[],"evidence":[{"ruleId":"fast"}]}
                   ]},
                 "candidate":{"name":"Trial","rules":[{"id":"slow","threshold":20.0}],
                              "summary":{"alertCount":0},"alerts":[],"unknown":[]},
                 "incidents":[{"id":"inc-1","start":"2026-06-01T01:12:00Z","end":"2026-06-01T01:25:00Z",
                   "baseline":{"status":"DETECTED","delayMinutes":3,"alertIndex":1},
                   "candidate":{"status":"MISSED","delayMinutes":null,"alertIndex":null},"change":"LOST"}],
                 "comparison":{"alertDelta":-3,"lost":1}}
                """);
    }

    private static String call(String name, String arguments) {
        return """
                {"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"%s","arguments":%s}}
                """.formatted(name, arguments);
    }

    private static List<JsonNode> exchange(JsonNode report, String messages) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        new McpServer(report).serve(new ByteArrayInputStream(messages.getBytes(StandardCharsets.UTF_8)), output);
        List<JsonNode> replies = new ArrayList<>();
        for (String line : output.toString(StandardCharsets.UTF_8).lines().toList()) {
            replies.add(JSON.readTree(line));
        }
        return replies;
    }

    private static JsonNode payload(JsonNode response) throws IOException {
        JsonNode result = response.required("result");
        assertFalse(result.required("isError").booleanValue());
        JsonNode structured = result.required("structuredContent");
        assertEquals(structured, JSON.readTree(result.at("/content/0/text").textValue()));
        return structured;
    }

    @Test void requiresHandshakeAndNegotiatesKnownAndUnknownVersions() throws IOException {
        var replies = exchange(report(), LIST + INIT + LIST + READY + LIST + INIT);
        assertEquals(5, replies.size());
        assertEquals(-32600, replies.get(0).at("/error/code").intValue());
        assertEquals("init", replies.get(1).path("id").textValue());
        assertEquals("2025-11-25", replies.get(1).at("/result/protocolVersion").textValue());
        assertEquals(-32600, replies.get(2).at("/error/code").intValue());
        var tools = replies.get(3).at("/result/tools");
        assertEquals("burnreplay", replies.get(1).at("/result/serverInfo/name").textValue());
        assertEquals(5, tools.size());
        var names = new HashSet<String>();
        for (var tool : tools) {
            names.add(tool.required("name").textValue());
            assertTrue(tool.at("/annotations/readOnlyHint").booleanValue());
            assertFalse(tool.at("/inputSchema/additionalProperties").booleanValue());
        }
        assertEquals(Set.of("replay_summary", "list_incidents", "inspect_incident", "list_alerts", "explain_alert"), names);
        assertEquals(-32600, replies.get(4).at("/error/code").intValue());
        var fallback = exchange(report(), INIT.replace("2025-11-25", "unknown"));
        assertEquals("2025-11-25", fallback.get(0).at("/result/protocolVersion").textValue());
        var legacy = exchange(report(), INIT.replace("2025-11-25", "2025-03-26") + READY + call("replay_summary", "{}"));
        assertEquals("2025-03-26", legacy.get(0).at("/result/protocolVersion").textValue());
        assertFalse(legacy.get(1).path("result").has("structuredContent"));
        assertTrue(legacy.get(1).at("/result/content/0/text").isTextual());
    }

    @Test void summaryIncludesBothPoliciesWithoutBulkDetails() throws IOException {
        var original = report();
        var replies = exchange(original, INIT + READY + call("replay_summary", "{}")
                + call("inspect_incident", "{\"id\":\"inc-1\"}")
                + call("explain_alert", "{\"policy\":\"baseline\",\"index\":1}"));
        var summary = payload(replies.get(1));
        var expected = original.deepCopy();
        expected.remove("incidents");
        expected.put("incidentCount", 1);
        for (String policy : List.of("baseline", "candidate")) {
            ((ObjectNode) expected.required(policy)).remove(List.of("alerts", "unknown"));
        }
        assertEquals(expected, summary);
        assertEquals(original.at("/incidents/0"), payload(replies.get(2)));
        var explanation = payload(replies.get(3));
        assertEquals("baseline", explanation.required("policy").textValue());
        assertEquals("Current", explanation.required("name").textValue());
        assertEquals(99.9, explanation.required("sloPercent").doubleValue());
        assertEquals(original.at("/baseline/rules"), explanation.required("rules"));
        assertEquals(original.at("/baseline/alerts/0"), explanation.required("alert"));
        assertEquals(report(), original);
    }

    @Test void filteredPagesKeepOriginalPolicyIndicesForEvidenceLookup() throws IOException {
        var replies = exchange(report(), INIT + READY
                + call("list_alerts", "{\"policy\":\"baseline\",\"unmatchedOnly\":true,\"limit\":1}")
                + call("list_alerts", "{\"policy\":\"baseline\",\"unmatchedOnly\":true,\"limit\":1,\"offset\":1}")
                + call("explain_alert", "{\"policy\":\"baseline\",\"index\":2}")
                + call("list_alerts", "{\"policy\":\"baseline\",\"offset\":2147483647}")
                + call("list_alerts", "{\"policy\":\"candidate\"}"));
        var first = payload(replies.get(1));
        assertEquals(2, first.required("total").intValue());
        assertEquals(1, first.required("nextOffset").intValue());
        assertEquals(1, first.required("alerts").size());
        assertEquals(2, first.at("/alerts/0/index").intValue());
        assertTrue(first.at("/alerts/0/incidentIds").isEmpty());
        assertTrue(first.at("/alerts/0/evidence").isMissingNode());
        assertTrue(first.required("hasIncidentLabels").booleanValue());
        var second = payload(replies.get(2));
        assertEquals(3, second.at("/alerts/0/index").intValue());
        assertTrue(second.required("nextOffset").isNull());
        assertEquals(report().at("/baseline/alerts/1"), payload(replies.get(3)).required("alert"));
        assertTrue(payload(replies.get(4)).required("alerts").isEmpty());
        assertTrue(payload(replies.get(4)).required("nextOffset").isNull());
        assertEquals(0, payload(replies.get(5)).required("total").intValue());
    }

    @Test void incidentPagesIncludeMissesInReportOrderAndKeepEvidenceForInspection() throws IOException {
        var input = report();
        var lost = input.required("incidents").required(0);
        var labels = input.putArray("incidents");
        var missed = labels.addObject().put("id", "z").put("change", "UNCHANGED")
                .put("start", "2026-06-01T01:03:00Z").put("end", "2026-06-01T01:05:00Z");
        missed.putObject("baseline").put("status", "MISSED");
        missed.putObject("candidate").put("status", "MISSED").putArray("misses")
                .addObject().put("ruleId", "slow").put("peakPairedBurnRate", 17.4).put("threshold", 20);
        labels.add(lost);
        labels.add(missed.deepCopy().put("id", "a")
                .put("start", "2026-06-01T02:03:00Z").put("end", "2026-06-01T02:05:00Z"));
        var replies = exchange(input, INIT + READY
                + call("list_incidents", "{}")
                + call("list_incidents", "{\"change\":\"UNCHANGED\",\"limit\":1}")
                + call("list_incidents", "{\"change\":\"UNCHANGED\",\"limit\":1,\"offset\":1}")
                + call("inspect_incident", "{\"id\":\"z\"}")
                + call("list_incidents", "{\"change\":\"GAINED\"}")
                + call("list_incidents", "{\"offset\":2147483647}"));
        var all = payload(replies.get(1));
        assertEquals(3, all.required("total").intValue());
        assertEquals("inc-1", all.at("/incidents/1/id").textValue());
        assertFalse(all.has("nextOffset"));
        assertEquals(JSON.readTree("""
                {"total":2,"nextOffset":1,"incidents":[{"id":"z","start":"2026-06-01T01:03:00Z",
                 "end":"2026-06-01T01:05:00Z","change":"UNCHANGED"}]}
                """), payload(replies.get(2)));
        var last = payload(replies.get(3));
        assertFalse(last.has("nextOffset"));
        assertEquals("a", last.at("/incidents/0/id").textValue());
        assertEquals(missed, payload(replies.get(4)));
        assertEquals(JSON.readTree("{\"total\":0,\"incidents\":[]}"), payload(replies.get(5)));
        assertEquals(JSON.readTree("{\"total\":3,\"incidents\":[]}"), payload(replies.get(6)));
    }

    @Test void avoidsClaimingUnmatchedAlertsWithoutLabels() throws IOException {
        var input = report();
        input.putArray("incidents");
        ((ObjectNode) input.at("/baseline/alerts/0")).putArray("incidentIds");
        ((ObjectNode) input.at("/baseline/summary")).putNull("unmatchedAlerts");
        var replies = exchange(input, INIT + READY
                + call("list_alerts", "{\"policy\":\"baseline\",\"unmatchedOnly\":true}")
                + call("inspect_incident", "{\"id\":\"inc-1\"}")
                + call("list_alerts", "{\"policy\":\"baseline\"}")
                + call("replay_summary", "{}")
                + call("list_incidents", "{}"));
        for (int i : List.of(1, 2)) {
            assertTrue(replies.get(i).at("/result/isError").booleanValue());
            assertTrue(replies.get(i).at("/result/content/0/text").textValue().contains("incident labels"));
        }
        var page = payload(replies.get(3));
        assertFalse(page.required("hasIncidentLabels").booleanValue());
        assertEquals(3, page.required("total").intValue());
        assertTrue(payload(replies.get(4)).at("/baseline/summary/unmatchedAlerts").isNull());
        assertEquals(JSON.readTree("{\"total\":0,\"incidents\":[]}"), payload(replies.get(5)));
    }

    @Test void defaultsToTwentyFiveAlertsPerPage() throws IOException {
        var input = report();
        var alerts = ((ObjectNode) input.required("candidate")).putArray("alerts");
        for (int i = 1; i <= 26; i++) {
            alerts.add(input.at("/baseline/alerts/0").<ObjectNode>deepCopy().put("index", i));
        }
        var replies = exchange(input, INIT + READY + call("list_alerts", "{\"policy\":\"candidate\"}"));
        var page = payload(replies.get(1));
        assertEquals(25, page.required("alerts").size());
        assertEquals(25, page.required("nextOffset").intValue());
        assertEquals(26, page.required("total").intValue());
    }

    @Test void rejectsBadArgumentsWithoutClosingTheConnection() throws IOException {
        var requests = new StringBuilder(INIT + READY);
        for (String args : List.of("{}", "[]", "{\"policy\":null}", "{\"policy\":\"Baseline\"}",
                "{\"policy\":\"baseline\",\"unmatchedOnly\":\"false\"}", "{\"policy\":\"baseline\",\"offset\":-1}",
                "{\"policy\":\"baseline\",\"offset\":null}", "{\"policy\":\"baseline\",\"limit\":101}",
                "{\"policy\":\"candidate\",\"limit\":0}", "{\"policy\":\"baseline\",\"path\":\"other.json\"}")) {
            requests.append(call("list_alerts", args));
        }
        for (String args : List.of("{}", "{\"id\":false}", "{\"id\":\"\"}", "{\"id\":\"unknown\"}")) {
            requests.append(call("inspect_incident", args));
        }
        for (String args : List.of("{\"change\":\"lost\"}", "{\"change\":null}", "{\"change\":1}",
                "{\"limit\":101}", "{\"offset\":-1}", "{\"policy\":\"candidate\"}")) {
            requests.append(call("list_incidents", args));
        }
        for (String args : List.of("{}", "{\"policy\":\"candidate\",\"index\":1}", "{\"index\":1}",
                "{\"policy\":\"baseline\",\"index\":0}", "{\"policy\":\"baseline\",\"index\":4294967297}",
                "{\"policy\":\"baseline\",\"index\":\"1\"}", "{\"policy\":\"baseline\",\"index\":1.5}")) {
            requests.append(call("explain_alert", args));
        }
        requests.append(call("replay_summary", "{\"path\":\"other.json\"}"));
        requests.append(call("replay_summary", "{}"));
        var replies = exchange(report(), requests.toString());
        assertEquals(requests.toString().lines().count() - 1, replies.size());
        for (int i = 1; i < replies.size() - 1; i++) {
            assertTrue(replies.get(i).at("/result/isError").booleanValue(), replies.get(i).toString());
        }
        assertEquals(report().required("comparison"), payload(replies.get(replies.size() - 1)).required("comparison"));
    }

    @Test void recoversAfterMalformedOversizedAndDuplicateKeyMessages() throws IOException {
        var replies = exchange(report(), INIT + READY + "?\n" + "x".repeat(McpServer.MAX_FRAME_BYTES + 1)
                + "\n{\"method\":\"ping\",\"method\":\"ping\"}\n"
                + "{\"jsonrpc\":\"2.0\",\"id\":15,\"method\":\"ping\"}");
        assertEquals(5, replies.size());
        for (int i = 1; i <= 3; i++) assertEquals(-32700, replies.get(i).at("/error/code").intValue());
        assertEquals(15, replies.get(4).path("id").intValue());
        assertTrue(replies.get(4).path("result").isObject());
    }

    @Test void boundsResponseAndAllowsAnotherQuery() throws IOException {
        var giant = report();
        ((ObjectNode) giant.at("/baseline/alerts/0")).put("detail", "x".repeat(300_000));
        var replies = exchange(giant, INIT + READY + call("explain_alert", "{\"policy\":\"baseline\",\"index\":1}")
                + call("replay_summary", "{}"));
        assertTrue(replies.get(1).at("/result/isError").booleanValue());
        assertEquals("checkout", payload(replies.get(2)).required("service").textValue());
    }
}
