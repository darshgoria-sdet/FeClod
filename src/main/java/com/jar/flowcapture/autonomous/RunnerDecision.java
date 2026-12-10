package com.jar.flowcapture.autonomous;

/**
 * One thing the model decided to do next.
 *
 * One action per turn, never a batch. The screen after a tap is the only honest input to the
 * next decision, so a plan of five actions made from one screenshot is four guesses wearing
 * the costume of a plan.
 *
 * @param reasoning    why, in the model's own words — shown beside the step in the dashboard,
 *                     so a reviewer can see what it thought it was doing rather than only what
 *                     it did
 * @param nodeId       the element from the screen digest, for TAP, INPUT and ASSERT
 * @param label        what to call this element; becomes the locator field name, so it is
 *                     chosen with the screen in front of the model rather than inferred later
 *                     from the generated code
 * @param value        the text to type, for INPUT
 * @param direction    for SCROLL
 * @param assertKind   for ASSERT
 * @param expected     the expected text, for the text-matching assertions
 * @param testCaseStep which numbered step of the test case this is working on, 1-based
 * @param confidence   the model's own read on whether it is sure
 */
public record RunnerDecision(
        Action action,
        String reasoning,
        Integer nodeId,
        String label,
        String value,
        Direction direction,
        AssertKind assertKind,
        String expected,
        Integer testCaseStep,
        Confidence confidence) {

    public enum Action {
        /** Tap an element. */
        TAP,
        /** Type into an element. */
        INPUT,
        /** Scroll the screen, usually to bring something into the hierarchy at all. */
        SCROLL,
        /** Android back. */
        BACK,
        /** Check something about an element, right here, before moving on. */
        ASSERT,
        /** The test case is satisfied. */
        DONE,
        /**
         * The model cannot see a way forward.
         *
         * A correct answer, not a failure of nerve. A runner that invents a plausible tap
         * produces a flow that looks right and tests nothing, which is strictly worse than
         * stopping — it spends a reviewer's trust, and trust is what the whole thing runs on.
         */
        STUCK
    }

    public enum Direction { UP, DOWN }

    /** Mirrors StepAssertion.Kind, so a decision maps onto a per-step check with no translation. */
    public enum AssertKind { VISIBLE, TEXT_EQUALS, TEXT_CONTAINS, ENABLED }

    public enum Confidence { HIGH, MEDIUM, LOW }

    public boolean endsTheRun() {
        return action == Action.DONE || action == Action.STUCK;
    }

    /** True when this decision changes the screen, so the runner should look again before deciding. */
    public boolean touchesTheDevice() {
        return action == Action.TAP || action == Action.INPUT
                || action == Action.SCROLL || action == Action.BACK;
    }
}
