package com.jar.flowcapture.plan;

import com.jar.flowcapture.config.FlowCaptureProperties;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestTemplate;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Reads a design through Figma's REST API.
 *
 * REST rather than the Figma MCP server: the studio is a server the QA team uses without an
 * assistant attached, and reading the JSON ourselves means only the copy and one picture per
 * screen reach the model, instead of whatever a tool chose to return.
 *
 * Calls are scarce. Since 2025 a token whose account has a View or Collab seat gets a handful
 * of reads a month, and even Dev and Full seats are limited per minute. So: every section of
 * a plan in ONE node call and ONE render call, and everything read is kept on disk. When
 * Figma refuses, the last copy read is used instead and the plan says so; drafting a plan
 * twice, or drafting a second plan from the same design, costs nothing.
 */
@Slf4j
@Service
public class FigmaClient {

    /** The network, behind a seam so the tree walk can be tested on a saved reply. */
    interface Http {
        String json(String url, String token);

        byte[] bytes(String url);
    }

    private static final Set<String> CONTAINERS = Set.of("CANVAS", "SECTION", "GROUP");
    private static final Set<String> SCREENS = Set.of("FRAME", "COMPONENT", "INSTANCE", "COMPONENT_SET");
    /** More copy than this on one screen is a list or a table; the first part says what it is. */
    static final int MAX_TEXTS_PER_SCREEN = 80;
    private static final int MAX_TEXT_LENGTH = 200;
    private static final double ROW_BAND = 300.0;

    private final FlowCaptureProperties.Figma settings;
    private final Http http;
    /** Null: nothing kept (tests that do not care). */
    private final Path cacheDir;

    @org.springframework.beans.factory.annotation.Autowired
    public FigmaClient(FlowCaptureProperties properties) {
        this(properties.getFigma(), new RestHttp(),
                Paths.get(System.getProperty("user.home"), ".flow-capture-studio", "figma-cache"));
    }

    FigmaClient(FlowCaptureProperties.Figma settings, Http http) {
        this(settings, http, null);
    }

    FigmaClient(FlowCaptureProperties.Figma settings, Http http, Path cacheDir) {
        this.settings = settings;
        this.http = http;
        this.cacheDir = cacheDir;
    }

    public boolean isConfigured() {
        return settings.getToken() != null && !settings.getToken().isBlank();
    }

    /** Figma refused because the token's allowance is used up. */
    public static class RateLimited extends IllegalStateException {
        RateLimited(String message) {
            super(message);
        }
    }

    public FigmaDesign read(FigmaLink link) {
        return readAll(List.of(link));
    }

    /**
     * One design from one or more sections of the same file. With several, each screen's name
     * starts with its section, since two sections often caption screens the same way.
     */
    public FigmaDesign readAll(List<FigmaLink> links) {
        if (!isConfigured()) {
            throw new IllegalStateException("No Figma token is set. Create a read-only personal access token in "
                    + "Figma (Settings > Security) and add it on the Setup page.");
        }
        if (links.isEmpty()) throw new IllegalArgumentException("No Figma link to read");
        String fileKey = links.get(0).fileKey();
        if (links.stream().anyMatch(l -> !l.fileKey().equals(fileKey))) {
            throw new IllegalArgumentException("All Figma links of one plan must be in the same Figma file.");
        }
        List<String> notes = new ArrayList<>();
        Map<String, JSONObject> roots = nodes(fileKey, links.stream().map(FigmaLink::nodeId).toList(), notes);

        // Screens of every section first, then one render call for all of them.
        boolean prefix = links.size() > 1;
        List<JSONObject> kept = new ArrayList<>();
        List<String> keptNames = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        List<String> names = new ArrayList<>();
        for (FigmaLink link : links) {
            JSONObject root = roots.get(link.nodeId());
            names.add(root.optString("name"));
            List<JSONObject> found = new ArrayList<>();
            collectScreens(root, true, found);
            // A section on a real design board mixes screens with annotation labels, component
            // sheets and keyboards. When it has phone-sized frames, those are the screens.
            List<JSONObject> phones = found.stream().filter(FigmaClient::isPhoneSized).toList();
            if (!phones.isEmpty()) found = new ArrayList<>(phones);
            List<Label> labels = new ArrayList<>();
            collectLabels(root, labels);
            for (JSONObject node : found) {
                String name = (prefix ? root.optString("name") + " › " : "") + screenName(node, labels);
                if (kept.size() < settings.getMaxScreens()) {
                    kept.add(node);
                    keptNames.add(name);
                } else {
                    skipped.add(name);
                }
            }
        }

        Map<String, String> images = images(fileKey, kept.stream().map(n -> n.optString("id")).toList(), notes);
        List<FigmaDesign.Screen> screens = new ArrayList<>();
        for (int i = 0; i < kept.size(); i++) {
            String id = kept.get(i).optString("id");
            screens.add(new FigmaDesign.Screen(id, keptNames.get(i), textsOf(kept.get(i)), images.get(id)));
        }
        log.info("Read Figma {} {}: {} screens, {} skipped", fileKey, links, screens.size(), skipped.size());
        return new FigmaDesign(fileKey, String.join(",", links.stream().map(FigmaLink::nodeId).toList()),
                String.join(" + ", names), screens, skipped, notes);
    }

    // --- calls, and the copy kept of them ------------------------------------------------

    private Map<String, JSONObject> nodes(String fileKey, List<String> ids, List<String> notes) {
        Map<String, JSONObject> roots = new LinkedHashMap<>();
        try {
            String joined = URLEncoder.encode(String.join(",", ids), StandardCharsets.UTF_8);
            JSONObject reply = new JSONObject(call(settings.getBaseUrl() + "/v1/files/" + fileKey + "/nodes?ids=" + joined));
            JSONObject all = reply.optJSONObject("nodes");
            for (String id : ids) {
                JSONObject wrapper = all == null ? null : all.optJSONObject(id);
                if (wrapper == null || wrapper.optJSONObject("document") == null) {
                    throw new IllegalArgumentException("Figma has no node " + id + " in that file. "
                            + "Copy the link again from the frame or section itself.");
                }
                roots.put(id, wrapper.getJSONObject("document"));
                save(fileKey, "node-" + safe(id) + ".json", wrapper.toString().getBytes(StandardCharsets.UTF_8));
            }
            return roots;
        } catch (RateLimited limited) {
            for (String id : ids) {
                byte[] saved = load(fileKey, "node-" + safe(id) + ".json");
                if (saved == null) throw limited;
                roots.put(id, new JSONObject(new String(saved, StandardCharsets.UTF_8)).getJSONObject("document"));
            }
            notes.add("Figma refused to answer (" + limited.getMessage() + "), so the design was read from the copy "
                    + "saved " + savedAt(fileKey, "node-" + safe(ids.get(0)) + ".json")
                    + ". Changes made in Figma since then are not in this plan.");
            return roots;
        }
    }

    /** Pictures by node id; a screen whose picture cannot be had keeps its copy. */
    private Map<String, String> images(String fileKey, List<String> ids, List<String> notes) {
        Map<String, String> out = new LinkedHashMap<>();
        if (ids.isEmpty()) return out;
        JSONObject urls = null;
        try {
            String joined = URLEncoder.encode(String.join(",", ids), StandardCharsets.UTF_8);
            JSONObject reply = new JSONObject(call(settings.getBaseUrl() + "/v1/images/" + fileKey
                    + "?ids=" + joined + "&format=png&scale=" + settings.getImageScale()));
            urls = reply.optJSONObject("images");
        } catch (RateLimited limited) {
            notes.add("Figma would not render the screens (" + limited.getMessage() + "); pictures saved earlier "
                    + "were used where there were any.");
        }
        int missing = 0;
        for (String id : ids) {
            String file = "image-" + safe(id) + ".png";
            byte[] png = urls == null ? null : download(urls.optString(id, null));
            if (png != null) save(fileKey, file, png);
            else png = load(fileKey, file);
            if (png != null) out.put(id, Base64.getEncoder().encodeToString(png));
            else missing++;
        }
        if (missing > 0) notes.add(missing + " screen(s) went to the model without a picture, only their copy.");
        return out;
    }

    private byte[] download(String url) {
        if (url == null || url.isBlank() || "null".equals(url)) return null;
        try {
            return http.bytes(url);
        } catch (Exception e) {
            log.warn("Could not download a Figma render: {}", e.getMessage());
            return null;
        }
    }

    private String call(String url) {
        try {
            return http.json(url, settings.getToken());
        } catch (HttpClientErrorException.Unauthorized e) {
            throw new IllegalStateException("Figma does not accept this token. Put a new one on the Setup page.");
        } catch (HttpClientErrorException.Forbidden e) {
            throw new IllegalStateException("Figma refused the token. Check it on the Setup page, and that the account "
                    + "it belongs to can open this file.");
        } catch (HttpClientErrorException.NotFound e) {
            throw new IllegalArgumentException("Figma has no such file. Check the link.");
        } catch (HttpClientErrorException.TooManyRequests e) {
            throw rateLimited(e.getResponseHeaders());
        }
    }

    static RateLimited rateLimited(HttpHeaders headers) {
        String type = headers == null ? null : headers.getFirst("X-Figma-Rate-Limit-Type");
        String retry = headers == null ? null : headers.getFirst("Retry-After");
        String wait = "";
        try {
            long seconds = Long.parseLong(retry == null ? "" : retry.trim());
            wait = seconds >= 86_400 ? " for about " + Math.round(seconds / 86_400.0) + " day(s)"
                    : seconds >= 3_600 ? " for about " + Math.round(seconds / 3_600.0) + " hour(s)"
                    : " for about " + Math.max(1, Math.round(seconds / 60.0)) + " minute(s)";
        } catch (NumberFormatException ignored) {
            // no usable Retry-After; say nothing about how long
        }
        String why = "low".equalsIgnoreCase(type)
                ? " The token's account has a View or Collab seat, which Figma allows only a few API reads a month;"
                + " a token from an account with a Dev or Full seat avoids this."
                : "";
        return new RateLimited("Figma's API limit for this token is used up" + wait + "." + why
                + " Or draft a new plan with screenshots of the design instead of the link.");
    }

    private void save(String fileKey, String name, byte[] bytes) {
        if (cacheDir == null) return;
        try {
            Path dir = cacheDir.resolve(safe(fileKey));
            Files.createDirectories(dir);
            Files.write(dir.resolve(name), bytes);
        } catch (IOException e) {
            log.warn("Could not keep a copy of a Figma read: {}", e.getMessage());
        }
    }

    private byte[] load(String fileKey, String name) {
        if (cacheDir == null) return null;
        Path file = cacheDir.resolve(safe(fileKey)).resolve(name);
        try {
            return Files.isRegularFile(file) ? Files.readAllBytes(file) : null;
        } catch (IOException e) {
            return null;
        }
    }

    private String savedAt(String fileKey, String name) {
        if (cacheDir == null) return "earlier";
        try {
            Instant when = Files.getLastModifiedTime(cacheDir.resolve(safe(fileKey)).resolve(name)).toInstant();
            return "on " + when.toString().substring(0, 16).replace('T', ' ') + " UTC";
        } catch (IOException e) {
            return "earlier";
        }
    }

    /** Node ids hold ':' and file keys are opaque; neither should reach a file name raw. */
    static String safe(String raw) {
        return raw.replaceAll("[^A-Za-z0-9_-]", "-");
    }

    /**
     * Which nodes are screens.
     *
     * A link can point at a page, a section of frames, or one frame. A frame that holds two or
     * more phone-sized frames is a board of screens laid out together, not a screen itself —
     * designers do that as often as they use sections.
     */
    static void collectScreens(JSONObject node, boolean isRoot, List<JSONObject> out) {
        if (!node.optBoolean("visible", true)) return;
        String type = node.optString("type");
        JSONArray children = node.optJSONArray("children");
        if (CONTAINERS.contains(type) || (isRoot && SCREENS.contains(type) && phoneFrames(children) >= 2)) {
            if (children == null) return;
            List<JSONObject> ordered = new ArrayList<>();
            for (int i = 0; i < children.length(); i++) ordered.add(children.getJSONObject(i));
            // Row by row, left to right in each: the order designers lay a flow out in. Frames in
            // one row rarely share an exact y, so rows are bands rather than exact values.
            ordered.sort(Comparator.comparingLong((JSONObject n) -> Math.round(box(n, "y") / ROW_BAND))
                    .thenComparingDouble(n -> box(n, "x")));
            for (JSONObject child : ordered) collectScreens(child, false, out);
            return;
        }
        if (SCREENS.contains(type)) out.add(node);
    }

    /**
     * A screen-sized frame. Component sets are excluded: on a real board they are the design
     * system sheets (every state of the coupon widget side by side), often phone-sized too.
     */
    static boolean isPhoneSized(JSONObject node) {
        if ("COMPONENT_SET".equals(node.optString("type"))) return false;
        double w = box(node, "width"), h = box(node, "height");
        return w >= 300 && w <= 500 && h >= 560;
    }

    /** A piece of annotation text on the board, where it sits. */
    record Label(String text, double x, double y, double width, double height) {
        double bottom() {
            return y + height;
        }
    }

    /**
     * The board's annotations: every node outside a screen that carries text and is not
     * itself a screen. Designers caption each screen ("Input too low") and head each group
     * ("Version B: Gold Buy Price with Input Box"); those captions are what tells eighteen
     * frames all called "1 Manual Home_Default State" apart.
     */
    static void collectLabels(JSONObject node, List<Label> out) {
        if (!node.optBoolean("visible", true)) return;
        String type = node.optString("type");
        if (SCREENS.contains(type) && isPhoneSized(node)) return;
        if ("TEXT".equals(type) || (SCREENS.contains(type) && !isPhoneSized(node))) {
            List<String> texts = textsOf(node);
            if (!texts.isEmpty() && texts.size() <= 3) {
                out.add(new Label(String.join(" ", texts), box(node, "x"), box(node, "y"),
                        box(node, "width"), box(node, "height")));
                return;
            }
        }
        JSONArray children = node.optJSONArray("children");
        if (children == null) return;
        for (int i = 0; i < children.length(); i++) collectLabels(children.getJSONObject(i), out);
    }

    /**
     * "group › caption", from the nearest label above the screen that spans it: the narrowest
     * is its caption, a wider one further up its group. The frame's own name is used when
     * there is no caption, and kept in brackets when it says something the caption does not.
     */
    static String screenName(JSONObject screen, List<Label> labels) {
        double x = box(screen, "x"), y = box(screen, "y"), w = box(screen, "width");
        double centre = x + w / 2;
        Label caption = null;
        List<Label> groups = new ArrayList<>();
        for (Label label : labels) {
            boolean above = label.bottom() <= y + 1 && y - label.bottom() <= 1200;
            boolean spans = label.x() - 20 <= centre && centre <= label.x() + label.width() + 20;
            if (!above || !spans) continue;
            if (label.width() <= w * 1.5) {
                if (caption == null || label.bottom() > caption.bottom()) caption = label;
            } else {
                groups.add(label);
            }
        }
        // Outermost first, and at most two levels: "Version B › Edge Cases › Input too low".
        // The outer one is often what matters most — on the Buy Gold board it is the variant.
        groups.sort(java.util.Comparator.comparingDouble(Label::bottom));
        if (groups.size() > 2) groups = groups.subList(groups.size() - 2, groups.size());
        String own = screen.optString("name", "").trim();
        if (caption == null && groups.isEmpty()) return own;
        StringBuilder name = new StringBuilder();
        for (Label group : groups) name.append(shorten(group.text())).append(" › ");
        name.append(caption != null ? caption.text() : own);
        return name.toString();
    }

    /** "Version A: Gold Buy Price at Top" is kept whole; a paragraph is cut to its first part. */
    private static String shorten(String text) {
        return text.length() <= 70 ? text : text.substring(0, 70) + "…";
    }

    private static int phoneFrames(JSONArray children) {
        if (children == null) return 0;
        int count = 0;
        for (int i = 0; i < children.length(); i++) {
            JSONObject child = children.getJSONObject(i);
            if (!SCREENS.contains(child.optString("type"))) continue;
            double w = box(child, "width"), h = box(child, "height");
            if (w >= 300 && w <= 500 && h >= 560) count++;
        }
        return count;
    }

    private static double box(JSONObject node, String key) {
        JSONObject box = node.optJSONObject("absoluteBoundingBox");
        return box == null ? 0 : box.optDouble(key, 0);
    }

    /** Every visible piece of copy, top to bottom then left to right, without repeats in a row. */
    static List<String> textsOf(JSONObject screen) {
        List<JSONObject> textNodes = new ArrayList<>();
        collectTexts(screen, textNodes);
        textNodes.sort(Comparator.comparingDouble((JSONObject n) -> box(n, "y")).thenComparingDouble(n -> box(n, "x")));
        List<String> texts = new ArrayList<>();
        for (JSONObject node : textNodes) {
            String text = node.optString("characters", "").replaceAll("\\s+", " ").trim();
            if (text.isEmpty()) continue;
            if (text.length() > MAX_TEXT_LENGTH) text = text.substring(0, MAX_TEXT_LENGTH) + "…";
            if (!texts.isEmpty() && texts.get(texts.size() - 1).equals(text)) continue;
            texts.add(text);
            if (texts.size() == MAX_TEXTS_PER_SCREEN) break;
        }
        return texts;
    }

    private static void collectTexts(JSONObject node, List<JSONObject> out) {
        if (!node.optBoolean("visible", true)) return;
        if ("TEXT".equals(node.optString("type"))) {
            out.add(node);
            return;
        }
        JSONArray children = node.optJSONArray("children");
        if (children == null) return;
        for (int i = 0; i < children.length(); i++) collectTexts(children.getJSONObject(i), out);
    }

    private static final class RestHttp implements Http {
        private final RestTemplate rest = new RestTemplate();

        @Override
        public String json(String url, String token) {
            HttpHeaders headers = new HttpHeaders();
            headers.set("X-Figma-Token", token);
            return rest.exchange(java.net.URI.create(url), HttpMethod.GET, new HttpEntity<>(headers), String.class).getBody();
        }

        @Override
        public byte[] bytes(String url) {
            return rest.getForObject(java.net.URI.create(url), byte[].class);
        }
    }
}
