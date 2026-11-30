package com.meridian.gateway;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/** Append-only, SHA-256 hash-chained audit log. Prompts are stored only as hashes. */
@Component
public class AuditLog {

    static final String GENESIS = "0".repeat(64);

    public record Record(long seq, String prevHash, Map<String, Object> entry, String hash) {}

    private final List<Record> records = new ArrayList<>();

    public static String sha256(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static String canonical(Map<String, Object> entry) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Object> e : entry.entrySet()) {
            sb.append(e.getKey()).append('=').append(String.valueOf(e.getValue())).append('\n');
        }
        return sb.toString();
    }

    private static String hashOf(String prev, Map<String, Object> entry) {
        return sha256(prev + "|" + canonical(entry));
    }

    public synchronized void append(Map<String, Object> entry) {
        String prev = records.isEmpty() ? GENESIS : records.get(records.size() - 1).hash();
        Map<String, Object> copy = new LinkedHashMap<>(entry);
        records.add(new Record(records.size() + 1L, prev, copy, hashOf(prev, copy)));
    }

    public synchronized List<Record> byCorrelation(String id) {
        List<Record> out = new ArrayList<>();
        for (Record r : records) {
            if (id.equals(r.entry().get("correlationId"))) out.add(r);
        }
        return out;
    }

    public synchronized Map<String, Object> verify() {
        String prev = GENESIS;
        for (Record r : records) {
            if (!r.prevHash().equals(prev) || !r.hash().equals(hashOf(prev, r.entry()))) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("valid", false);
                m.put("records", records.size());
                m.put("brokenAtSeq", r.seq());
                return m;
            }
            prev = r.hash();
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("valid", true);
        m.put("records", records.size());
        m.put("brokenAtSeq", null);
        return m;
    }
}
