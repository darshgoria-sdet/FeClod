package com.jar.flowcapture.settings;

import com.jar.flowcapture.config.FlowCaptureProperties;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONException;
import org.json.JSONObject;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestTemplate;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Each person's own keys, entered on the Setup page.
 *
 * Kept in ~/.flow-capture-studio/secrets.env, readable only by its owner and outside the repo,
 * so a key cannot be committed or shared along with the tool. A saved key is never sent back to
 * the page; only whether there is one, and its last four characters.
 *
 * The file wins over the environment: somebody who just saved a new key on the page expects the
 * next launch to use it, not an older one their shell still exports.
 */
@Slf4j
@Service
public class KeysService {

    static final String BIFROST_KEY = "FLOW_CAPTURE_BIFROST_KEY";
    static final String BIFROST_MODEL = "FLOW_CAPTURE_BIFROST_MODEL";
    static final String FIGMA_TOKEN = "FIGMA_TOKEN";
    static final String UNLEASH_URL = "UNLEASH_URL";
    static final String UNLEASH_TOKEN = "UNLEASH_TOKEN";

    /** The file can be sourced by a shell, so nothing a shell would act on gets into it. */
    private static final Pattern SAFE = Pattern.compile("[A-Za-z0-9._~+/=:@-]+");
    private static final Pattern LINE = Pattern.compile("^\\s*(?:export\\s+)?([A-Z][A-Z0-9_]*)=(.*)$");

    /** Whether a key works. ok is null when it could not be checked, which is not a "no". */
    public record Check(Boolean ok, String message) {}

    private final FlowCaptureProperties properties;
    private final Path file;

    @org.springframework.beans.factory.annotation.Autowired
    public KeysService(FlowCaptureProperties properties) {
        this(properties, Paths.get(System.getProperty("user.home"), ".flow-capture-studio", "secrets.env"));
    }

    KeysService(FlowCaptureProperties properties, Path file) {
        this.properties = properties;
        this.file = file;
    }

    @PostConstruct
    void load() {
        try {
            Map<String, String> saved = read();
            if (has(saved, BIFROST_KEY)) properties.getBifrost().setApiKey(saved.get(BIFROST_KEY));
            if (has(saved, BIFROST_MODEL)) properties.getBifrost().setModel(saved.get(BIFROST_MODEL));
            if (has(saved, FIGMA_TOKEN)) properties.getFigma().setToken(saved.get(FIGMA_TOKEN));
            if (has(saved, UNLEASH_URL)) properties.getUnleash().setUrl(saved.get(UNLEASH_URL));
            if (has(saved, UNLEASH_TOKEN)) properties.getUnleash().setToken(saved.get(UNLEASH_TOKEN));
        } catch (IOException e) {
            log.warn("Could not read the saved keys: {}", e.getMessage());
        }
    }

    /** Null leaves a value as it is, so saving one key never disturbs the other. */
    public synchronized void save(String bifrostKey, String bifrostModel, String figmaToken,
                                  String unleashUrl, String unleashToken) {
        Map<String, String> changes = new LinkedHashMap<>();
        put(changes, BIFROST_KEY, bifrostKey, "Bifrost API key");
        put(changes, BIFROST_MODEL, bifrostModel, "model name");
        put(changes, FIGMA_TOKEN, figmaToken, "Figma token");
        put(changes, UNLEASH_URL, unleashRoot(unleashUrl), "Unleash URL");
        put(changes, UNLEASH_TOKEN, unleashToken, "Unleash token");
        if (changes.isEmpty()) return;
        try {
            Map<String, String> all = read();
            all.putAll(changes);
            write(all);
        } catch (IOException e) {
            throw new IllegalStateException("Could not save to " + file + ": " + e.getMessage(), e);
        }
        load();
    }

    private static void put(Map<String, String> changes, String name, String raw, String label) {
        if (raw == null || raw.isBlank()) return;
        String value = raw.trim();
        if (!SAFE.matcher(value).matches()) {
            throw new IllegalArgumentException("That " + label + " has spaces or characters a key does not have. "
                    + "Copy it again and paste only the key.");
        }
        changes.put(name, value);
    }

    /** Any page of the Unleash site will do; only its scheme and host are kept. */
    static String unleashRoot(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            URI uri = URI.create(raw.trim());
            if ("https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null && uri.getUserInfo() == null) {
                return "https://" + uri.getHost() + (uri.getPort() == -1 ? "" : ":" + uri.getPort());
            }
        } catch (IllegalArgumentException ignored) {
            // said below
        }
        throw new IllegalArgumentException("The Unleash URL should start with https://, "
                + "like the address you see when Unleash is open in your browser.");
    }

    /** What the page may show about a key: never the key. */
    public static Map<String, Object> describe(String value) {
        boolean set = value != null && !value.isBlank();
        return Map.of("set", set, "ending", set && value.length() >= 12 ? value.substring(value.length() - 4) : "");
    }

    /** Listing models costs nothing and needs a valid key. */
    public Check checkBifrost() {
        var bifrost = properties.getBifrost();
        if (bifrost.getApiKey() == null || bifrost.getApiKey().isBlank()) return new Check(false, "No key yet.");
        String root = bifrost.getBaseUrl().replaceFirst("/anthropic/?$", "");
        try {
            String reply = get(root + "/v1/models", "x-api-key", bifrost.getApiKey());
            var models = new JSONObject(reply).optJSONArray("data");
            for (int i = 0; models != null && i < models.length(); i++) {
                if (bifrost.getModel().equals(models.getJSONObject(i).optString("id"))) {
                    return new Check(true, "Key works.");
                }
            }
            return new Check(false, "The key works, but it is not allowed to use " + bifrost.getModel() + ".");
        } catch (HttpClientErrorException.Unauthorized | HttpClientErrorException.Forbidden e) {
            return new Check(false, "Bifrost does not accept this key.");
        } catch (Exception e) {
            log.warn("Could not check the Bifrost key: {}", e.getClass().getSimpleName());
            return new Check(null, "Could not reach Bifrost to check the key. Check your network or VPN.");
        }
    }

    /**
     * /v1/me is not one of the calls a low-tier token runs out of. A token with only the scope
     * this tool asks for is refused there for its scope, which still proves the token is real.
     */
    public Check checkFigma() {
        String token = properties.getFigma().getToken();
        if (token == null || token.isBlank()) return new Check(null, "No token yet. Plans can still be drafted from the PRD alone.");
        try {
            get(properties.getFigma().getBaseUrl() + "/v1/me", "X-Figma-Token", token);
            return new Check(true, "Token works.");
        } catch (HttpClientErrorException e) {
            return figmaRefusal(e.getStatusCode().value(), e.getResponseBodyAsString());
        } catch (Exception e) {
            log.warn("Could not check the Figma token: {}", e.getClass().getSimpleName());
            return new Check(null, "Could not reach Figma to check the token.");
        }
    }

    static Check figmaRefusal(int status, String body) {
        if (status == 403 && body != null && body.contains("Invalid scope")) {
            return body.contains("file_content:read") || body.contains("files:read\"")
                    ? new Check(true, "Token works.")
                    : new Check(false, "The token is missing the \"File content: read\" scope. Create a new one with it.");
        }
        if (status == 429) return new Check(null, "Figma is limiting this token right now, so it could not be checked.");
        return new Check(false, "Figma does not accept this token.");
    }

    /** Reads who the token belongs to and what they may do. Changes nothing in Unleash. */
    public Check checkUnleash() {
        String url = properties.getUnleash().getUrl();
        String token = properties.getUnleash().getToken();
        boolean noUrl = url == null || url.isBlank();
        boolean noToken = token == null || token.isBlank();
        if (noUrl && noToken) return new Check(null, "Not set. Flags have to be set by hand.");
        if (noUrl) return new Check(false, "Add the Unleash URL too.");
        if (noToken) return new Check(false, "Add your Unleash token too.");
        try {
            return unleashAccess(get(url + "/api/admin/user", "Authorization", token));
        } catch (HttpClientErrorException.Unauthorized | HttpClientErrorException.Forbidden e) {
            return new Check(false, "Unleash does not accept this token.");
        } catch (HttpClientErrorException.NotFound e) {
            return new Check(false, "No Unleash was found at " + url + ".");
        } catch (Exception e) {
            log.warn("Could not check the Unleash token: {}", e.getClass().getSimpleName());
            return new Check(null, "Could not reach Unleash to check the token. Check the URL, your network or VPN.");
        }
    }

    /** A sign-in page in front of Unleash also answers 200, so only Unleash's own reply counts. */
    static Check unleashAccess(String reply) {
        JSONObject body;
        try {
            body = new JSONObject(reply == null ? "" : reply);
        } catch (JSONException e) {
            body = new JSONObject();
        }
        if (body.optJSONObject("user") == null) {
            return new Check(false, "That address answered, but not as Unleash. It may be a sign-in page in front of it.");
        }
        var permissions = body.optJSONArray("permissions");
        Set<String> environments = new TreeSet<>();
        for (int i = 0; permissions != null && i < permissions.length(); i++) {
            JSONObject p = permissions.optJSONObject(i);
            if (p == null) continue;
            if ("ADMIN".equals(p.optString("permission"))) {
                return new Check(true, "Token works. It is an admin's, so it can change every environment, production included.");
            }
            if ("UPDATE_FEATURE_ENVIRONMENT_VARIANTS".equals(p.optString("permission"))) {
                environments.add(p.optString("environment", "").isBlank() ? "all environments" : p.optString("environment"));
            }
        }
        return environments.isEmpty()
                ? new Check(true, "Token works, but Unleash lists no permission to change variants.")
                : new Check(true, "Token works. Can change variants in: " + String.join(", ", environments) + ".");
    }

    private static String get(String url, String header, String value) {
        var timeouts = new SimpleClientHttpRequestFactory();
        timeouts.setConnectTimeout(8_000);
        timeouts.setReadTimeout(15_000);
        HttpHeaders headers = new HttpHeaders();
        headers.set(header, value);
        return new RestTemplate(timeouts)
                .exchange(URI.create(url), HttpMethod.GET, new HttpEntity<>(headers), String.class).getBody();
    }

    private static boolean has(Map<String, String> values, String name) {
        return values.get(name) != null && !values.get(name).isBlank();
    }

    private Map<String, String> read() throws IOException {
        Map<String, String> values = new LinkedHashMap<>();
        if (!Files.isRegularFile(file)) return values;
        for (String line : Files.readAllLines(file)) {
            var m = LINE.matcher(line);
            if (!m.matches()) continue;
            String value = m.group(2).trim();
            if (value.length() >= 2 && (value.startsWith("\"") && value.endsWith("\"")
                    || value.startsWith("'") && value.endsWith("'"))) {
                value = value.substring(1, value.length() - 1);
            }
            values.put(m.group(1), value);
        }
        return values;
    }

    private void write(Map<String, String> values) throws IOException {
        Files.createDirectories(file.getParent());
        StringBuilder out = new StringBuilder("# Your own keys for Flow Capture Studio. Never share or commit this file.\n");
        values.forEach((name, value) -> out.append("export ").append(name).append("='")
                .append(value.replace("'", "'\\''")).append("'\n"));
        // Private from the moment it exists, and swapped in whole so a crash cannot leave half a file.
        Path fresh = Files.createTempFile(file.getParent(), "secrets", ".tmp",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        try {
            Files.writeString(fresh, out);
            Files.move(fresh, file, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(fresh);
        }
    }
}
