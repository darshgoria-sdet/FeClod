package com.jar.flowcapture.web;

import com.jar.flowcapture.autonomous.BatchRunService;
import com.jar.flowcapture.unleash.FlagKeeper;
import com.jar.flowcapture.unleash.UnleashClient;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** Flags in the test environment: looking them up, and putting back any a run left changed. */
@RestController
@RequestMapping("/api/unleash")
public class UnleashController {

    private final UnleashClient unleash;
    private final FlagKeeper flags;
    private final BatchRunService batches;

    public UnleashController(UnleashClient unleash, FlagKeeper flags, BatchRunService batches) {
        this.unleash = unleash;
        this.flags = flags;
        this.batches = batches;
    }

    @GetMapping("/flags")
    public List<String> search(@RequestParam String q) {
        return unleash.search(q);
    }

    @GetMapping(value = "/flags/{name}", produces = MediaType.APPLICATION_JSON_VALUE)
    public String flag(@PathVariable String name) {
        return unleash.flag(name).toString();
    }

    @GetMapping("/held")
    public Map<String, Object> held() {
        return Map.of("flags", flags.heldNames(), "running", batches.isRunning());
    }

    /** @param force also puts back a flag somebody else changed since */
    @PostMapping("/restore")
    public Map<String, Object> restore(@RequestParam(defaultValue = "false") boolean force) {
        if (batches.isRunning()) throw new IllegalStateException("A run is using these flags. Stop it first.");
        return Map.of("problems", flags.restoreAll(force), "flags", flags.heldNames());
    }
}
