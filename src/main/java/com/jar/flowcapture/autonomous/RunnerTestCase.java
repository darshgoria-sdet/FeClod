package com.jar.flowcapture.autonomous;

import com.jar.flowcapture.unleash.FlagSetting;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * What the runner is trying to do.
 *
 * Written by a person, or drafted from a ticket. Numbered steps rather than one paragraph
 * because the model reports which step it is working on, and that is what makes a
 * half-finished run legible: "got to step 3 of 5" is a position, "it stopped" is not.
 *
 * A step can carry an expected result — what should be on screen once it is done. That is
 * what turns a walk through the app into a test: the runner has to check each one against the
 * screen before it may call the case done, so a passing run means the app did what the case
 * says, not just that the agent found its way through.
 *
 * @param name          becomes the flow name, and so the generated class name
 * @param preconditions what must already be true, which the runner cannot set up itself
 *                      ("logged in with a gold balance"); context for the model and the reader
 * @param steps         what should happen, in order, in plain language
 * @param expected      one entry per step: what that step should leave on screen, or blank
 * @param paymentMock   the staging payment mock to set before the first step, or null. Set
 *                      by the runner itself, and recorded, so the generated test sets it too.
 * @param flags         Unleash flags the batch sets before the case and puts back afterwards
 */
public record RunnerTestCase(String name, List<String> preconditions, List<String> steps, List<String> expected,
                             PaymentMock paymentMock, List<FlagSetting> flags) {

    /** Arguments to ActionUtils.changePaymentStatus: one of SUCCESS, PENDING, FAILED, FAILURE each. */
    public record PaymentMock(String autoPay, String manualPay) {}

    public RunnerTestCase(String name, List<String> preconditions, List<String> steps, List<String> expected) {
        this(name, preconditions, steps, expected, null);
    }

    public RunnerTestCase(String name, List<String> preconditions, List<String> steps, List<String> expected,
                          PaymentMock paymentMock) {
        this(name, preconditions, steps, expected, paymentMock, List.of());
    }

    /** Separates a step from its expected result when a case is written as plain lines. */
    public static final String EXPECT_SEPARATOR = "=>";
    /** Marks a precondition when a case is written as plain lines. */
    public static final String PRECONDITION_PREFIX = "precondition:";

    public RunnerTestCase {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Name the test case — it becomes the generated class name");
        }
        if (steps == null || steps.isEmpty()) {
            throw new IllegalArgumentException("A test case needs at least one step");
        }
        flags = flags == null ? List.of() : List.copyOf(flags);
        preconditions = preconditions == null ? List.of() : preconditions.stream()
                .filter(p -> p != null && !p.isBlank()).map(String::trim).toList();
        steps = List.copyOf(steps);
        // One per step, always, so step N's expectation is expected.get(N - 1) and never an
        // index error: a missing entry is a step with nothing to check, which is common.
        List<String> padded = new ArrayList<>();
        for (int i = 0; i < steps.size(); i++) {
            String one = expected != null && i < expected.size() ? expected.get(i) : null;
            padded.add(one == null ? "" : one.trim());
        }
        expected = List.copyOf(padded);
    }

    public RunnerTestCase(String name, List<String> steps) {
        this(name, List.of(), steps, List.of());
    }

    /**
     * Reads a case written as plain lines, the way a person types it into the dashboard:
     * <pre>
     * Precondition: logged in with a gold balance
     * Open the Rewards tab from the home screen => The Rewards header is visible
     * Swipe the coin to collect it
     * </pre>
     */
    public static RunnerTestCase fromLines(String name, List<String> lines) {
        List<String> preconditions = new ArrayList<>();
        List<String> steps = new ArrayList<>();
        List<String> expected = new ArrayList<>();
        for (String raw : lines == null ? List.<String>of() : lines) {
            String line = raw == null ? "" : raw.trim();
            if (line.isEmpty()) continue;
            if (line.toLowerCase(Locale.ROOT).startsWith(PRECONDITION_PREFIX)) {
                preconditions.add(line.substring(PRECONDITION_PREFIX.length()).trim());
                continue;
            }
            int split = line.indexOf(EXPECT_SEPARATOR);
            if (split < 0) {
                steps.add(line);
                expected.add("");
            } else {
                steps.add(line.substring(0, split).trim());
                expected.add(line.substring(split + EXPECT_SEPARATOR.length()).trim());
            }
        }
        return new RunnerTestCase(name, preconditions, steps, expected);
    }

    /** Step numbers (from 1) that carry an expected result. */
    public List<Integer> stepsWithExpectations() {
        List<Integer> out = new ArrayList<>();
        for (int i = 0; i < expected.size(); i++) {
            if (!expected.get(i).isBlank()) out.add(i + 1);
        }
        return out;
    }

    public String asPromptText() {
        return asPromptText(List.of());
    }

    /** @param checked step numbers whose expected result has already been checked */
    public String asPromptText(java.util.Collection<Integer> checked) {
        StringBuilder out = new StringBuilder("Test case: ").append(name).append("\n");
        if (!preconditions.isEmpty()) {
            out.append("Already true before it starts (you cannot set these up; assume them):\n");
            preconditions.forEach(p -> out.append("- ").append(p).append("\n"));
        }
        if (paymentMock != null) {
            out.append("Payments are mocked for this case (autopay ").append(paymentMock.autoPay())
                    .append(", manual pay ").append(paymentMock.manualPay()).append("), already set. Tapping a pay ")
                    .append("button is expected and safe: it goes straight to the result screen, and no payment app opens.\n");
        }
        if (!flags.isEmpty()) {
            out.append("Feature flags already set for this case (never set them yourself):\n");
            flags.forEach(f -> out.append("- ").append(f.describe()).append("\n"));
        }
        for (int i = 0; i < steps.size(); i++) {
            out.append(i + 1).append(". ").append(steps.get(i)).append("\n");
            if (!expected.get(i).isBlank()) {
                out.append("   Expected: ").append(expected.get(i))
                        .append(checked.contains(i + 1) ? "  [checked]" : "").append("\n");
            }
        }
        return out.toString();
    }
}
