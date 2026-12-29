package io.harnessdg.common;

import io.harnessdg.common.service.LlmService;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class LlmServiceTest {

    @Test
    void maskKeyProtectsSecrets() {
        assertEquals("", LlmService.maskKey(""));
        assertEquals("****", LlmService.maskKey("short"));
        assertEquals("sk-****abc", LlmService.maskKey("sk-123456abc"));
        String masked = LlmService.maskKey("sk-0000111122223333444455556666777788889999aaaabbbb");
        assertTrue(masked.startsWith("sk-0000"));
        assertTrue(masked.endsWith("bbbb"));
        assertTrue(masked.contains("****"));
        assertFalse(masked.contains("222233334444"));
    }

    @Test
    void extractJsonObjectHandlesFencesAndProse() {
        String fenced = "以下是计划：\n```json\n{\"plan_summary\":\"清洗\",\"column_mappings\":{\"a\":\"b\"}}\n```\n完成。";
        String extracted = LlmService.extractJsonObject(fenced);
        assertEquals("{\"plan_summary\":\"清洗\",\"column_mappings\":{\"a\":\"b\"}}", extracted);
        assertEquals("", LlmService.extractJsonObject("no json here"));
    }
}
