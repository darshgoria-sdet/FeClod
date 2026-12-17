package com.jar.flowcapture.bifrost;

import com.jar.flowcapture.config.FlowCaptureProperties;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The request payload, which is the part that fails silently.
 *
 * Nothing here touches the network: the body is built separately from being sent precisely so
 * its shape can be asserted on without a key or a gateway.
 */
class BifrostClientTest {

    private FlowCaptureProperties properties;
    private BifrostClient client;

    @BeforeEach
    void setUp() {
        properties = new FlowCaptureProperties();
        properties.getBifrost().setEnabled(true);
        properties.getBifrost().setApiKey("test-key");
        properties.getBifrost().setModel("claude-test");
        properties.getBifrost().setBaseUrl("https://example.invalid");
        client = new BifrostClient(properties);
    }

    private JSONObject firstMessage(JSONObject body) {
        return body.getJSONArray("messages").getJSONObject(0);
    }

    private JSONArray contentOf(JSONObject body, int messageIndex) {
        return body.getJSONArray("messages").getJSONObject(messageIndex).getJSONArray("content");
    }

    @Test
    void aPlainQuestionBecomesOneUserMessageWithOneTextBlock() {
        JSONObject body = client.buildRequestBody("some context",
                List.of(BifrostClient.Message.user("name this method")), 0);

        assertEquals("claude-test", body.getString("model"));
        assertEquals("some context", body.getString("system"));
        assertEquals(1, body.getJSONArray("messages").length());
        assertEquals("user", firstMessage(body).getString("role"));

        JSONArray content = contentOf(body, 0);
        assertEquals(1, content.length());
        assertEquals("text", content.getJSONObject(0).getString("type"));
        assertEquals("name this method", content.getJSONObject(0).getString("text"));
    }

    @Test
    void aScreenshotIsSentAsAnImageBlockBeforeTheQuestion() {
        JSONObject body = client.buildRequestBody(null,
                List.of(BifrostClient.Message.userWithScreenshot("what do I tap?", "AAAAbase64")), 2000);

        JSONArray content = contentOf(body, 0);
        // Image first: the question is about the picture, so the model should have the picture
        // before it reads the question.
        assertEquals("image", content.getJSONObject(0).getString("type"));
        assertEquals("text", content.getJSONObject(1).getString("type"));

        JSONObject source = content.getJSONObject(0).getJSONObject("source");
        assertEquals("base64", source.getString("type"));
        assertEquals("image/png", source.getString("media_type"));
        assertEquals("AAAAbase64", source.getString("data"));
    }

    @Test
    void aDataUriScreenshotLosesItsPrefix() {
        JSONObject body = client.buildRequestBody(null,
                List.of(BifrostClient.Message.userWithScreenshot("look",
                        "data:image/png;base64,REALDATA")), 0);

        assertEquals("REALDATA",
                contentOf(body, 0).getJSONObject(0).getJSONObject("source").getString("data"));
    }

    @Test
    void aConversationKeepsItsTurnsAndTheirOrder() {
        JSONObject body = client.buildRequestBody("ctx", List.of(
                BifrostClient.Message.user("first"),
                BifrostClient.Message.assistant("I tapped the menu"),
                BifrostClient.Message.user("that did nothing — try again")), 4000);

        JSONArray messages = body.getJSONArray("messages");
        assertEquals(3, messages.length());
        assertEquals("user", messages.getJSONObject(0).getString("role"));
        assertEquals("assistant", messages.getJSONObject(1).getString("role"));
        assertEquals("user", messages.getJSONObject(2).getString("role"));
        assertEquals("I tapped the menu", contentOf(body, 1).getJSONObject(0).getString("text"));
    }

    @Test
    void aTokenBudgetIsHonouredButCapped() {
        assertEquals(4000, client.buildRequestBody(null,
                List.of(BifrostClient.Message.user("x")), 4000).getInt("max_tokens"));

        // Not a model limit — a cost one. A runaway loop asking for its maximum every turn is
        // the expensive failure here.
        assertEquals(BifrostClient.MAX_ALLOWED_TOKENS, client.buildRequestBody(null,
                List.of(BifrostClient.Message.user("x")), 10_000_000).getInt("max_tokens"));

        assertEquals(BifrostClient.DEFAULT_MAX_TOKENS, client.buildRequestBody(null,
                List.of(BifrostClient.Message.user("x")), 0).getInt("max_tokens"));
    }

    @Test
    void anEmptySystemContextIsLeftOutRatherThanSentBlank() {
        assertFalse(client.buildRequestBody("  ",
                List.of(BifrostClient.Message.user("x")), 0).has("system"));
    }

    @Test
    void aConversationThatDoesNotStartWithTheUserIsRefusedHereRatherThanRemotely() {
        IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class,
                () -> client.buildRequestBody(null,
                        List.of(BifrostClient.Message.assistant("I went first")), 0));
        assertTrue(thrown.getMessage().contains("open with a user message"), thrown.getMessage());

        assertThrows(IllegalArgumentException.class, () -> client.buildRequestBody(null, List.of(), 0));
    }

    @Test
    void theClientStaysOffWhenItIsDisabledOrHasNoKey() {
        properties.getBifrost().setEnabled(false);
        assertFalse(client.isEnabled());
        assertThrows(IllegalStateException.class, () -> client.ask("ctx", "question"));

        properties.getBifrost().setEnabled(true);
        properties.getBifrost().setApiKey("");
        assertFalse(client.isEnabled());

        // An unset env var leaves this null outside Spring; "is the model available" should
        // answer no rather than throw.
        properties.getBifrost().setApiKey(null);
        assertFalse(client.isEnabled());
    }

    /** Several pictures, each right after the caption that names it, and the question last. */
    @Test
    void captionedPicturesGoInOrderBeforeTheQuestion() {
        JSONObject body = client.buildRequestBody(null, List.of(BifrostClient.Message.userWithAttachments(
                "Which requirements?", List.of(
                        new BifrostClient.Attachment("PRD page 4", "data:image/png;base64,AAAA"),
                        new BifrostClient.Attachment("no picture", null),
                        new BifrostClient.Attachment("Figma screen: Buy Gold", "BBBB")))), 100);

        var content = body.getJSONArray("messages").getJSONObject(0).getJSONArray("content");
        assertEquals(5, content.length(), content.toString());
        assertEquals("PRD page 4", content.getJSONObject(0).getString("text"));
        assertEquals("AAAA", content.getJSONObject(1).getJSONObject("source").getString("data"));
        assertEquals("Figma screen: Buy Gold", content.getJSONObject(2).getString("text"));
        assertEquals("image", content.getJSONObject(3).getString("type"));
        assertEquals("Which requirements?", content.getJSONObject(4).getString("text"));
    }

    // --- streamed replies ---------------------------------------------------------------

    private static JSONObject stream(String events) throws Exception {
        return BifrostClient.readStream(new java.io.BufferedReader(new java.io.StringReader(events)));
    }

    @Test
    void requestsAreStreamedSoTheGatewayNeverSeesAnIdleConnection() {
        assertTrue(client.buildRequestBody(null, List.of(BifrostClient.Message.user("hi")), 100).getBoolean("stream"));
    }

    @Test
    void aStreamedReplyIsPutBackTogetherAsOneReply() throws Exception {
        JSONObject reply = stream("""
                event: message_start
                data: {"type":"message_start","message":{"content":[]}}

                event: content_block_start
                data: {"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":""}}

                data: {"type":"content_block_delta","index":0,"delta":{"type":"signature_delta","signature":"abc"}}

                event: ping
                data: {"type":"ping"}

                data: {"type":"content_block_start","index":1,"content_block":{"type":"text","text":""}}

                data: {"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"{\\"title\\":"}}

                data: {"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":" \\"Buy ₹ Gold\\"}"}}

                data: {"type":"message_delta","delta":{"stop_reason":"end_turn"}}

                data: {"type":"message_stop"}
                """);

        assertEquals("end_turn", reply.getString("stop_reason"));
        assertEquals("thinking", reply.getJSONArray("content").getJSONObject(0).getString("type"));
        assertEquals("{\"title\": \"Buy ₹ Gold\"}", reply.getJSONArray("content").getJSONObject(1).getString("text"));
    }

    @Test
    void anErrorPartWayThroughTheStreamIsAnErrorNotAShortAnswer() {
        var thrown = assertThrows(IllegalStateException.class, () -> stream("""
                data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"{\\"req"}}

                data: {"type":"error","error":{"type":"overloaded_error","message":"Overloaded"}}
                """));

        assertTrue(thrown.getMessage().contains("overloaded_error"), thrown.getMessage());
    }

    @Test
    void aPlainJsonBodyIsReadAsItIs() throws Exception {
        JSONObject reply = stream("{\"content\":[{\"type\":\"text\",\"text\":\"ok\"}],\n\"stop_reason\":\"end_turn\"}");

        assertEquals("ok", reply.getJSONArray("content").getJSONObject(0).getString("text"));
        assertThrows(IllegalStateException.class, () -> stream("{\"type\":\"error\",\"error\":{\"message\":\"no provider\"}}"));
    }

    @Test
    void anEffortIsSentOnlyWhenOneIsGiven() {
        var conversation = List.of(BifrostClient.Message.user("hi"));

        assertEquals("medium", client.buildRequestBody(null, conversation, 100, "medium")
                .getJSONObject("output_config").getString("effort"));
        assertFalse(client.buildRequestBody(null, conversation, 100).has("output_config"));
    }

    @Test
    void aLongSystemPromptIsMarkedForCaching() {
        JSONObject body = client.buildRequestBody("x".repeat(5000), List.of(BifrostClient.Message.user("q")), 0);

        JSONObject block = body.getJSONArray("system").getJSONObject(0);
        assertEquals("ephemeral", block.getJSONObject("cache_control").getString("type"));
        assertEquals(5000, block.getString("text").length());
    }
}
