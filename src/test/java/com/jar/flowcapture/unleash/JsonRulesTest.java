package com.jar.flowcapture.unleash;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class JsonRulesTest {

    private static final String JSON = """
            {"featurePayload":{"amount":100,"on":true,"items":[{"text":"a"}]},"expiryInHrs":720}""";

    private static void refused(String edited, String why, String... changeable) {
        var thrown = assertThrows(IllegalArgumentException.class, () -> JsonRules.check(JSON, edited, List.of(changeable)));
        assertTrue(thrown.getMessage().contains(why), thrown.getMessage());
    }

    @Test
    void onlyAllowedFieldsChangeAndNoneComeOrGo() {
        JsonRules.check(JSON, JSON.replace("100", "200").replace(",", ", "), List.of("featurePayload.amount"));
        refused(JSON.replace("720", "1"), "not ticked", "featurePayload.amount");
        refused(JSON.replace("100", "\"200\""), "must stay a number", "featurePayload.amount");
        refused(JSON.replace("\"on\":true,", ""), "missing", "featurePayload.on");
        refused(JSON.replace("\"on\":true", "\"on\":true,\"off\":1"), "not in Unleash's JSON", "featurePayload.off");
    }

    @Test
    void anEditKeepsEverythingElse() {
        String out = JsonRules.with(JSON, Map.of("featurePayload.items[0].text", "b"), List.of("featurePayload.items[0].text"));
        JsonRules.check(JSON, out, List.of("featurePayload.items[0].text"));
        assertTrue(out.contains("\"b\"") && out.contains("720"), out);
        assertThrows(IllegalArgumentException.class, () -> JsonRules.with(JSON, Map.of("expiryInHrs", 1), List.of()));
    }

    @Test
    void aPlainTextValueIsOneField() {
        assertEquals("NEW", JsonRules.with("OLD", Map.of("", "NEW"), List.of("")));
        assertThrows(IllegalArgumentException.class, () -> JsonRules.check("OLD", "NEW", List.of()));
    }
}
