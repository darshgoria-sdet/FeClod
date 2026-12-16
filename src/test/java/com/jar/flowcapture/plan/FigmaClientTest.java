package com.jar.flowcapture.plan;

import com.jar.flowcapture.config.FlowCaptureProperties;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Reading screens and their copy out of Figma's node tree, on saved replies. */
class FigmaClientTest {

    private final List<String> requested = new ArrayList<>();

    private static String frame(String id, String name, int x, int y, String children) {
        return """
                {"id":"%s","name":"%s","type":"FRAME","absoluteBoundingBox":{"x":%d,"y":%d,"width":360,"height":800},
                 "children":[%s]}""".formatted(id, name, x, y, children);
    }

    private static String text(String chars, int x, int y) {
        return """
                {"type":"TEXT","characters":"%s","absoluteBoundingBox":{"x":%d,"y":%d,"width":100,"height":20}}"""
                .formatted(chars, x, y);
    }

    /** A section holding three screens, laid out in a row, one with hidden copy. */
    private static final String SECTION = """
            {"nodes":{"6221:140727":{"document":{"id":"6221:140727","name":"Manual Buy Flow","type":"SECTION","children":[
            %s,
            %s,
            %s
            ]}}}}""".formatted(
            frame("2:2", "Coupon applied", 800, 10, text("You Pay", 20, 300) + "," + text("You Get", 200, 300)),
            frame("1:1", "Buy Gold", 0, 0, text("Buy Now", 250, 700) + "," + text("Instant Save", 20, 20) + ","
                    + text("Instant Save", 20, 20) + ","
                    + "{\"type\":\"TEXT\",\"visible\":false,\"characters\":\"Old header\",\"absoluteBoundingBox\":{\"x\":0,\"y\":0}}"),
            frame("3:3", "Minimum amount", 1600, 0, text("Minimum amount is ₹10", 20, 400)));

    private FigmaClient client(String nodesReply, int maxScreens, String token) {
        FlowCaptureProperties.Figma settings = new FlowCaptureProperties.Figma();
        settings.setToken(token);
        settings.setMaxScreens(maxScreens);
        FigmaClient.Http http = new FigmaClient.Http() {
            @Override
            public String json(String url, String t) {
                requested.add(url);
                if (url.contains("/v1/images/")) {
                    return "{\"images\":{\"1:1\":\"https://render/1\",\"2:2\":\"https://render/2\",\"3:3\":null}}";
                }
                return nodesReply;
            }

            @Override
            public byte[] bytes(String url) {
                return ("png of " + url).getBytes();
            }
        };
        return new FigmaClient(settings, http);
    }

    @Test
    void aSectionsFramesAreItsScreensInLayoutOrderWithTheirCopyTopToBottom() {
        var design = client(SECTION, 12, "t").read(new FigmaLink("FILE", "6221:140727"));

        assertEquals(List.of("Buy Gold", "Coupon applied", "Minimum amount"),
                design.screens().stream().map(FigmaDesign.Screen::name).toList());
        assertEquals(List.of("Instant Save", "Buy Now"), design.screens().get(0).texts(),
                "top to bottom, repeats dropped, hidden layers left out");
        assertEquals("png of https://render/1", new String(Base64.getDecoder().decode(design.screens().get(0).imageBase64())));
        assertNull(design.screens().get(2).imageBase64(), "a screen Figma could not render keeps its copy");
        assertTrue(design.asText().contains("[screen: Minimum amount]\n- Minimum amount is ₹10"));
    }

    @Test
    void theNodeIdIsSentAsTheApiWantsIt() {
        client(SECTION, 12, "t").read(new FigmaLink("FILE", "6221:140727"));

        assertTrue(requested.get(0).endsWith("/v1/files/FILE/nodes?ids=6221%3A140727"), requested.get(0));
        assertTrue(requested.get(1).contains("/v1/images/FILE?ids=1%3A1%2C2%3A2%2C3%3A3&format=png&scale=0.75"), requested.get(1));
    }

    @Test
    void screensPastTheLimitAreNamedNotSilentlyDropped() {
        var design = client(SECTION, 2, "t").read(new FigmaLink("FILE", "6221:140727"));

        assertEquals(2, design.screens().size());
        assertEquals(List.of("Minimum amount"), design.skipped());
    }

    @Test
    void aFrameHoldingPhoneSizedFramesIsABoardOfScreens() {
        String board = """
                {"nodes":{"9:9":{"document":%s}}}""".formatted(
                "{\"id\":\"9:9\",\"name\":\"Board\",\"type\":\"FRAME\",\"absoluteBoundingBox\":{\"x\":0,\"y\":0,\"width\":3000,\"height\":1000},"
                        + "\"children\":[" + frame("1:1", "A", 0, 0, "") + "," + frame("2:2", "B", 500, 0, "") + "]}");

        var design = client(board, 12, "t").read(new FigmaLink("FILE", "9:9"));

        assertEquals(List.of("A", "B"), design.screens().stream().map(FigmaDesign.Screen::name).toList());
    }

    @Test
    void aLinkToOneFrameIsOneScreen() {
        String one = "{\"nodes\":{\"1:1\":{\"document\":" + frame("1:1", "Buy Gold", 0, 0, text("Buy Now", 0, 0)) + "}}}";

        var design = client(one, 12, "t").read(new FigmaLink("FILE", "1:1"));

        assertEquals(1, design.screens().size());
        assertEquals("Buy Gold", design.screens().get(0).name());
    }

    @Test
    void withoutATokenNothingIsRequested() {
        var thrown = assertThrows(IllegalStateException.class,
                () -> client(SECTION, 12, "").read(new FigmaLink("FILE", "6221:140727")));

        assertTrue(thrown.getMessage().contains("FIGMA_TOKEN"));
        assertTrue(requested.isEmpty());
    }

    @Test
    void aNodeThatIsNotInTheFileSaysToCopyTheLinkAgain() {
        var thrown = assertThrows(IllegalArgumentException.class,
                () -> client("{\"nodes\":{\"1:1\":null}}", 12, "t").read(new FigmaLink("FILE", "1:1")));

        assertTrue(thrown.getMessage().contains("Copy the link again"));
    }

    /**
     * Laid out the way the Buy Gold redesign board is: a group header across the top, a caption
     * over each screen, every screen with the same frame name, and annotation frames and a
     * component sheet mixed in.
     */
    private static final String BOARD = """
            {"nodes":{"6459:15573":{"document":{"id":"6459:15573","name":"Manual Gold Buy Test 1","type":"SECTION","children":[
              {"id":"h1","name":"A.1","type":"INSTANCE","absoluteBoundingBox":{"x":0,"y":-750,"width":3000,"height":196},
               "children":[%s]},
              {"id":"c1","name":"A.1","type":"INSTANCE","absoluteBoundingBox":{"x":0,"y":-166,"width":360,"height":70},
               "children":[%s]},
              {"id":"c2","name":"A.1","type":"INSTANCE","absoluteBoundingBox":{"x":500,"y":-166,"width":360,"height":70},
               "children":[%s]},
              %s,
              %s,
              {"id":"sheet","name":"Coupon widget","type":"COMPONENT_SET","absoluteBoundingBox":{"x":-2600,"y":200,"width":400,"height":710},
               "children":[%s,%s,%s,%s]},
              %s
            ]}}}}""".formatted(
            text("Version A: Gold Buy Price at Top", 0, -750),
            text("Default state", 0, -166),
            text("Input too low", 500, -166),
            frame("1:1", "1 Manual Home_Default State", 0, 53, text("Buy Now", 0, 700)),
            frame("2:2", "1 Manual Home_Default State", 500, 53, text("Minimum amount is ₹10", 0, 400)),
            text("Apply", -2600, 300), text("Free gold", -2600, 320), text("View all", -2600, 340), text("Coupons", -2600, 360),
            frame("3:3", "Lonely screen", 3500, 53, text("x", 3500, 100)));

    @Test
    void screensOnABoardAreThePhoneFramesNamedByTheirCaptionAndGroup() {
        var design = client(BOARD, 40, "t").read(new FigmaLink("FILE", "6459:15573"));

        assertEquals(List.of("Version A: Gold Buy Price at Top › Default state",
                        "Version A: Gold Buy Price at Top › Input too low",
                        "Lonely screen"),
                design.screens().stream().map(FigmaDesign.Screen::name).toList(),
                "labels and the component sheet are not screens; a frame with no caption keeps its own name");
    }

    @Test
    void severalLinksShareOneLimitAndSayWhichSectionEachScreenIsFrom() {
        var design = client(SECTION, 2, "t").readAll(List.of(
                new FigmaLink("FILE", "6221:140727"), new FigmaLink("FILE", "6221:140727")));

        assertEquals(2, design.screens().size());
        assertTrue(design.screens().get(0).name().startsWith("Manual Buy Flow › "), design.screens().get(0).name());
        assertEquals(4, design.skipped().size(), "the rest are named, not silently dropped");
    }

    // --- calls are scarce: one of each, and a copy kept ------------------------------------

    @org.junit.jupiter.api.io.TempDir
    java.nio.file.Path cache;

    private boolean refuse;

    private FigmaClient cachingClient() {
        FlowCaptureProperties.Figma settings = new FlowCaptureProperties.Figma();
        settings.setToken("t");
        FigmaClient.Http http = new FigmaClient.Http() {
            @Override
            public String json(String url, String t) {
                requested.add(url);
                if (refuse) {
                    org.springframework.http.HttpHeaders headers = new org.springframework.http.HttpHeaders();
                    headers.add("Retry-After", "399675");
                    headers.add("X-Figma-Rate-Limit-Type", "low");
                    throw org.springframework.web.client.HttpClientErrorException.create(
                            org.springframework.http.HttpStatus.TOO_MANY_REQUESTS, "Too Many Requests", headers, new byte[0], null);
                }
                if (url.contains("/v1/images/")) return "{\"images\":{\"1:1\":\"https://render/1\",\"2:2\":\"https://render/2\"}}";
                return SECTION.replace("]}}}}", "]}},\"9:9\":{\"document\":" + frame("9:9", "Other", 0, 0, text("Hi", 0, 0)) + "}}}");
            }

            @Override
            public byte[] bytes(String url) {
                return ("png of " + url).getBytes();
            }
        };
        return new FigmaClient(settings, http, cache);
    }

    @Test
    void severalSectionsCostOneNodeCallAndOneRenderCall() {
        var design = cachingClient().readAll(List.of(new FigmaLink("FILE", "6221:140727"), new FigmaLink("FILE", "9:9")));

        assertEquals(2, requested.size(), requested.toString());
        assertTrue(requested.get(0).endsWith("nodes?ids=6221%3A140727%2C9%3A9"), requested.get(0));
        assertEquals(4, design.screens().size());
        assertEquals("Other › Other", design.screens().get(3).name());
    }

    @Test
    void whenFigmaRefusesTheSavedCopyIsUsedAndThePlanIsTold() {
        cachingClient().read(new FigmaLink("FILE", "6221:140727"));
        refuse = true;

        var design = cachingClient().read(new FigmaLink("FILE", "6221:140727"));

        assertEquals(3, design.screens().size());
        assertNotNull(design.screens().get(0).imageBase64(), "pictures saved last time are reused");
        assertTrue(design.notes().get(0).contains("read from the copy saved"), design.notes().toString());
        assertTrue(design.notes().get(0).contains("about 5 day(s)"), design.notes().toString());
    }

    @Test
    void withNothingSavedARefusalSaysWhyAndWhatFixesIt() {
        refuse = true;

        var thrown = assertThrows(FigmaClient.RateLimited.class, () -> cachingClient().read(new FigmaLink("FILE", "6221:140727")));

        assertTrue(thrown.getMessage().contains("View or Collab seat"), thrown.getMessage());
        assertTrue(thrown.getMessage().contains("Dev or Full seat"), thrown.getMessage());
    }
}
