package com.jar.flowcapture.web;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** A drafted case as the dashboard sends it back to be run. */
class BatchCaseTest {

    @Test
    void aBlankStepTakesItsExpectedResultWithItSoTheRestStayAligned() {
        var sent = new FlowSessionController.BatchCase();
        sent.setName("Rewards");
        sent.setPreconditions(List.of("logged in"));
        sent.setSteps(Arrays.asList("Open rewards", "  ", null, "Tap Collect"));
        sent.setExpected(List.of("", "lost with its blank step", "also lost", "The sheet appears"));

        var testCase = sent.toTestCase().orElseThrow();

        assertEquals(List.of("Open rewards", "Tap Collect"), testCase.steps());
        assertEquals(List.of("", "The sheet appears"), testCase.expected());
        assertEquals(List.of("logged in"), testCase.preconditions());
    }

    @Test
    void aCaseWithNoStepsLeftIsDropped() {
        var sent = new FlowSessionController.BatchCase();
        sent.setName("Empty");
        sent.setSteps(List.of(" "));

        assertTrue(sent.toTestCase().isEmpty());
    }
}
