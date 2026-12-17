package com.jar.flowcapture.unleash;

import com.jar.flowcapture.config.FlowCaptureProperties;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Unleash's admin API, held to one environment.
 *
 * A personal token can do whatever its owner can, production included, so the limit is kept here:
 * only the configured environment is ever used, and never one that is production by name or type.
 */
@Slf4j
@Service
public class UnleashClient {

    private final FlowCaptureProperties properties;

    public UnleashClient(FlowCaptureProperties properties) {
        this.properties = properties;
    }

    public boolean isConfigured() {
        var unleash = properties.getUnleash();
        return has(unleash.getUrl()) && has(unleash.getToken());
    }

    /** One flag as it stands in the configured environment. Changes nothing. */
    public JSONObject flag(String name) {
        String environment = environment();
        String project = projectOf(name);
        JSONObject feature = new JSONObject(call(HttpMethod.GET, uri("api", "admin", "projects", project, "features", name), null));
        JSONArray environments = feature.optJSONArray("environments");
        for (int i = 0; environments != null && i < environments.length(); i++) {
            JSONObject e = environments.getJSONObject(i);
            if (!environment.equals(e.optString("name"))) continue;
            if ("production".equalsIgnoreCase(e.optString("type"))) {
                throw new IllegalStateException("Unleash marks " + environment + " as a production environment, so it is not used.");
            }
            return new JSONObject().put("name", name).put("project", project).put("environment", environment)
                    .put("enabled", e.optBoolean("enabled"))
                    .put("strategies", e.optJSONArray("strategies") == null ? new JSONArray() : e.getJSONArray("strategies"))
                    .put("variants", e.optJSONArray("variants") == null ? new JSONArray() : e.getJSONArray("variants"));
        }
        throw new IllegalArgumentException("The flag " + name + " has no " + environment + " environment.");
    }

    /** Replaces the flag's rollout rule in the test environment. */
    void saveStrategy(JSONObject flag, JSONObject rule) {
        JSONObject body = new JSONObject();
        for (String field : List.of("name", "title", "disabled", "constraints", "parameters", "segments", "variants", "sortOrder")) {
            if (rule.has(field)) body.put(field, rule.get(field));
        }
        // Unleash keeps the old title, the run's mark, when the new one is null or left out.
        if (body.isNull("title")) body.put("title", "");
        call(HttpMethod.PUT, uri("api", "admin", "projects", flag.getString("project"), "features", flag.getString("name"),
                "environments", environment(), "strategies", rule.getString("id")), body.toString());
    }

    void setEnabled(JSONObject flag, boolean enabled) {
        call(HttpMethod.POST, uri("api", "admin", "projects", flag.getString("project"), "features", flag.getString("name"),
                "environments", environment(), enabled ? "on" : "off"), null);
    }

    String environment() {
        String environment = properties.getUnleash().getEnvironment();
        if (!has(environment) || environment.toLowerCase(Locale.ROOT).contains("prod")) {
            throw new IllegalStateException("Flags are only used in a test environment, never in production.");
        }
        return environment;
    }

    /** Names containing the text, for finding the real name of a flag a PRD calls something else. */
    public List<String> search(String text) {
        List<String> names = new ArrayList<>();
        JSONArray found = find(text);
        for (int i = 0; i < found.length(); i++) names.add(found.getJSONObject(i).optString("name"));
        return names;
    }

    /** Exact name only: a near match would be somebody else's flag. */
    private String projectOf(String name) {
        JSONArray found = find(name);
        for (int i = 0; i < found.length(); i++) {
            if (name.equals(found.getJSONObject(i).optString("name"))) return found.getJSONObject(i).getString("project");
        }
        throw new IllegalArgumentException("Unleash has no flag named " + name + ".");
    }

    private JSONArray find(String text) {
        URI search = UriComponentsBuilder.fromUriString(properties.getUnleash().getUrl())
                .pathSegment("api", "admin", "search", "features")
                .queryParam("query", "{q}").queryParam("limit", 100).encode().buildAndExpand(text).toUri();
        JSONArray found = new JSONObject(call(HttpMethod.GET, search, null)).optJSONArray("features");
        return found == null ? new JSONArray() : found;
    }

    private URI uri(String... segments) {
        return UriComponentsBuilder.fromUriString(properties.getUnleash().getUrl())
                .pathSegment(segments).encode().build().toUri();
    }

    /** Every request goes through here. Overridden in tests by an Unleash in memory. */
    String call(HttpMethod method, URI uri, String body) {
        if (!isConfigured()) throw new IllegalStateException("Add your Unleash URL and token on the Setup page first.");
        var timeouts = new SimpleClientHttpRequestFactory();
        timeouts.setConnectTimeout(8_000);
        timeouts.setReadTimeout(20_000);
        HttpHeaders headers = new HttpHeaders();
        headers.set("Authorization", properties.getUnleash().getToken());
        headers.set("Accept", "application/json");
        if (body != null) headers.set("Content-Type", "application/json");
        try {
            String reply = new RestTemplate(timeouts).exchange(uri, method, new HttpEntity<>(body, headers), String.class).getBody();
            return reply == null ? "" : reply;
        } catch (HttpStatusCodeException e) {
            throw new IllegalStateException("Unleash answered " + e.getStatusCode().value() + ": " + reason(e.getResponseBodyAsString()));
        } catch (org.springframework.web.client.ResourceAccessException e) {
            throw new IllegalStateException("Could not reach Unleash. Check your network or VPN.");
        }
    }

    private static String reason(String body) {
        try {
            JSONObject o = new JSONObject(body);
            JSONArray details = o.optJSONArray("details");
            String detail = details == null || details.isEmpty() ? "" : details.getJSONObject(0).optString("message");
            return detail.isBlank() ? o.optString("message", "no reason given") : detail;
        } catch (JSONException e) {
            return "no reason given";
        }
    }

    private static boolean has(String s) {
        return s != null && !s.isBlank();
    }
}
