package com.jar.flowcapture.web;

import com.jar.flowcapture.autonomous.StepMemory;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** How many steps the autopilot can do without the model, and a way to make it start afresh. */
@RestController
@RequestMapping("/api/step-memory")
public class StepMemoryController {

    private final StepMemory memory;

    public StepMemoryController(StepMemory memory) {
        this.memory = memory;
    }

    @GetMapping
    public Map<String, Object> size() {
        return Map.of("steps", memory.size());
    }

    @DeleteMapping
    public Map<String, Object> forgetAll() {
        memory.forgetAll();
        return size();
    }
}
