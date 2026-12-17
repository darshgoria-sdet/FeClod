package com.jar.flowcapture.unleash;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;

/**
 * Sets flags for a case and puts them back as they were.
 *
 * The flags are shared by everyone on the test environment, so three things matter more than
 * setting them:
 * <ul>
 *   <li>The original is on disk before the first change, so a crash cannot lose it.</li>
 *   <li>A flag in use carries a mark in Unleash itself, so a second person's run refuses it
 *       instead of taking a test value for the original.</li>
 *   <li>A flag somebody else changed meanwhile is left alone and reported, never overwritten.</li>
 * </ul>
 */
@Slf4j
@Service
public class FlagKeeper {

    /** Written as the rollout rule's title, where anybody opening the flag in Unleash sees it. */
    static final String MARK = "IN USE by a Flow Capture Studio test run";

    private static final ObjectMapper STRICT = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    /** @param setting null when it was read back from disk after a crash; @param ours null until proven written */
    private record Held(JSONObject original, JSONObject ours, FlagSetting setting) {}

    private final UnleashClient unleash;
    private final Path journal;
    private final Map<String, Held> held = new LinkedHashMap<>();
    /** How long the app's backend takes to notice a change; the FE repo waits 10 seconds for the same thing. */
    long settleMs = 15_000;
    private volatile boolean closing;

    @org.springframework.beans.factory.annotation.Autowired
    public FlagKeeper(UnleashClient unleash) {
        this(unleash, Paths.get(System.getProperty("user.home"), ".flow-capture-studio", "unleash-restore.json"));
    }

    public FlagKeeper(UnleashClient unleash, Path journal) {
        this.unleash = unleash;
        this.journal = journal;
    }

    @PostConstruct
    synchronized void load() {
        if (!Files.isRegularFile(journal)) return;
        try {
            JSONArray saved = new JSONArray(Files.readString(journal));
            for (int i = 0; i < saved.length(); i++) {
                JSONObject entry = saved.getJSONObject(i);
                JSONObject original = entry.getJSONObject("original");
                held.put(original.getString("name"), new Held(original, entry.optJSONObject("ours"), null));
            }
            if (!held.isEmpty()) log.warn("Flags left changed by an earlier run: {}", held.keySet());
        } catch (Exception e) {
            log.error("Could not read {}: flags an earlier run changed may need putting back by hand", journal, e);
        }
    }

    /**
     * Makes exactly these flags stand as asked, and every other one it changed go back.
     *
     * @return true when anything changed, so the app has to be restarted to see it
     */
    public synchronized boolean apply(List<FlagSetting> wanted) {
        if (closing) throw new IllegalStateException("the studio is shutting down.");
        boolean changed = false;
        for (String name : List.copyOf(held.keySet())) {
            if (wanted.stream().anyMatch(w -> w.name().equals(name))) continue;
            restore(name, false);
            changed = true;
        }
        for (FlagSetting setting : wanted) changed |= set(setting);
        return changed;
    }

    /**
     * Whether these could be set, without setting them: the flag and variant exist, and the JSON
     * differs from Unleash's only where a person allowed it.
     *
     * @param changeable the fields each flag's JSON may be changed in
     */
    public void check(List<FlagSetting> wanted, java.util.function.Function<String, List<String>> changeable) {
        for (FlagSetting setting : wanted) {
            JSONObject flag = unleash.flag(setting.name());
            target(flag, setting);
            if (setting.payload() == null) continue;
            String original = payloadOf(flag, setting.variant());
            try {
                JsonRules.check(original, setting.payload(), changeable.apply(setting.name()));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("the JSON for " + setting.name() + ": " + e.getMessage());
            }
        }
    }

    /** The flag as it stands, for showing the model what it may choose from. */
    public JSONObject live(String name) {
        return unleash.flag(name);
    }

    public static String payloadOf(JSONObject flag, String variant) {
        JSONArray variants = rule(flag, flag.optString("name")).optJSONArray("variants", new JSONArray());
        for (int i = 0; i < variants.length(); i++) {
            JSONObject v = variants.getJSONObject(i);
            if (v.getString("name").equals(variant)) {
                return v.optJSONObject("payload") == null ? "" : v.getJSONObject("payload").optString("value", "");
            }
        }
        throw new IllegalArgumentException("the flag " + flag.optString("name") + " has no variant " + variant + ".");
    }

    private boolean set(FlagSetting setting) {
        Held already = held.get(setting.name());
        JSONObject now = unleash.flag(setting.name());
        if (already != null) {
            if (!isOurs(now, already)) throw changedByOthers(setting.name());
            if (setting.equals(already.setting())) return false;
        } else {
            String title = rule(now, setting.name()).optString("title", "");
            if (title.startsWith(MARK)) {
                throw new IllegalStateException("the flag " + setting.name() + " is in use by somebody else's test run. "
                        + "Run this again when theirs is done.");
            }
        }
        JSONObject original = already == null ? now : already.original();
        // Always from the original, so one case's edits never leak into the next one's.
        JSONObject rule = target(original, setting);

        remember(setting.name(), new Held(original, already == null ? null : already.ours(), null));
        unleash.saveStrategy(now, rule);
        if (now.getBoolean("enabled") != setting.enabled()) unleash.setEnabled(now, setting.enabled());

        JSONObject after = unleash.flag(setting.name());
        JSONObject written = rule(after, setting.name());
        if (after.getBoolean("enabled") != setting.enabled()
                || !written.optJSONArray("variants", new JSONArray()).similar(rule.optJSONArray("variants", new JSONArray()))) {
            throw new IllegalStateException("Unleash took the change to " + setting.name() + " but does not show it.");
        }
        remember(setting.name(), new Held(original, after, setting));
        log.info("Flag set for the run: {}", setting.describe());
        return true;
    }

    /** The flag's only rollout rule. Anything more elaborate could leave the test user out, so it is refused. */
    private static JSONObject rule(JSONObject flag, String name) {
        JSONArray rules = flag.getJSONArray("strategies");
        if (rules.length() != 1) {
            throw new IllegalStateException("the flag " + name + " has " + rules.length()
                    + " rollout rules, and the tool only changes flags with one. Set it by hand.");
        }
        return rules.getJSONObject(0);
    }

    static JSONObject target(JSONObject original, FlagSetting setting) {
        JSONObject rule = new JSONObject(rule(original, setting.name()).toString());
        rule.put("title", MARK);
        if (!setting.enabled()) return rule;

        if (!rule.optJSONArray("constraints", new JSONArray()).isEmpty()
                || !rule.optJSONArray("segments", new JSONArray()).isEmpty()) {
            throw new IllegalStateException("the flag " + setting.name() + " is only on for some users, so the "
                    + "test user may not get it. Set it by hand.");
        }
        rule.put("disabled", false);
        JSONObject parameters = rule.optJSONObject("parameters");
        if (parameters != null && parameters.has("rollout")) parameters.put("rollout", "100");
        if (setting.variant() == null) return rule;

        JSONArray variants = rule.optJSONArray("variants", new JSONArray());
        List<String> names = new ArrayList<>();
        boolean found = false;
        for (int i = 0; i < variants.length(); i++) {
            JSONObject v = variants.getJSONObject(i);
            names.add(v.getString("name"));
            boolean chosen = v.getString("name").equals(setting.variant());
            found |= chosen;
            // Unleash wants one "variable" variant: it takes whatever the fixed ones leave.
            v.put("weightType", chosen ? "variable" : "fix").put("weight", chosen ? 1000 : 0);
            if (chosen && setting.payload() != null) {
                JSONObject payload = v.optJSONObject("payload");
                String type = payload == null ? "json" : payload.optString("type", "json");
                if ("json".equals(type)) requireJson(setting);
                v.put("payload", new JSONObject().put("type", type).put("value", setting.payload()));
            }
        }
        if (!found) {
            throw new IllegalArgumentException("the flag " + setting.name() + " has no variant " + setting.variant()
                    + ". It has: " + (names.isEmpty() ? "none" : String.join(", ", names)) + ".");
        }
        return rule;
    }

    private static void requireJson(FlagSetting setting) {
        try {
            STRICT.readTree(setting.payload());
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("the value for " + setting.name() + " is not valid JSON"
                    + (e.getLocation() == null ? "." : " (line " + e.getLocation().getLineNr() + ")."));
        }
    }

    /** Puts every flag back. Returns what could not be, in words for a person; those stay remembered. */
    public synchronized List<String> restoreAll(boolean evenIfChanged) {
        List<String> problems = new ArrayList<>();
        for (String name : List.copyOf(held.keySet())) {
            try {
                restore(name, evenIfChanged);
            } catch (RuntimeException e) {
                log.warn("Could not put {} back: {}", name, e.getMessage());
                problems.add(name + ": " + e.getMessage());
            }
        }
        return problems;
    }

    private void restore(String name, boolean evenIfChanged) {
        Held h = held.get(name);
        JSONObject now = unleash.flag(name);
        if (!same(now, h.original())) {
            if (!evenIfChanged && !isOurs(now, h)) throw changedByOthers(name);
            unleash.saveStrategy(now, rule(h.original(), name));
            boolean enabled = h.original().getBoolean("enabled");
            if (now.getBoolean("enabled") != enabled) unleash.setEnabled(now, enabled);
            if (!same(unleash.flag(name), h.original())) {
                throw new IllegalStateException("Unleash does not show " + name + " as it was before. Check it by hand.");
            }
        }
        forget(name);
        log.info("Flag put back as it was: {}", name);
    }

    private static IllegalStateException changedByOthers(String name) {
        return new IllegalStateException("the flag " + name + " was changed by somebody else during the run, "
                + "so it was left as they set it.");
    }

    /** Before a write is proven, the mark is the only evidence that it happened. */
    private static boolean isOurs(JSONObject now, Held h) {
        if (h.ours() != null && same(now, h.ours())) return true;
        boolean midWrite = h.setting() == null;
        return midWrite && (same(now, h.original()) || now.getJSONArray("strategies").length() == 1
                && MARK.equals(now.getJSONArray("strategies").getJSONObject(0).optString("title", "")));
    }

    private static boolean same(JSONObject a, JSONObject b) {
        return comparable(a).similar(comparable(b));
    }

    /** Only what this class can change: ids and timestamps are Unleash's own. */
    private static JSONObject comparable(JSONObject flag) {
        JSONArray rules = new JSONArray();
        for (int i = 0; i < flag.getJSONArray("strategies").length(); i++) {
            JSONObject r = flag.getJSONArray("strategies").getJSONObject(i);
            rules.put(new JSONObject().put("title", r.isNull("title") ? "" : r.optString("title"))
                    .put("disabled", r.optBoolean("disabled"))
                    .put("parameters", r.optJSONObject("parameters", new JSONObject()))
                    .put("constraints", r.optJSONArray("constraints", new JSONArray()))
                    .put("variants", r.optJSONArray("variants", new JSONArray())));
        }
        return new JSONObject().put("enabled", flag.getBoolean("enabled")).put("rules", rules);
    }

    public synchronized List<String> heldNames() {
        return List.copyOf(held.keySet());
    }

    /** Gives the app's backend time to notice. */
    public void settle(BooleanSupplier stopped) {
        long until = System.currentTimeMillis() + settleMs;
        while (System.currentTimeMillis() < until && !stopped.getAsBoolean()) {
            try {
                Thread.sleep(Math.min(250, Math.max(1, settleMs)));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    @PreDestroy
    void close() {
        closing = true;
        if (!heldNames().isEmpty()) restoreAll(false);
    }

    private void remember(String name, Held h) {
        Held before = held.put(name, h);
        try {
            write();
        } catch (IOException e) {
            // Nothing is changed in Unleash unless the way back is on disk first.
            if (before == null) held.remove(name);
            else held.put(name, before);
            throw new IllegalStateException("could not save how " + name + " was set, so it was not changed: " + e.getMessage());
        }
    }

    private void forget(String name) {
        held.remove(name);
        try {
            write();
        } catch (IOException e) {
            log.warn("Could not update {}: {}", journal, e.getMessage());
        }
    }

    private void write() throws IOException {
        if (held.isEmpty()) {
            Files.deleteIfExists(journal);
            return;
        }
        JSONArray out = new JSONArray();
        held.values().forEach(h -> out.put(new JSONObject().put("original", h.original()).putOpt("ours", h.ours())));
        Files.createDirectories(journal.getParent());
        Path temp = journal.resolveSibling(journal.getFileName() + ".tmp");
        Files.writeString(temp, out.toString(2));
        Files.move(temp, journal, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }
}
