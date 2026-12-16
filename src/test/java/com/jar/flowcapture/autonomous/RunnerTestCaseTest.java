package com.jar.flowcapture.autonomous;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** A test case as typed, and as shown to the model. */
class RunnerTestCaseTest {

    @Test
    void typedLinesSplitIntoPreconditionsStepsAndExpectedResults() {
        var testCase = RunnerTestCase.fromLines("Rewards", List.of(
                "Precondition: logged in with an uncollected coin",
                "",
                "Open the Rewards tab => The Rewards header is visible",
                "Swipe the coin to collect it",
                "  PRECONDITION:  KYC done  ",
                "Tap Collect =>The reward sheet appears"));

        assertEquals(List.of("logged in with an uncollected coin", "KYC done"), testCase.preconditions());
        assertEquals(List.of("Open the Rewards tab", "Swipe the coin to collect it", "Tap Collect"), testCase.steps());
        assertEquals(List.of("The Rewards header is visible", "", "The reward sheet appears"), testCase.expected());
        assertEquals(List.of(1, 3), testCase.stepsWithExpectations());
    }

    @Test
    void expectedResultsAlwaysLineUpWithSteps() {
        var shortList = new RunnerTestCase("A", null, List.of("one", "two", "three"), List.of("seen"));
        assertEquals(List.of("seen", "", ""), shortList.expected());

        var plain = new RunnerTestCase("A", List.of("one", "two"));
        assertEquals(List.of("", ""), plain.expected());
        assertTrue(plain.stepsWithExpectations().isEmpty());
        assertTrue(plain.preconditions().isEmpty());
    }

    @Test
    void aCaseOfOnlyPreconditionsHasNoStepsAndIsRefused() {
        assertThrows(IllegalArgumentException.class,
                () -> RunnerTestCase.fromLines("A", List.of("Precondition: logged in")));
    }

    @Test
    void thePromptMarksWhatHasBeenChecked() {
        var testCase = new RunnerTestCase("A", List.of("logged in"), List.of("open", "tap"), List.of("header", "sheet"));

        String text = testCase.asPromptText(Set.of(1));

        assertTrue(text.contains("- logged in"), text);
        assertTrue(text.contains("1. open\n   Expected: header  [checked]\n"), text);
        assertTrue(text.contains("2. tap\n   Expected: sheet\n"), text);
    }
}
