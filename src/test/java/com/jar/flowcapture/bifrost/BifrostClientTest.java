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
}
