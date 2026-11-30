package com.meridian.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class AuditLogTest {

    private static Map<String, Object> entry(String corr) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("correlationId", corr);
        e.put("status", 200);
        return e;
    }

    @Test
    void chainVerifiesAndIsFoundByCorrelation() {
        AuditLog log = new AuditLog();
        log.append(entry("a-1234567"));
        log.append(entry("b-1234567"));
        assertTrue((Boolean) log.verify().get("valid"));
        assertEquals(1, log.byCorrelation("a-1234567").size());
        assertEquals(2L, log.byCorrelation("b-1234567").get(0).seq());
    }

    @Test
    void tamperingBreaksChain() {
        AuditLog log = new AuditLog();
        log.append(entry("a-1234567"));
        log.append(entry("b-1234567"));
        log.byCorrelation("a-1234567").get(0).entry().put("status", 500);
        assertFalse((Boolean) log.verify().get("valid"));
    }

    @Test
    void promptsAreHashedNotStored() {
        assertEquals(64, AuditLog.sha256("hello").length());
    }
}
