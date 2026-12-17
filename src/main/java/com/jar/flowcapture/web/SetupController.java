package com.jar.flowcapture.web;

import com.jar.flowcapture.config.FlowCaptureProperties;
import com.jar.flowcapture.reuse.LocatorIndexService;
import com.jar.flowcapture.settings.KeysService;
import com.jar.flowcapture.settings.OutputPathService;
import lombok.Data;
import org.springframework.web.bind.annotation.*;

import java.net.HttpURLConnection;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** The Setup page: each person's own keys, and whether this laptop is ready to run anything. */
@RestController
@RequestMapping("/api/setup")
public class SetupController {

    private final FlowCaptureProperties properties;
    private final KeysService keys;
    private final OutputPathService outputPath;
    private final LocatorIndexService locatorIndex;

    public SetupController(FlowCaptureProperties properties, KeysService keys, OutputPathService outputPath,
                           LocatorIndexService locatorIndex) {
        this.properties = properties;
        this.keys = keys;
        this.outputPath = outputPath;
        this.locatorIndex = locatorIndex;
    }

    @GetMapping
    public Map<String, Object> state() {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("bifrost", KeysService.describe(properties.getBifrost().getApiKey()));
        state.put("model", properties.getBifrost().getModel());
        state.put("figma", KeysService.describe(properties.getFigma().getToken()));
        state.put("unleashUrl", properties.getUnleash().getUrl() == null ? "" : properties.getUnleash().getUrl());
        state.put("unleash", KeysService.describe(properties.getUnleash().getToken()));
        String repo = outputPath.currentPath() == null ? "" : outputPath.currentPath();
        state.put("repoPath", repo);
        String problem = outputPath.repoProblem();
        if (problem != null) state.put("repoProblem", problem);
        return state;
    }

    @Data
    public static class KeysRequest {
        private String bifrostKey;
        private String model;
        private String figmaToken;
        private String unleashUrl;
        private String unleashToken;
    }

    @PostMapping("/keys")
    public Map<String, Object> saveKeys(@RequestBody KeysRequest request) {
        keys.save(request.getBifrostKey(), request.getModel(), request.getFigmaToken(),
                request.getUnleashUrl(), request.getUnleashToken());
        return state();
    }

    @Data
    public static class RepoRequest {
        private String repoPath;
    }

    /** Blank forgets the repo, which blocks everything but this page. */
    @PostMapping("/repo")
    public Map<String, Object> saveRepo(@RequestBody RepoRequest request) {
        if (request.getRepoPath() == null || request.getRepoPath().isBlank()) outputPath.clearPath();
        else outputPath.setPath(request.getRepoPath());
        locatorIndex.refresh();
        return state();
    }

    @GetMapping("/checks")
    public Map<String, KeysService.Check> checks() {
        Map<String, KeysService.Check> checks = new LinkedHashMap<>();
        checks.put("bifrost", keys.checkBifrost());
        checks.put("figma", keys.checkFigma());
        checks.put("unleash", keys.checkUnleash());
        checks.put("appium", appium());
        checks.put("phone", phone());
        return checks;
    }

    private KeysService.Check appium() {
        String url = properties.getAppium().getServerUrl();
        try {
            HttpURLConnection c = (HttpURLConnection) URI.create(url + "/status").toURL().openConnection();
            c.setConnectTimeout(2_000);
            c.setReadTimeout(4_000);
            if (c.getResponseCode() == 200) return new KeysService.Check(true, "Appium is running.");
        } catch (Exception ignored) {
            // not running; said below
        }
        return new KeysService.Check(false, "Appium is not running. Start the tool with ./run.sh, which starts it too.");
    }

    private KeysService.Check phone() {
        try {
            Process adb = new ProcessBuilder(properties.getScreenStream().getAdbPath(), "devices")
                    .redirectErrorStream(true).start();
            if (!adb.waitFor(8, TimeUnit.SECONDS)) {
                adb.destroyForcibly();
                return new KeysService.Check(null, "adb did not answer.");
            }
            return phoneFrom(new String(adb.getInputStream().readAllBytes()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new KeysService.Check(null, "Interrupted.");
        } catch (Exception e) {
            return new KeysService.Check(false, "adb was not found. Run ./setup.sh to see how to install it.");
        }
    }

    static KeysService.Check phoneFrom(String adbDevices) {
        List<String> rows = adbDevices.lines().filter(l -> l.contains("\t")).toList();
        if (rows.stream().anyMatch(l -> l.endsWith("\tdevice"))) return new KeysService.Check(true, "Phone connected.");
        if (rows.stream().anyMatch(l -> l.endsWith("\tunauthorized"))) {
            return new KeysService.Check(false, "Unlock the phone and tap Allow on \"Allow USB debugging?\".");
        }
        return new KeysService.Check(false, "No phone found. Connect it by USB and turn on USB debugging.");
    }
}
