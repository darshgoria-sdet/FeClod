package com.jar.flowcapture.unleash;

import com.jar.flowcapture.config.FlowCaptureProperties;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.http.HttpMethod;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;

/** One flag, in memory, answering the same requests Unleash does. */
public class FakeUnleash extends UnleashClient {

    public final List<String> writes = new ArrayList<>();
    public JSONObject environment;
    public boolean refuseToggle;
    private final FlowCaptureProperties properties;

    public FakeUnleash() {
        this(new FlowCaptureProperties());
    }

    private FakeUnleash(FlowCaptureProperties properties) {
        super(properties);
        this.properties = properties;
        properties.getUnleash().setUrl("https://unleash.example.com");
        properties.getUnleash().setToken("user:test");
        environment = new JSONObject("""
                {"name":"development","type":"development","enabled":false,"strategies":[{"id":"s1","name":"flexibleRollout",
                 "title":null,"disabled":false,"constraints":[],"segments":[],"parameters":{"rollout":"50","stickiness":"default"},
                 "variants":[
                  {"name":"CONTROL","weight":1000,"weightType":"variable","stickiness":"default","payload":{"type":"json","value":"{\\"amount\\":100}"}},
                  {"name":"TEST","weight":0,"weightType":"fix","stickiness":"default","payload":{"type":"json","value":"{\\"amount\\":200}"}}]}]}""");
    }

    void useEnvironment(String name) {
        properties.getUnleash().setEnvironment(name);
    }

    public JSONObject rule() {
        return environment.getJSONArray("strategies").getJSONObject(0);
    }

    @Override
    String call(HttpMethod method, URI uri, String body) {
        String path = uri.getPath();
        if (method != HttpMethod.GET) writes.add(method + " " + path);
        if (path.endsWith("/search/features")) {
            return "{\"features\":[{\"name\":\"locker-cta\",\"project\":\"default\"},{\"name\":\"locker-cta-old\",\"project\":\"other\"}]}";
        }
        if (method == HttpMethod.PUT) {
            JSONObject rule = new JSONObject(body).put("id", "s1");
            // As the real one does: a null title leaves the old one.
            if (rule.isNull("title")) rule.put("title", rule().opt("title"));
            environment.put("strategies", new JSONArray().put(rule));
        } else if (method == HttpMethod.POST) {
            if (refuseToggle) throw new IllegalStateException("Unleash answered 403: no permission");
            environment.put("enabled", path.endsWith("/on"));
        }
        return new JSONObject().put("environments", new JSONArray()
                .put(new JSONObject().put("name", "production").put("type", "production").put("enabled", true))
                .put(new JSONObject(environment.toString()))).toString();
    }
}
