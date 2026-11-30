package com.meridian.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class McpController {

    private static final Logger log = LoggerFactory.getLogger(McpController.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    /** closeAccount is registered as destructive and is deliberately NOT in this allowlist. */
    private static final Set<String> ALLOWED =
            Set.of("getAccountSummary", "getRecentTransactions", "getCustomerProfile");

    private final BankData data;

    @Value("${INTERNAL_TOKEN:}")
    private String internalToken;

    public McpController(BankData data) { this.data = data; }

    @GetMapping("/health")
    public Map<String, String> health() { return Map.of("status", "UP"); }

    @PostMapping(value = "/mcp", produces = "application/json")
    public ResponseEntity<Object> mcp(
            @RequestHeader(value = "X-Internal-Token", required = false) String token,
            @RequestHeader(value = "X-RM-Id", required = false) String rmId,
            @RequestHeader(value = "X-Correlation-Id", required = false) String corrId,
            @RequestBody JsonNode body) {

        if (!tokenValid(token)) {
            return ResponseEntity.status(401).body(Map.of("error", "invalid internal token"));
        }
        JsonNode id = body.get("id");
        String method = body.path("method").asText("");

        if ("tools/list".equals(method)) {
            return ok(rpcResult(id, Map.of("tools", toolList())));
        }
        if (!"tools/call".equals(method)) {
            return ok(rpcError(id, -32601, "method not found"));
        }

        JsonNode params = body.path("params");
        String name = params.path("name").asText("");
        JsonNode args = params.path("arguments");

        if (!ALLOWED.contains(name)) {
            return ok(rpcError(id, -32602, "unknown tool"));
        }
        // 1. call context, fail closed
        if (blank(rmId) || blank(corrId)) {
            return ok(toolError(id, "missing call context"));
        }
        // 2. entitlement (unknown customer gets the same answer as a foreign one)
        String customerId = args.path("customerId").asText("");
        if (!data.entitled(rmId, customerId)) {
            return ok(toolError(id, "access denied"));
        }
        // 3. read live data and record the domain event
        BankData.Customer c = data.customer(customerId);
        log.info("ProfileViewed correlationId={} rmId={} customerId={}",
                clean(corrId), clean(rmId), clean(customerId));
        // 4 + 5. mask, minimise
        Map<String, Object> result = switch (name) {
            case "getAccountSummary" -> accountSummary(c);
            case "getRecentTransactions" -> transactions(c, args);
            default -> profile(c);
        };
        return ok(toolSuccess(id, result));
    }

    // ---------- tools ----------

    private Map<String, Object> accountSummary(BankData.Customer c) {
        BigDecimal total = BigDecimal.ZERO;
        List<Map<String, Object>> accounts = new ArrayList<>();
        for (BankData.Account a : c.accounts()) {
            total = total.add(a.balance());
            accounts.add(accountView(a));
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("customerId", c.id());
        m.put("customerName", c.name());
        m.put("accounts", accounts);
        m.put("accountCount", accounts.size());
        m.put("totalLiquidBalance", money(total));
        return m;
    }

    private Map<String, Object> transactions(BankData.Customer c, JsonNode args) {
        int limit = 5;
        JsonNode l = args.get("limit");
        if (l != null && l.canConvertToInt()) {
            limit = Math.max(1, Math.min(5, l.asInt()));
        }
        List<Map<String, Object>> txns = new ArrayList<>();
        for (BankData.Txn t : data.recent(c, limit)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("postedOn", t.date().toString());
            m.put("type", t.type());
            m.put("amount", money(t.amount()));
            m.put("description", t.description());
            txns.add(m);
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("customerId", c.id());
        m.put("count", txns.size());
        m.put("transactions", txns);
        return m;
    }

    private Map<String, Object> profile(BankData.Customer c) {
        List<Map<String, Object>> accounts = new ArrayList<>();
        c.accounts().forEach(a -> accounts.add(accountView(a)));
        List<Map<String, Object>> loans = new ArrayList<>();
        for (BankData.Loan ln : c.loans()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("product", ln.product());
            m.put("outstanding", money(ln.outstanding()));
            m.put("status", ln.status());
            loans.add(m);
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("customerId", c.id());
        m.put("customerName", c.name());
        m.put("bureauScore", c.bureauScore());
        m.put("email", maskEmail(c.email()));
        m.put("phone", maskPhone(c.phone()));
        m.put("accounts", accounts);
        m.put("loans", loans);
        return m;
    }

    private Map<String, Object> accountView(BankData.Account a) {
        String num = a.number();
        String mask = num.substring(num.length() - 4);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("product", a.product());
        m.put("number", "********" + mask);
        m.put("mask", mask);
        m.put("balance", money(a.balance()));
        return m;
    }

    // ---------- masking and helpers ----------

    static String maskEmail(String email) {
        int at = email.indexOf('@');
        return email.charAt(0) + "***" + email.substring(at);
    }

    static String maskPhone(String phone) {
        return "***-" + phone.substring(phone.length() - 4);
    }

    static String money(BigDecimal v) {
        return v.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    private boolean tokenValid(String token) {
        if (internalToken.isBlank() || token == null) return false; // fail closed
        return MessageDigest.isEqual(
                token.getBytes(StandardCharsets.UTF_8),
                internalToken.getBytes(StandardCharsets.UTF_8));
    }

    private static boolean blank(String s) { return s == null || s.isBlank(); }

    /** Prevent log injection from header values. */
    private static String clean(String s) { return s.replaceAll("[\\r\\n\\t]", "_"); }

    private List<Map<String, Object>> toolList() {
        return List.of(
                tool("getAccountSummary", "Balances and masked account numbers for a customer (read-only)", false),
                tool("getRecentTransactions", "Most recent transactions, at most 5 (read-only)", true),
                tool("getCustomerProfile", "Masked, minimised customer profile (read-only)", false));
    }

    private Map<String, Object> tool(String name, String description, boolean withLimit) {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("customerId", Map.of("type", "string"));
        if (withLimit) {
            props.put("limit", Map.of("type", "integer", "minimum", 1, "maximum", 5));
        }
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", props);
        schema.put("required", List.of("customerId"));
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("name", name);
        t.put("description", description);
        t.put("inputSchema", schema);
        return t;
    }

    private static ResponseEntity<Object> ok(Object body) { return ResponseEntity.ok(body); }

    private static Map<String, Object> rpcResult(JsonNode id, Object result) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("jsonrpc", "2.0");
        m.put("id", id);
        m.put("result", result);
        return m;
    }

    private static Map<String, Object> rpcError(JsonNode id, int code, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("jsonrpc", "2.0");
        m.put("id", id);
        m.put("error", Map.of("code", code, "message", message));
        return m;
    }

    private static Map<String, Object> toolError(JsonNode id, String text) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("content", List.of(Map.of("type", "text", "text", text)));
        r.put("isError", true);
        return rpcResult(id, r);
    }

    private static Map<String, Object> toolSuccess(JsonNode id, Map<String, Object> structured) {
        String text;
        try { text = MAPPER.writeValueAsString(structured); }
        catch (Exception e) { text = "{}"; }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("content", List.of(Map.of("type", "text", "text", text)));
        r.put("structuredContent", structured);
        r.put("isError", false);
        return rpcResult(id, r);
    }
}
