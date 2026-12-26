package io.github.almeida96.burnreplay;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** A single MCP connection. The caller owns both streams. */
public final class McpServer {
    static final int MAX_FRAME_BYTES = 64 * 1024;
    private static final String PROTOCOL = "2025-11-25";
    private static final Set<String> SUPPORTED = Set.of(PROTOCOL, "2025-06-18", "2025-03-26");
    private static final ObjectMapper JSON = new ObjectMapper(JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(48).maxTokenCount(8192).build())
            .build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    private static final int MAX_RESPONSE_BYTES = 512 * 1024;
    private static final int DEFAULT_LIMIT = 25;
    private static final int MAX_LIMIT = 100;
    private static final List<String> CHANGES = Arrays.stream(Report.Change.values()).map(Enum::name).toList();

    private final ObjectNode summary;
    private final Map<String, List<JsonNode>> alerts = new HashMap<>();
    private final Map<String, List<JsonNode>> unmatched = new HashMap<>();
    private final Map<String, JsonNode> incidents = new HashMap<>();
    private final List<JsonNode> orderedIncidents = new ArrayList<>();
    private final Map<String, List<JsonNode>> byChange = new HashMap<>();

    private enum State { NEW, INITIALIZING, READY }
    private State state = State.NEW;
    private String negotiatedVersion;

    public McpServer(JsonNode report) {
        summary = select(report, "schemaVersion", "service", "sloPercent", "data", "comparison");
        for (JsonNode incident : report.required("incidents")) {
            incidents.put(incident.required("id").textValue(), incident);
            orderedIncidents.add(incident);
            String change = incident.required("change").textValue();
            byChange.computeIfAbsent(change, ignored -> new ArrayList<>()).add(incident);
        }
        summary.put("incidentCount", incidents.size());
        for (String policy : List.of("baseline", "candidate")) {
            JsonNode run = report.required(policy);
            summary.set(policy, select(run, "name", "rules", "summary"));
            var all = new ArrayList<JsonNode>();
            var unpaired = new ArrayList<JsonNode>();
            for (JsonNode alert : run.required("alerts")) {
                all.add(alert);
                if (!incidents.isEmpty() && alert.required("incidentIds").isEmpty()) unpaired.add(alert);
            }
            alerts.put(policy, all);
            unmatched.put(policy, unpaired);
        }
    }

    private static ObjectNode select(JsonNode node, String... keys) {
        var selection = JSON.createObjectNode();
        for (String key : keys) selection.set(key, node.required(key));
        return selection;
    }

    public void serve(InputStream in, OutputStream out) throws IOException {
        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        boolean oversized = false;
        int count;
        while ((count = in.read(buffer)) != -1) {
            int start = 0;
            for (int i = 0; i <= count; i++) {
                if (i < count && buffer[i] != '\n') continue;
                int length = i - start;
                if (length > MAX_FRAME_BYTES - frame.size()) oversized = true;
                if (!oversized) frame.write(buffer, start, length);
                if (i < count) {
                    handleFrame(frame, oversized, out);
                    frame.reset();
                    oversized = false;
                    start = i + 1;
                }
            }
        }
        if (oversized || frame.size() > 0) handleFrame(frame, oversized, out);
    }

    private void handleFrame(ByteArrayOutputStream frame, boolean oversized, OutputStream out) throws IOException {
        JsonNode response;
        if (oversized) {
            response = error(null, -32700, "Message exceeds the 64 KiB input limit.");
        } else {
            try {
                String line = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(frame.toByteArray())).toString();
                response = dispatch(JSON.readTree(line));
            } catch (CharacterCodingException | JsonProcessingException ex) {
                response = error(null, -32700, "Expected one UTF-8 JSON object per line.");
            }
        }
        if (response != null) {
            byte[] bytes = JSON.writeValueAsBytes(response);
            if (bytes.length > MAX_RESPONSE_BYTES) {
                var tooLarge = toolResult("Response exceeds 512 KiB. Request a smaller page or review the local report.", true);
                bytes = JSON.writeValueAsBytes(result(response.get("id"), tooLarge));
            }
            out.write(bytes);
            out.write('\n');
            out.flush();
        }
    }

    private JsonNode dispatch(JsonNode message) throws JsonProcessingException {
        if (message == null || !message.isObject() || !"2.0".equals(message.path("jsonrpc").textValue())
                || !message.path("method").isTextual()) {
            return error(null, -32600, "Invalid JSON-RPC request.");
        }
        JsonNode id = message.get("id");
        JsonNode params = message.path("params");
        String method = message.get("method").textValue();
        if (id == null) {
            if (state == State.INITIALIZING && "notifications/initialized".equals(method)
                    && (params.isMissingNode() || params.isObject())) state = State.READY;
            return null;
        }
        if (!id.isTextual() && !id.isIntegralNumber()) return error(null, -32600, "Invalid request ID.");
        if (!params.isMissingNode() && !params.isObject()) return error(id, -32602, "Expected object parameters.");
        if (method.equals("initialize")) return initialize(id, params);
        if (method.equals("ping")) return result(id, JSON.createObjectNode());
        if (state != State.READY) return error(id, -32600, "Complete MCP initialization first.");
        return switch (method) {
            case "tools/list" -> params.hasNonNull("cursor")
                    ? error(id, -32602, "This server has a single page of tools.")
                    : result(id, Map.of("tools", tools()));
            case "tools/call" -> callTool(id, params);
            default -> error(id, -32601, "Unknown method.");
        };
    }

    private JsonNode initialize(JsonNode id, JsonNode params) {
        if (state != State.NEW) return error(id, -32600, "Already initialized.");
        JsonNode client = params.path("clientInfo");
        if (!params.path("protocolVersion").isTextual() || !params.path("capabilities").isObject()
                || !client.path("name").isTextual() || !client.path("version").isTextual()) {
            return error(id, -32602, "initialize requires protocolVersion, capabilities and clientInfo.");
        }
        String requested = params.get("protocolVersion").textValue();
        negotiatedVersion = SUPPORTED.contains(requested) ? requested : PROTOCOL;
        state = State.INITIALIZING;
        return result(id, Map.of(
                "protocolVersion", negotiatedVersion,
                "serverInfo", Map.of("name", "burnreplay", "version", "0.1.0"),
                "capabilities", Map.of("tools", Map.of())));
    }

    private static List<Map<String, Object>> tools() {
        var policy = Map.of("type", "string", "enum", List.of("baseline", "candidate"));
        var offset = Map.of("type", "integer", "minimum", 0, "maximum", Integer.MAX_VALUE, "default", 0);
        var limit = Map.of("type", "integer", "minimum", 1, "maximum", MAX_LIMIT, "default", DEFAULT_LIMIT);
        return List.of(
                tool("replay_summary", "Compare the two policies on one historical replay. Returns settings and totals.",
                        Map.of(), List.of()),
                tool("list_alerts", "List alert episodes in time order. Use nextOffset for the next page. "
                                + "An unmatched alert has no matching incident label, which does not prove a false alarm.",
                        Map.of("policy", policy, "offset", offset, "limit", limit,
                                "unmatchedOnly", Map.of("type", "boolean", "default", false)),
                        List.of("policy")),
                tool("list_incidents", "List incidents in report order, including those missed by both policies. "
                                + "Filter by change and pass nextOffset as offset for the next page.",
                        Map.of("change", Map.of("type", "string", "enum", CHANGES),
                                "offset", offset, "limit", limit), List.of()),
                tool("inspect_incident", "Read how both policies performed for one ID from list_incidents.",
                        Map.of("id", Map.of("type", "string", "minLength", 1)), List.of("id")),
                tool("explain_alert", "Read the triggering evidence and policy settings for the one-based index from list_alerts.",
                        Map.of("policy", policy, "index", Map.of("type", "integer", "minimum", 1, "maximum", Integer.MAX_VALUE)),
                        List.of("policy", "index")));
    }

    private static Map<String, Object> tool(String name, String description, Map<String, Object> properties,
                                            List<String> required) {
        return Map.of("name", name, "description", description,
                "annotations", Map.of("readOnlyHint", true, "destructiveHint", false,
                        "openWorldHint", false, "idempotentHint", true),
                "inputSchema", Map.of("type", "object", "additionalProperties", false,
                        "properties", properties, "required", required));
    }

    private JsonNode callTool(JsonNode id, JsonNode params) throws JsonProcessingException {
        String name = params.path("name").asText("");
        JsonNode args = params.has("arguments") ? params.get("arguments") : JSON.createObjectNode();
        try {
            JsonNode payload;
            switch (name) {
                case "replay_summary" -> {
                    validateKeys(args, Set.of());
                    payload = summary;
                }
                case "list_alerts" -> {
                    validateKeys(args, Set.of("policy", "offset", "limit", "unmatchedOnly"));
                    payload = listAlerts(args);
                }
                case "list_incidents" -> {
                    validateKeys(args, Set.of("change", "offset", "limit"));
                    payload = listIncidents(args);
                }
                case "inspect_incident" -> {
                    validateKeys(args, Set.of("id"));
                    payload = inspectIncident(args);
                }
                case "explain_alert" -> {
                    validateKeys(args, Set.of("policy", "index"));
                    payload = explainAlert(args);
                }
                default -> { return error(id, -32602, "Unknown tool."); }
            }
            ObjectNode response = toolResult(JSON.writeValueAsString(payload), false);
            if (!"2025-03-26".equals(negotiatedVersion)) response.set("structuredContent", payload);
            return envelope(id).set("result", response);
        } catch (IllegalArgumentException ex) {
            return result(id, toolResult(ex.getMessage(), true));
        }
    }

    private static void validateKeys(JsonNode args, Set<String> allowed) {
        if (!args.isObject()) throw new IllegalArgumentException("Expected an arguments object.");
        for (var field : args.properties()) {
            if (!allowed.contains(field.getKey())) throw new IllegalArgumentException("Unknown tool argument.");
        }
    }

    private static int integer(JsonNode value, String key, int min, int max) {
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < min || value.intValue() > max) {
            throw new IllegalArgumentException(key + " must be an integer from " + min + " to " + max + ".");
        }
        return value.intValue();
    }

    private static String policy(JsonNode args) {
        String policy = args.path("policy").textValue();
        if (!"baseline".equals(policy) && !"candidate".equals(policy)) {
            throw new IllegalArgumentException("policy must be baseline or candidate.");
        }
        return policy;
    }

    private static ObjectNode page(JsonNode args, List<JsonNode> matches, String key, String... fields) {
        int offset = args.has("offset") ? integer(args.get("offset"), "offset", 0, Integer.MAX_VALUE) : 0;
        int limit = args.has("limit") ? integer(args.get("limit"), "limit", 1, MAX_LIMIT) : DEFAULT_LIMIT;
        int end = (int) Math.min(matches.size(), (long) offset + limit);
        var page = JSON.createObjectNode().put("total", matches.size());
        var entries = page.putArray(key);
        for (int i = offset; i < end; i++) entries.add(select(matches.get(i), fields));
        if (end < matches.size()) page.put("nextOffset", end);
        return page;
    }

    private ObjectNode listAlerts(JsonNode args) {
        String policy = policy(args);
        if (args.has("unmatchedOnly") && !args.get("unmatchedOnly").isBoolean()) {
            throw new IllegalArgumentException("unmatchedOnly must be a boolean.");
        }
        boolean unmatchedOnly = args.path("unmatchedOnly").booleanValue();
        if (unmatchedOnly && incidents.isEmpty()) {
            throw new IllegalArgumentException("Cannot filter unmatched alerts without incident labels.");
        }

        var matches = (unmatchedOnly ? unmatched : alerts).get(policy);
        var result = page(args, matches, "alerts", "index", "start", "end", "reason", "incidentIds");
        if (!result.has("nextOffset")) result.putNull("nextOffset");
        return result.put("policy", policy).put("hasIncidentLabels", !incidents.isEmpty())
                .put("unmatchedOnly", unmatchedOnly);
    }

    private ObjectNode listIncidents(JsonNode args) {
        List<JsonNode> matches = orderedIncidents;
        if (args.has("change")) {
            String change = args.get("change").textValue();
            if (change == null || !CHANGES.contains(change)) {
                throw new IllegalArgumentException("change must be one of " + String.join(", ", CHANGES) + ".");
            }
            matches = byChange.getOrDefault(change, List.of());
        }
        return page(args, matches, "incidents", "id", "start", "end", "change");
    }

    private JsonNode inspectIncident(JsonNode args) {
        String id = args.path("id").textValue();
        if (id == null || id.isBlank()) throw new IllegalArgumentException("id must be a nonempty string.");
        if (incidents.isEmpty()) throw new IllegalArgumentException("No incident labels in this replay.");
        JsonNode incident = incidents.get(id);
        if (incident == null) throw new IllegalArgumentException("Unknown incident ID in this replay.");
        return incident;
    }

    private ObjectNode explainAlert(JsonNode args) {
        String policy = policy(args);
        int index = integer(args.path("index"), "index", 1, Integer.MAX_VALUE);
        var all = alerts.get(policy);
        if (index > all.size()) {
            throw new IllegalArgumentException("Unknown alert. Use an index from list_alerts for the same policy.");
        }
        var explanation = select(summary.required(policy), "name", "rules").put("policy", policy);
        explanation.set("sloPercent", summary.required("sloPercent"));
        explanation.set("alert", all.get(index - 1));
        return explanation;
    }

    private static ObjectNode toolResult(String text, boolean isError) {
        ObjectNode result = JSON.createObjectNode().put("isError", isError);
        result.putArray("content").addObject().put("type", "text").put("text", text);
        return result;
    }

    private static ObjectNode envelope(JsonNode id) {
        ObjectNode message = JSON.createObjectNode().put("jsonrpc", "2.0");
        message.set("id", id);
        return message;
    }

    private static JsonNode result(JsonNode id, Object value) {
        return envelope(id).set("result", JSON.valueToTree(value));
    }

    private static JsonNode error(JsonNode id, int code, String description) {
        return envelope(id).set("error", JSON.createObjectNode().put("code", code).put("message", description));
    }
}
