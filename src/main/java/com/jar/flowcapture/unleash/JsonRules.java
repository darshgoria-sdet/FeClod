package com.jar.flowcapture.unleash;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * What may be changed in a variant's JSON: only the fields a person allowed, each keeping its
 * type, with none added and none taken away.
 *
 * A field is named by its path: featurePayload.amount, or items[0].text inside a list.
 */
public final class JsonRules {

    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private JsonRules() {}

    /** Every single value in the JSON, by path. A plain text value has the one path "". */
    public static Map<String, JsonNode> fields(String json) {
        Map<String, JsonNode> out = new LinkedHashMap<>();
        collect(read(json), "", out);
        return out;
    }

    private static void collect(JsonNode node, String path, Map<String, JsonNode> out) {
        if (node.isObject() && !node.isEmpty()) {
            node.fields().forEachRemaining(f -> collect(f.getValue(), path.isEmpty() ? f.getKey() : path + "." + f.getKey(), out));
        } else if (node.isArray() && !node.isEmpty()) {
            for (int i = 0; i < node.size(); i++) collect(node.get(i), path + "[" + i + "]", out);
        } else {
            out.put(path, node);
        }
    }

    public static void check(String original, String edited, Collection<String> changeable) {
        Map<String, JsonNode> was = fields(original);
        Map<String, JsonNode> now = fields(edited);
        for (String path : now.keySet()) {
            if (!was.containsKey(path)) throw new IllegalArgumentException("the field \"" + path + "\" is not in Unleash's JSON.");
        }
        for (Map.Entry<String, JsonNode> field : was.entrySet()) {
            if (!now.containsKey(field.getKey())) {
                throw new IllegalArgumentException("the field \"" + field.getKey() + "\" is missing.");
            }
            allow(field.getKey(), field.getValue(), now.get(field.getKey()), changeable);
        }
    }

    private static void allow(String path, JsonNode was, JsonNode now, Collection<String> changeable) {
        if (Objects.equals(was, now)) return;
        if (!changeable.contains(path)) {
            throw new IllegalArgumentException("the field \"" + path + "\" is not ticked as changeable in Experiments.");
        }
        boolean sameType = was.getNodeType() == now.getNodeType() || was.isNull() && now.isValueNode();
        if (!sameType) {
            throw new IllegalArgumentException("the field \"" + path + "\" must stay a "
                    + was.getNodeType().name().toLowerCase(java.util.Locale.ROOT) + ".");
        }
    }

    /** The original with these fields set, everything else word for word. */
    public static String with(String original, Map<String, ?> edits, Collection<String> changeable) {
        Map<String, JsonNode> was = fields(original);
        JsonNode root = read(original);
        for (Map.Entry<String, ?> edit : edits.entrySet()) {
            String path = edit.getKey();
            if (!was.containsKey(path)) throw new IllegalArgumentException("the field \"" + path + "\" is not in Unleash's JSON.");
            JsonNode value = JSON.valueToTree(edit.getValue());
            allow(path, was.get(path), value, changeable);
            root = put(root, "", path, value);
        }
        return root.isValueNode() && was.containsKey("") && root.isTextual() ? root.asText() : root.toPrettyString();
    }

    private static JsonNode put(JsonNode node, String at, String path, JsonNode value) {
        if (at.equals(path)) return value;
        if (node instanceof ObjectNode object) {
            for (String key : (Iterable<String>) () -> new java.util.ArrayList<>(names(object)).iterator()) {
                object.set(key, put(object.get(key), at.isEmpty() ? key : at + "." + key, path, value));
            }
        } else if (node instanceof ArrayNode array) {
            for (int i = 0; i < array.size(); i++) array.set(i, put(array.get(i), at + "[" + i + "]", path, value));
        }
        return node;
    }

    private static java.util.List<String> names(ObjectNode object) {
        java.util.List<String> names = new java.util.ArrayList<>();
        object.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private static JsonNode read(String json) {
        try {
            JsonNode node = JSON.readTree(json);
            return node == null || node.isMissingNode() ? JSON.getNodeFactory().textNode("") : node;
        } catch (JsonProcessingException e) {
            // A "string" variant: its whole value is one field.
            return JSON.getNodeFactory().textNode(json);
        }
    }
}
