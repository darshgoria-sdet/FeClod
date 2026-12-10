package com.jar.flowcapture.autonomous;

import java.util.List;

/**
 * What the runner is trying to do.
 *
 * Written by a person, or generated from a PRD later. Numbered steps rather than one
 * paragraph because the model reports which step it is working on, and that is what makes a
 * half-finished run legible: "got to step 3 of 5" is a position, "it stopped" is not.
 *
 * @param name  becomes the flow name, and so the generated class name
 * @param steps what should happen, in order, in plain language
 */
public record RunnerTestCase(String name, List<String> steps) {

    public RunnerTestCase {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Name the test case — it becomes the generated class name");
        }
        if (steps == null || steps.isEmpty()) {
            throw new IllegalArgumentException("A test case needs at least one step");
        }
    }

    public String asPromptText() {
        StringBuilder out = new StringBuilder("Test case: ").append(name).append("\n");
        for (int i = 0; i < steps.size(); i++) {
            out.append(i + 1).append(". ").append(steps.get(i)).append("\n");
        }
        return out.toString();
    }
}
