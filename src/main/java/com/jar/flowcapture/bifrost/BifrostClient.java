package com.jar.flowcapture.bifrost;

import com.jar.flowcapture.config.FlowCaptureProperties;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.RequestEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Thin client for Jar's internal Bifrost LLM gateway.
 *
 * Two kinds of caller, deliberately sharing one client:
 *
 *  - Codegen, for judgment-call pieces only (method naming, draft assertions,
 *    ambiguous-locator tie-breaks) — never for the structural skeleton, which
 *    StructuralCodegen produces deterministically. One question, one answer, text only.
 *
 *  - The autonomous runner, which has to look at a screenshot, remember what it already
 *    tried, and answer again. That needs vision, a conversation, and more than a sentence
 *    of output — hence {@link #ask(String, List, int)} alongside the original one-shot call.
 *
 * Disabled by default (flow-capture.bifrost.enabled=false in application.yml). The recording
 * and codegen paths are fully usable without this; enabling it is an opt-in upgrade, not a
 * hard dependency, in line with keeping generated structure 100% deterministic and using the
 * model only where real judgment is needed.
 */
@Slf4j
@Service
public class BifrostClient {

    /** What a one-shot judgment call needs. A naming suggestion is a sentence, not an essay. */
    public static final int DEFAULT_MAX_TOKENS = 1024;

    /**
     * Ceiling on what any caller may ask for.
     *
     * Not a model limit — a cost one. A runaway agent loop that asks for its maximum on every
     * turn is the expensive failure mode here, and it is worth making that impossible rather
     * than noticing it on a bill.
     */
    public static final int MAX_ALLOWED_TOKENS = 16_000;

    public enum Role { USER, ASSISTANT }

    /** The gateway will not serve this key at all, so asking again is pointless until someone acts. */
    public static class RefusedException extends IllegalStateException {
        public RefusedException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** Shorter than this, the gateway's model would not cache it anyway. */
    private static final int WORTH_CACHING_CHARS = 4_000;
    /** Set once the gateway turns down a request over the cache marking. */
    private volatile boolean cachingRefused;

    /**
     * One turn of a conversation.
     *
     * @param imageBase64 raw base64 PNG, or null. The screenshot is what tells the model which
     *                    of two identical-looking nodes is actually in front of the user — the
     *                    hierarchy alone cannot say that.
     */
    public record Message(Role role, String text, String imageBase64, List<Attachment> attachments) {

        public Message {
            if (role == null) throw new IllegalArgumentException("A message needs a role");
            if (text == null) text = "";
            attachments = attachments == null ? List.of() : List.copyOf(attachments);
        }

        public Message(Role role, String text, String imageBase64) {
            this(role, text, imageBase64, List.of());
        }

        /**
         * Several pictures, each with a caption saying what it is ("PRD page 4", "Figma screen:
         * Coupon applied"). The caption goes right before its picture, so the model can refer to
         * the picture by name — a stack of unlabelled images is a guessing game.
         */
        public static Message userWithAttachments(String text, List<Attachment> attachments) {
            return new Message(Role.USER, text, null, attachments);
        }

        public static Message user(String text) {
            return new Message(Role.USER, text, null);
        }

        public static Message userWithScreenshot(String text, String imageBase64) {
            return new Message(Role.USER, text, imageBase64);
        }

        public static Message assistant(String text) {
            return new Message(Role.ASSISTANT, text, null);
        }

        public boolean hasImage() {
            return imageBase64 != null && !imageBase64.isBlank();
        }
    }

    /** How every JPEG starts once in base64. */
    private static final String JPEG_START = "/9j/";

    /** A captioned picture inside a message. */
    public record Attachment(String caption, String imageBase64) {}

    private final FlowCaptureProperties properties;
    private final RestTemplate restTemplate = new RestTemplate();

    private final SpendLog spend;

    public BifrostClient(FlowCaptureProperties properties) {
        this(properties, new SpendLog(null));
    }

    @org.springframework.beans.factory.annotation.Autowired
    public BifrostClient(FlowCaptureProperties properties, SpendLog spend) {
        this.properties = properties;
        this.spend = spend;
    }

    /** What the calls of the current thread have cost so far, in dollars. */
    public double spentByThisThread() {
        return spend.byThisThread();
    }

    /** The cheap model for simple questions, or null when none is set or it is the usual one. */
    public String quickModel() {
        String quick = properties.getBifrost().getQuickModel();
        return quick == null || quick.isBlank() || quick.equals(properties.getBifrost().getModel()) ? null : quick;
    }

    public boolean isEnabled() {
        var bifrost = properties.getBifrost();
        // Null-safe on the key: the property defaults to an empty string when the env var is
        // set, but anything constructing these properties outside Spring leaves it null, and
        // "is the model available" should answer that question rather than throw.
        return bifrost.isEnabled() && bifrost.getApiKey() != null && !bifrost.getApiKey().isBlank();
    }

    /**
     * One question, one answer, no pictures — the original codegen path.
     *
     * @param systemContext few-shot reference material: real file contents from the target
     *                      repo (e.g. MonthlySavingsLocators.java + MonthlySavingsPage.java),
     *                      so the model mimics concrete examples rather than a written style rule.
     * @param userPrompt the specific judgment call being asked, e.g. "suggest a method name for
     *                   this recorded action sequence" or "draft a soft-assert for this captured screen text"
     */
    public String ask(String systemContext, String userPrompt) {
        return ask(systemContext, List.of(Message.user(userPrompt)), DEFAULT_MAX_TOKENS);
    }

    /**
     * A conversation, optionally with screenshots, for callers that have to decide something
     * and then decide again knowing how the last decision turned out.
     *
     * The conversation is passed whole on every call rather than held on the client: the
     * runner owns its own history, can trim or summarise it when it grows, and two runners
     * cannot leak turns into each other.
     */
    public String ask(String systemContext, List<Message> conversation, int maxTokens) {
        return ask(systemContext, conversation, maxTokens, null);
    }

    /**
     * @param effort "low", "medium" or "high"; null leaves it to the model. Left alone, the
     *               model can think silently for over a minute and spend most of the token
     *               budget doing it, which cuts the answer off. Through Bifrost, effort is the
     *               setting that is honoured; "thinking": disabled is ignored.
     */
    public String ask(String systemContext, List<Message> conversation, int maxTokens, String effort) {
        return ask(systemContext, conversation, maxTokens, effort, null);
    }

    /** @param model null for the configured one */
    public String ask(String systemContext, List<Message> conversation, int maxTokens, String effort, String model) {
        if (!isEnabled()) {
            throw new IllegalStateException("No Bifrost API key is set. Add yours on the Setup page.");
        }

        var bifrost = properties.getBifrost();
        JSONObject body = buildRequestBody(systemContext, conversation, maxTokens, effort);
        if (model != null) body.put("model", model);

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("x-api-key", bifrost.getApiKey());
        headers.set("anthropic-version", "2023-06-01");

        RequestEntity<String> request = RequestEntity
                .post(URI.create(bifrost.getBaseUrl() + "/v1/messages"))
                .headers(headers)
                .body(body.toString());
        headers.setAccept(List.of(MediaType.TEXT_EVENT_STREAM, MediaType.APPLICATION_JSON));

        try {
            // Streamed: the gateway drops a connection that sends nothing for about a minute,
            // and a long answer (a test plan's requirements) takes longer than that to write.
            // A streamed reply sends as it goes, so the connection is never idle.
            JSONObject reply = restTemplate.execute(request.getUrl(), HttpMethod.POST,
                    r -> {
                        r.getHeaders().putAll(headers);
                        r.getBody().write(body.toString().getBytes(StandardCharsets.UTF_8));
                    },
                    r -> readStream(new BufferedReader(new InputStreamReader(r.getBody(), StandardCharsets.UTF_8))));
            logUsage(body.getString("model"), reply.optJSONObject("usage"));
            spend.add(body.getString("model"), reply.optJSONObject("usage"));
            return firstTextBlock(reply);
        } catch (org.springframework.web.client.HttpClientErrorException.Unauthorized e) {
            throw new RefusedException("Bifrost does not accept this API key. Check it on the Setup page.", e);
        } catch (org.springframework.web.client.HttpClientErrorException e) {
            if (e.getStatusCode().value() == 402 || e.getResponseBodyAsString().contains("Budget exceeded")) {
                log.warn("Bifrost refused: the key's budget is used up");
                throw new RefusedException("The AI budget of your Bifrost key is used up"
                        + spent(e.getResponseBodyAsString()) + ". Ask whoever manages Bifrost to raise or reset it.", e);
            }
            if (e.getStatusCode().value() == 400 && !cachingRefused && e.getResponseBodyAsString().contains("cache_control")) {
                cachingRefused = true;
                return ask(systemContext, conversation, maxTokens, effort, model);
            }
            log.warn("Bifrost call failed: {}", e.getMessage());
            throw new IllegalStateException("Bifrost request failed", e);
        } catch (Exception e) {
            log.warn("Bifrost call failed: {}", e.getMessage());
            throw new IllegalStateException("Bifrost request failed", e);
        }
    }

    /**
     * The request body, built separately from sending it so it can be asserted on without a
     * network or a key. The shape of this payload is the part that silently goes wrong.
     */
    JSONObject buildRequestBody(String systemContext, List<Message> conversation, int maxTokens) {
        return buildRequestBody(systemContext, conversation, maxTokens, null);
    }

    JSONObject buildRequestBody(String systemContext, List<Message> conversation, int maxTokens, String effort) {
        if (conversation == null || conversation.isEmpty()) {
            throw new IllegalArgumentException("Nothing to ask — the conversation is empty");
        }
        if (conversation.get(0).role() != Role.USER) {
            // The gateway rejects this too, but a 400 from a remote service is a far worse way
            // to learn that the runner lost track of whose turn it is.
            throw new IllegalArgumentException("A conversation has to open with a user message");
        }

        JSONArray messages = new JSONArray();
        for (Message message : conversation) {
            messages.put(new JSONObject()
                    .put("role", message.role() == Role.USER ? "user" : "assistant")
                    .put("content", contentBlocksFor(message)));
        }

        JSONObject body = new JSONObject();
        body.put("model", properties.getBifrost().getModel());
        body.put("max_tokens", clampTokens(maxTokens));
        body.put("stream", true);
        if (effort != null && !effort.isBlank()) {
            body.put("output_config", new JSONObject().put("effort", effort));
        }
        body.put("messages", messages);
        if (systemContext != null && !systemContext.isBlank()) {
            if (cachingRefused || systemContext.length() < WORTH_CACHING_CHARS) {
                body.put("system", systemContext);
            } else {
                // The same on every turn of a run, so it is paid for in full only once.
                body.put("system", new JSONArray().put(new JSONObject().put("type", "text").put("text", systemContext)
                        .put("cache_control", new JSONObject().put("type", "ephemeral"))));
            }
        }
        return body;
    }

    /**
     * The image goes before the text.
     *
     * Anthropic's own guidance, and it matters for exactly our case: the question is about the
     * picture ("which of these elements do I tap"), so the model should have the picture before
     * it reads the question.
     */
    private JSONArray contentBlocksFor(Message message) {
        JSONArray content = new JSONArray();
        for (Attachment attachment : message.attachments()) {
            if (attachment.imageBase64() == null || attachment.imageBase64().isBlank()) continue;
            content.put(new JSONObject().put("type", "text").put("text", attachment.caption()));
            content.put(imageBlock(attachment.imageBase64()));
        }
        if (message.hasImage()) {
            content.put(imageBlock(message.imageBase64()));
        }
        content.put(new JSONObject().put("type", "text").put("text", message.text()));
        return content;
    }

    private JSONObject imageBlock(String base64) {
        String data = stripDataUriPrefix(base64);
        return new JSONObject()
                .put("type", "image")
                .put("source", new JSONObject()
                        .put("type", "base64")
                        .put("media_type", data.startsWith(JPEG_START) ? "image/jpeg" : "image/png")
                        .put("data", data));
    }

    /**
     * Appium hands back raw base64, but a screenshot that has been through the dashboard
     * arrives as a data URI. Sending the prefix is a 400 that reads like a model problem.
     */
    private String stripDataUriPrefix(String base64) {
        int comma = base64.indexOf(',');
        return base64.startsWith("data:") && comma > 0 ? base64.substring(comma + 1) : base64;
    }

    private static final java.util.regex.Pattern SPENT =
            java.util.regex.Pattern.compile("([\\d.]+) >= ([\\d.]+) dollars");

    /** " ($10.01 of $10.00)", when the gateway says. */
    private static String spent(String body) {
        var m = SPENT.matcher(body);
        return m.find() ? String.format(java.util.Locale.ROOT, " ($%.2f of $%.2f)",
                Double.parseDouble(m.group(1)), Double.parseDouble(m.group(2))) : "";
    }

    private int clampTokens(int requested) {
        if (requested <= 0) return DEFAULT_MAX_TOKENS;
        return Math.min(requested, MAX_ALLOWED_TOKENS);
    }

    /**
     * A streamed reply put back together into the shape of an unstreamed one: content blocks
     * in order and the stop reason, so everything after this reads one kind of reply.
     *
     * A body that is plain JSON rather than events (a gateway answering an error that way, or
     * one that ignores "stream") is read as it is.
     */
    static JSONObject readStream(BufferedReader in) throws java.io.IOException {
        java.util.TreeMap<Integer, JSONObject> blocks = new java.util.TreeMap<>();
        java.util.Map<Integer, StringBuilder> texts = new java.util.HashMap<>();
        String stopReason = null;
        JSONObject usage = new JSONObject();
        StringBuilder plain = null;
        String line;
        while ((line = in.readLine()) != null) {
            if (plain != null) {
                plain.append(line).append('\n');
                continue;
            }
            String trimmed = line.strip();
            if (trimmed.isEmpty() || trimmed.startsWith("event:") || trimmed.startsWith(":")) continue;
            if (!trimmed.startsWith("data:")) {
                plain = new StringBuilder(line).append('\n');
                continue;
            }
            String data = trimmed.substring(5).strip();
            if (data.isEmpty() || "[DONE]".equals(data)) continue;
            JSONObject event = new JSONObject(data);
            switch (event.optString("type")) {
                case "error" -> {
                    JSONObject error = event.optJSONObject("error");
                    throw new IllegalStateException("Bifrost stream error: "
                            + (error == null ? data : error.optString("type") + ": " + error.optString("message")));
                }
                case "content_block_start" -> {
                    int index = event.optInt("index");
                    JSONObject block = event.optJSONObject("content_block");
                    blocks.put(index, new JSONObject().put("type", block == null ? "?" : block.optString("type")));
                    texts.put(index, new StringBuilder(block == null ? "" : block.optString("text", "")));
                }
                case "content_block_delta" -> {
                    JSONObject delta = event.optJSONObject("delta");
                    if (delta != null && "text_delta".equals(delta.optString("type"))) {
                        texts.computeIfAbsent(event.optInt("index"), i -> new StringBuilder())
                                .append(delta.optString("text"));
                        blocks.putIfAbsent(event.optInt("index"), new JSONObject().put("type", "text"));
                    }
                }
                case "message_start" -> {
                    JSONObject message = event.optJSONObject("message");
                    if (message != null) addUsage(usage, message.optJSONObject("usage"));
                }
                case "message_delta" -> {
                    addUsage(usage, event.optJSONObject("usage"));
                    JSONObject delta = event.optJSONObject("delta");
                    if (delta != null && !delta.isNull("stop_reason")) stopReason = delta.optString("stop_reason");
                }
                default -> {
                    // content_block_stop, message_stop, ping: nothing to keep
                }
            }
        }
        if (plain != null) {
            JSONObject whole = new JSONObject(plain.toString());
            if (whole.has("error") && !whole.has("content")) {
                throw new IllegalStateException("Bifrost error: " + whole.opt("error"));
            }
            return whole;
        }
        JSONArray content = new JSONArray();
        blocks.forEach((index, block) -> {
            if ("text".equals(block.optString("type"))) block.put("text", texts.getOrDefault(index, new StringBuilder()).toString());
            content.put(block);
        });
        JSONObject reply = new JSONObject().put("content", content);
        if (stopReason != null) reply.put("stop_reason", stopReason);
        if (!usage.isEmpty()) reply.put("usage", usage);
        return reply;
    }

    private static void addUsage(JSONObject total, JSONObject part) {
        if (part == null) return;
        // Each event repeats the running count, so the latest one stands.
        for (String key : part.keySet()) if (part.opt(key) instanceof Number n) total.put(key, n);
    }

    private static void logUsage(String model, JSONObject usage) {
        if (usage == null) return;
        log.info("Tokens: {} in, {} from cache, {} out ({})", usage.optInt("input_tokens") + usage.optInt("cache_creation_input_tokens"),
                usage.optInt("cache_read_input_tokens"), usage.optInt("output_tokens"), model);
    }

    /**
     * The first text block of the reply.
     *
     * A response can lead with a non-text block, so taking content[0] blindly throws a
     * JSONException that says nothing about what actually came back.
     */
    private String firstTextBlock(JSONObject response) {
        JSONArray content = response.optJSONArray("content");
        if (content == null) {
            throw new IllegalStateException("Bifrost returned no content");
        }
        for (int i = 0; i < content.length(); i++) {
            JSONObject block = content.optJSONObject(i);
            if (block != null && "text".equals(block.optString("type"))) {
                return block.optString("text");
            }
        }
        // Say what came back instead: "no text" alone cannot tell a refusal from a reply cut
        // off at the token limit from a gateway that dropped the content.
        List<String> kinds = new ArrayList<>();
        for (int i = 0; i < content.length(); i++) {
            JSONObject block = content.optJSONObject(i);
            kinds.add(block == null ? "?" : block.optString("type"));
        }
        String stop = response.optString("stop_reason", "unknown");
        String why = switch (stop) {
            case "refusal" -> " The model declined to answer this request.";
            case "max_tokens" -> " The reply ran out of tokens before any text.";
            default -> "";
        };
        throw new IllegalStateException("Bifrost returned a reply with no text in it (stop reason " + stop
                + ", blocks " + kinds + ")." + why);
    }
}
