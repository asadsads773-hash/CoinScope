package com.stockvision.quant;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class AiInputRedactorTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final AiInputRedactor redactor = new AiInputRedactor(mapper);

    @Test
    void redactsSecretsAndPrivateIdentifiersBeforePreviewOrDigest() throws Exception {
        var input = mapper.readTree("""
                {
                  "prompt":"contact alice@example.com phone 13800138000 apiKey=sk-live1234567890",
                  "apiKey":"fixture-secret",
                  "accountId":"account-private",
                  "nested":{"authorization":"Bearer abcdefghijk","safe":7}
                }
                """);
        AiInputRedactor.Result first = redactor.redact(input);
        AiInputRedactor.Result second = redactor.redact(input);
        String serialized = mapper.writeValueAsString(first.sanitized());
        assertFalse(serialized.contains("alice@example.com"));
        assertFalse(serialized.contains("13800138000"));
        assertFalse(serialized.contains("sk-live1234567890"));
        assertFalse(serialized.contains("fixture-secret"));
        assertFalse(serialized.contains("account-private"));
        assertFalse(serialized.contains("abcdefghijk"));
        assertTrue(serialized.contains("[已脱敏]"));
        assertEquals(7, first.sanitized().path("nested").path("safe").asInt());
        assertTrue(first.redactions() >= 6);
        assertEquals(first.digest(), second.digest());
    }

    @Test
    void previewIsBoundedAndDoesNotExposeOriginalLargeText() {
        String privateText = "private-marker-" + "x".repeat(2000);
        AiInputRedactor.Result result = redactor.redact(mapper.createObjectNode().put("prompt", privateText));
        assertTrue(result.truncated());
        assertTrue(result.preview().length() <= 1201);
        assertTrue(result.preview().contains("private-marker"));
        assertNotEquals(privateText, result.preview());
    }
}
