package com.jar.flowcapture.autonomous;

import com.jar.flowcapture.catalog.ReusableMethod;

import java.util.Map;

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
 * @param utility      the reusable method to call and its arguments, for UTILITY; null otherwise
 * @param stepDone     the model says this action is the last its test case step needs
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
        Confidence confidence,
        UtilityCall utility,
        boolean stepDone) {

    public RunnerDecision(Action action, String reasoning, Integer nodeId, String label, String value,
                          Direction direction, AssertKind assertKind, String expected, Integer testCaseStep,
                          Confidence confidence, UtilityCall utility) {
        this(action, reasoning, nodeId, label, value, direction, assertKind, expected, testCaseStep, confidence, utility, false);
    }

    /**
     * A call to one of the repo's own helpers, with its arguments already checked against the
     * screen the model was looking at.
     *
     * @param onScreen  element arguments picked from the screen, by #id, keyed by parameter name
     * @param offScreen element arguments that are not on screen yet, by the visible text to look
     *                  for — scrollUntilElementFound's whole reason to exist is a target below
     *                  the fold, which has no #id to give
     * @param mayLeaveScreenUnchanged true when an unchanged screen afterwards is success rather
     *                  than a stall; see MethodCatalogService.canLeaveTheScreenUnchanged
     */
    public record UtilityCall(ReusableMethod method,
                              Map<String, Integer> onScreen,
                              Map<String, String> offScreen,
                              boolean mayLeaveScreenUnchanged) {}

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
        /**
         * Call one of the repo's reusable helpers — scroll until something appears, drag the
         * coin, go back to home. The generated test then calls the same helper instead of
         * spelling its logic out again, which is the whole point of the method catalog.
         */
        UTILITY,
        /** The test case is satisfied. */
        DONE,
        /**
         * The app visibly did not do what the test case expects.
         *
         * Separate from STUCK because they mean opposite things to whoever reads the result:
         * STUCK is the agent not finding its way, a problem with the run; FAIL is the agent
         * finding its way and the app being wrong, which is the bug the test exists to catch.
         */
        FAIL,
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
        return action == Action.DONE || action == Action.STUCK || action == Action.FAIL;
    }

    /** True when this decision changes the screen, so the runner should look again before deciding. */
    public boolean touchesTheDevice() {
        return action == Action.TAP || action == Action.INPUT
                || action == Action.SCROLL || action == Action.BACK || action == Action.UTILITY;
    }

    /**
     * True when the screen not moving afterwards would mean this did nothing.
     *
     * Every action that touches the device, except a helper that proves its own result: a
     * scroll-until-visible that finds its target has worked even when the target was on screen
     * all along and nothing had to move.
     */
    public boolean expectsTheScreenToChange() {
        if (!touchesTheDevice()) return false;
        return !(action == Action.UTILITY && utility != null && utility.mayLeaveScreenUnchanged());
    }
}
