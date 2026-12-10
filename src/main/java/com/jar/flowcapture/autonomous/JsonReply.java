package com.jar.flowcapture.autonomous;

import lombok.extern.slf4j.Slf4j;
import org.json.JSONObject;

import java.util.Optional;

/**
 * The JSON out of whatever the model actually sent.
 *
 * Models wrap JSON in markdown fences and introduce it with a sentence, however firmly the
 * prompt says not to. Failing over punctuation would waste a round trip on something trivially
 * recoverable, so the braces are found by balance — quote- and escape-aware, because a brace
 * inside a string is not a brace.
 *
 * Shared rather than duplicated: every place that asks the model for structured output needs
 * exactly this, and a second copy would be the one that quietly stops matching the first.
 */
@Slf4j
public final class JsonReply {

    private JsonReply() {
    }

    public static Optional<JSONObject> from(String reply) {
        if (reply == null || reply.isBlank()) return Optional.empty();
        int start = reply.indexOf('{');
        if (start < 0) return Optional.empty();

        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        for (int i = start; i < reply.length(); i++) {
            char c = reply.charAt(i);
            if (inString) {
                if (escaped) escaped = false;
                else if (c == '\\') escaped = true;
                else if (c == '"') inString = false;
                continue;
            }
            if (c == '"') inString = true;
            else if (c == '{') depth++;
            else if (c == '}' && --depth == 0) {
                try {
                    return Optional.of(new JSONObject(reply.substring(start, i + 1)));
                } catch (Exception e) {
                    log.debug("Model reply had balanced braces but would not parse: {}", e.getMessage());
                    return Optional.empty();
                }
            }
        }
        return Optional.empty();
    }
}
