package com.prreview.agent.service;

import static org.junit.jupiter.api.Assertions.*;
import com.prreview.domain.model.ModelGeneration;
import com.prreview.domain.port.ReviewModel;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class JsonRetryModelTest {
    @Test void retriesOnlyMalformedJsonOnceAndPreservesObservedUsage() throws Exception {
        for (boolean recover : List.of(true, false)) {
            var calls = new AtomicInteger();
            var records = new ArrayList<Map<String, Object>>();
            var delegate = new ReviewModel() {
                public String name() { return "fixture"; }
                public ModelGeneration generate(String system, String input, Map<String, Object> schema) {
                    int count = calls.incrementAndGet();
                    assertEquals("pinned", input);
                    if (count == 2) assertTrue(system.contains("Close every array"));
                    return new ModelGeneration(count == 2 && recover ? "{\"findings\":[]}" : "{\"findings\":[}", 2, 3, 4);
                }
            };
            var model = new JsonRetryModel(delegate, "primary", records);
            if (recover) {
                var result = model.generate("policy", "pinned", Map.of());
                assertEquals(6, result.promptTokens()); assertEquals(8, result.outputTokens());
                assertEquals("recovered", records.getFirst().get("status"));
            } else {
                assertThrows(java.io.IOException.class, () -> model.generate("policy", "pinned", Map.of()));
                assertEquals("failed", records.getFirst().get("status"));
            }
            assertEquals(2, calls.get());
        }
    }
}
