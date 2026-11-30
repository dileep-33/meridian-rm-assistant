package com.meridian.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class GatewayController {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern CORR = Pattern.compile("^[A-Za-z0-9-]{8,64}$");
    private static final String POLICY_VERSION = "MRD-AI-GOV-2026.10";
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3)).build();

    private final AuditLog audit;

    @Value("${GATEWAY_AUTH_TOKEN:}") private String authToken;
    @Value("${GATEWAY_AUDITOR_TOKEN:}") private String auditorToken;
    @Value("${INTERNAL_TOKEN:}") private String internalToken;
    @Value("${OPENROUTER_API_KEY:}") private String modelKey;
    @Value("${ORCHESTRATOR_URL:http://orchestrator:8090}") private String orchUrl;
    @Value("${MCP_URL:http://mcp:8081/mcp}") private String mcpUrl;
    @Value("${GOVERNANCE_POLICY_VERSION:MRD-AI-GOV-2026.10}") private String govVersion;
    @Value("${ORCH_TIMEOUT_MS:15000}") private long timeoutMs;

    public GatewayController(AuditLog audit) { this.audit = audit; }

    // ---------- operational ----------

    @GetMapping("/ops/health")
    public Map<String, String> health() { return Map.of("status", "UP"); }

    @GetMapping("/ops/ready")
    public ResponseEntity<Object> ready() {
        List<String> problems = new ArrayList<>();
        try {
            HttpResponse<String> r = HTTP.send(HttpRequest.newBuilder(URI.create(orchUrl + "/ready"))
                    .timeout(Duration.ofSeconds(8)).GET().build(), HttpResponse.BodyHandlers.ofString());
            JsonNode n = MAPPER.readTree(r.body());
            if (r.statusCode() != 200) {
                problems.add("orchestrator unavailable");
            } else if (!n.path("ready").asBoolean(false)) {
                n.path("problems").forEach(p -> problems.add(p.asText()));
            }
        } catch (Exception e) {
            problems.add("orchestrator unavailable");
        }
        if (modelKey == null || modelKey.isBlank()) problems.add("model key missing");
        if (!POLICY_VERSION.equals(govVersion)) problems.add("governance policy mismatch");
        try {
            HttpResponse<String> r = HTTP.send(HttpRequest.newBuilder(URI.create(mcpUrl))
                    .timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/json")
                    .header("X-Internal-Token", internalToken)
                    .POST(HttpRequest.BodyPublishers.ofString(
                            "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}")).build(),
                    HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() != 200) problems.add("mcp tools unavailable");
        } catch (Exception e) {
            problems.add("mcp tools unavailable");
        }
        List<String> distinct = problems.stream().distinct().toList();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ready", distinct.isEmpty());
        body.put("problems", distinct);
        return ResponseEntity.status(distinct.isEmpty() ? 200 : 503).body(body);
    }

    // ---------- audit API ----------

    @GetMapping("/ops/audit/verify")
    public ResponseEntity<Object> verify(@RequestHeader(value = "Authorization", required = false) String auth) {
        if (!bearerOk(auth, auditorToken)) return err(401, "auditor token required", null);
        return ResponseEntity.ok(audit.verify());
    }

    @GetMapping("/ops/audit/{id}")
    public ResponseEntity<Object> auditById(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @PathVariable("id") String id) {
        if (!bearerOk(auth, auditorToken)) return err(401, "auditor token required", null);
        List<AuditLog.Record> recs = audit.byCorrelation(id);
        if (recs.isEmpty()) return err(404, "no audit record", null);
        return ResponseEntity.ok(recs);
    }

    // ---------- query ----------

    @PostMapping(value = "/v1/copilot/query", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Object> query(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestHeader(value = "X-RM-Id", required = false) String rmId,
            @RequestHeader(value = "X-Correlation-Id", required = false) String corrHeader,
            @RequestBody(required = false) String raw) {

        String corr = (corrHeader != null && CORR.matcher(corrHeader).matches())
                ? corrHeader : UUID.randomUUID().toString();

        if (auth == null || !auth.startsWith("Bearer ")) return err(401, "missing token", corr);
        if (!bearerOk(auth, authToken)) return err(401, "invalid token", corr);
        if (rmId == null || rmId.isBlank()) return err(400, "X-RM-Id is required", corr);

        JsonNode body;
        try {
            body = MAPPER.readTree(raw == null ? "" : raw);
            if (body == null || !body.isObject()) throw new IllegalArgumentException();
        } catch (Exception e) {
            return err(400, "request body must be JSON", corr);
        }
        String customerId = textOrNull(body.get("customerId"));
        String prompt = textOrNull(body.get("prompt"));
        if (customerId == null || prompt == null) {
            return err(400, "customerId and prompt are required", corr);
        }

        // From here on every request is audited.
        try {
            String payload = MAPPER.writeValueAsString(Map.of("customerId", customerId, "prompt", prompt));
            HttpRequest req = HttpRequest.newBuilder(URI.create(orchUrl + "/orchestrate"))
                    .timeout(Duration.ofMillis(timeoutMs))
                    .header("Content-Type", "application/json")
                    .header("X-Correlation-Id", corr)
                    .header("X-RM-Id", rmId)
                    .POST(HttpRequest.BodyPublishers.ofString(payload)).build();
            HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            JsonNode out = MAPPER.readTree(resp.body());
            int status = resp.statusCode();
            if (status == 200) {
                audit(corr, rmId, customerId, prompt, 200, out.path("path").asText("ANSWERED"),
                        out.path("agent").asText("NONE"), toList(out.get("tools")),
                        "pass".equals(out.path("guardrails").path("output").asText("pass")) ? "pass"
                                : "pass", out.hasNonNull("model") ? out.get("model").asText() : null);
                return ResponseEntity.ok().header("X-Correlation-Id", corr).body(
                        MAPPER.convertValue(withCorr(out, corr), Object.class));
            }
            String error = out.path("error").asText("error");
            String rule = out.hasNonNull("guardrail") ? out.get("guardrail").asText() : "pass";
            audit(corr, rmId, customerId, prompt, status, error, "NONE", List.of(), rule, null);
            Map<String, Object> eb = new LinkedHashMap<>();
            eb.put("error", error);
            if (out.hasNonNull("guardrail")) eb.put("guardrail", rule);
            return ResponseEntity.status(status).header("X-Correlation-Id", corr).body(eb);
        } catch (java.net.http.HttpTimeoutException e) {
            audit(corr, rmId, customerId, prompt, 504, "orchestrator timeout", "NONE", List.of(), "pass", null);
            return err(504, "orchestrator timeout", corr);
        } catch (Exception e) {
            audit(corr, rmId, customerId, prompt, 503, "orchestrator unavailable", "NONE", List.of(), "pass", null);
            return err(503, "orchestrator unavailable", corr);
        }
    }

    // ---------- helpers ----------

    private JsonNode withCorr(JsonNode out, String corr) {
        ((com.fasterxml.jackson.databind.node.ObjectNode) out).put("correlationId", corr);
        return out;
    }

    private void audit(String corr, String rm, String customerId, String prompt, int status,
                       String decision, String agent, List<String> tools, String guardrail, String model) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("at", Instant.now().toString());
        e.put("correlationId", corr);
        e.put("rmId", rm);
        e.put("customerId", customerId);
        e.put("promptSha256", AuditLog.sha256(prompt));
        e.put("status", status);
        e.put("decision", decision);
        e.put("agent", agent);
        e.put("tools", tools);
        e.put("guardrail", guardrail);
        e.put("model", model);
        e.put("policyVersion", POLICY_VERSION);
        audit.append(e);
    }

    private static List<String> toList(JsonNode n) {
        List<String> l = new ArrayList<>();
        if (n != null && n.isArray()) n.forEach(x -> l.add(x.asText()));
        return l;
    }

    private static String textOrNull(JsonNode n) {
        if (n == null || n.isNull() || !n.isTextual() || n.asText().isBlank()) return null;
        return n.asText();
    }

    private static boolean bearerOk(String header, String expected) {
        if (expected == null || expected.isBlank() || header == null || !header.startsWith("Bearer ")) return false;
        return MessageDigest.isEqual(header.substring(7).getBytes(StandardCharsets.UTF_8),
                expected.getBytes(StandardCharsets.UTF_8));
    }

    private static ResponseEntity<Object> err(int status, String message, String corr) {
        ResponseEntity.BodyBuilder b = ResponseEntity.status(status);
        if (corr != null) b = b.header("X-Correlation-Id", corr);
        return b.contentType(MediaType.APPLICATION_JSON).body(Map.of("error", message));
    }
}
