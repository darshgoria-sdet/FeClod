package com.jar.flowcapture.web;

import com.jar.flowcapture.bifrost.BifrostClient;
import com.jar.flowcapture.bifrost.SpendLog;
import com.jar.flowcapture.config.FlowCaptureProperties;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** Today's AI cost, for the page to show and to warn with before a run. */
@RestController
@RequestMapping("/api/spend")
public class SpendController {

    private final SpendLog spend;
    private final BifrostClient bifrost;
    private final FlowCaptureProperties properties;

    public SpendController(SpendLog spend, BifrostClient bifrost, FlowCaptureProperties properties) {
        this.spend = spend;
        this.bifrost = bifrost;
        this.properties = properties;
    }

    @GetMapping
    public Map<String, Object> today() {
        SpendLog.Today today = spend.today();
        return Map.of("dollars", today.dollars(), "calls", today.calls(),
                "budget", properties.getBifrost().getDailyBudget(), "cheaperAvailable", bifrost.quickModel() != null);
    }
}
