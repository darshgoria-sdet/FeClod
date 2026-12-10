package com.jar.flowcapture.capture;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Editing a recorded flow by step id.
 *
 * All of this used to be done by position, and position is the one property of a step that
 * changes every time anybody edits anything — which is why these are the cases worth pinning
 * down: a multi-step move, a paste, and a cursor pointing at a step somebody has deleted.
 */
class FlowEditingTest {

    private final StepCloner cloner = new StepCloner();

    private RecordedStep tap(String label) {
        RecordedStep step = new RecordedStep();
        step.setActionType(RecordedStep.ActionType.TAP);
        step.setActionLabel(label);
        step.setElementFieldName(label);
        return step;
    }

    private RecordedFlow flowOf(RecordedStep... steps) {
        RecordedFlow flow = new RecordedFlow();
        flow.setFlowName("Editing");
        for (RecordedStep step : steps) flow.addStep(step);
        return flow;
    }

    private List<String> labels(RecordedFlow flow) {
        return flow.getSteps().stream().map(RecordedStep::getActionLabel).toList();
    }

    @Test
    void everyStepGetsItsOwnId() {
        RecordedFlow flow = flowOf(tap("a"), tap("b"), tap("c"));
        assertEquals(3, flow.getSteps().stream().map(RecordedStep::getId).distinct().count());
    }

    @Test
    void movingSeveralStepsKeepsTheirRelativeOrder() {
        RecordedStep a = tap("a");
        RecordedStep b = tap("b");
        RecordedStep c = tap("c");
        RecordedStep d = tap("d");
        RecordedFlow flow = flowOf(a, b, c, d);

        // b and c moved in front of a. Done one at a time this lands them apart, because the
        // first move shifts the positions the second was chosen against.
        flow.moveSteps(List.of(b.getId(), c.getId()), a.getId());
        assertEquals(List.of("b", "c", "a", "d"), labels(flow));
    }

    @Test
    void movingToTheEndTakesANullAnchor() {
        RecordedStep a = tap("a");
        RecordedStep b = tap("b");
        RecordedFlow flow = flowOf(a, b);
        flow.moveSteps(List.of(a.getId()), null);
        assertEquals(List.of("b", "a"), labels(flow));
    }

    @Test
    void droppingASelectionOntoItselfChangesNothing() {
        RecordedStep a = tap("a");
        RecordedStep b = tap("b");
        RecordedFlow flow = flowOf(a, b);
        flow.moveSteps(List.of(a.getId(), b.getId()), a.getId());
        assertEquals(List.of("a", "b"), labels(flow));
    }

    @Test
    void copiedStepsKeepTheirLocatorsButNotTheirIdentity() {
        RecordedStep original = tap("proceed");
        original.setCandidateLocators(List.of(
                new CandidateLocator(CandidateLocator.Strategy.RESOURCE_ID, "com.jar:id/go", "android.view.View")));
        original.setScreenshotThumbnailBase64("not-a-real-png");
        original.setVerifiedBeforeWrite(Boolean.TRUE);

        RecordedStep copy = cloner.copy(original, false);
        assertNotEquals(original.getId(), copy.getId());
        // The locator work is the whole reason copying beats re-recording the same three taps.
        assertEquals("com.jar:id/go", copy.getCandidateLocators().get(0).getValue());
        // The thumbnail and the verification both belong to a moment that will not repeat.
        assertNull(copy.getScreenshotThumbnailBase64());
        assertNull(copy.getVerifiedBeforeWrite());
    }

    @Test
    void pastedStepsLandWhereTheyWereAimed() {
        RecordedStep a = tap("a");
        RecordedStep b = tap("b");
        RecordedFlow flow = flowOf(a, b);
        flow.insertSteps(1, cloner.copies(List.of(a), false));
        assertEquals(List.of("a", "a", "b"), labels(flow));
    }

    @Test
    void recordingGoesWhereTheCursorPointsAndThenCarriesOnFromThere() {
        RecordedStep a = tap("a");
        RecordedStep b = tap("b");
        RecordedFlow flow = flowOf(a, b);

        flow.setInsertBeforeStepId(b.getId());
        flow.addStep(tap("new1"));
        flow.addStep(tap("new2"));
        // Both new steps are in front of b, in the order they were recorded — not reversed,
        // which is what happens if the cursor does not advance.
        assertEquals(List.of("a", "new1", "new2", "b"), labels(flow));
    }

    @Test
    void aCursorPointingAtADeletedStepAppendsRatherThanGuessing() {
        RecordedStep a = tap("a");
        RecordedStep b = tap("b");
        RecordedFlow flow = flowOf(a, b);
        flow.setInsertBeforeStepId(b.getId());
        flow.removeStepById(b.getId());

        flow.addStep(tap("new"));
        assertEquals(List.of("a", "new"), labels(flow));
        assertFalse(flow.isInsertingMidFlow());
    }

    @Test
    void mutingAStepLeavesItInTheFlowButOutOfTheProgram() {
        RecordedStep a = tap("a");
        RecordedStep b = tap("b");
        RecordedFlow flow = flowOf(a, b);
        b.setDisabled(true);
        assertEquals(2, flow.getSteps().size());
        assertEquals(List.of("a"), flow.activeSteps().stream().map(RecordedStep::getActionLabel).toList());
    }

    @Test
    void ungroupingLeavesTheStepsExactlyWhereTheyWere() {
        RecordedStep a = tap("a");
        RecordedStep b = tap("b");
        RecordedFlow flow = flowOf(a, b);
        MethodGroup group = new MethodGroup();
        group.setName("some method");
        flow.assignToMethod(List.of(a.getId()), group);

        flow.ungroup(group.getId());
        assertEquals(List.of("a", "b"), labels(flow));
        assertNull(a.getMethodGroup());
        assertTrue(flow.getMethodGroups().isEmpty());
    }

    @Test
    void aGroupNobodyIsInIsDroppedRatherThanGeneratingAnEmptyMethod() {
        RecordedStep a = tap("a");
        RecordedFlow flow = flowOf(a);
        MethodGroup group = new MethodGroup();
        group.setName("some method");
        flow.assignToMethod(List.of(a.getId()), group);

        flow.removeStepById(a.getId());
        flow.pruneEmptyMethodGroups();
        assertTrue(flow.getMethodGroups().isEmpty());
    }

    @Test
    void anUnknownStepIdIsRefusedWithSomethingAHumanCanActodOn() {
        RecordedFlow flow = flowOf(tap("a"));
        IllegalArgumentException thrown =
                assertThrows(IllegalArgumentException.class, () -> flow.indexOfStep("not-a-step"));
        assertTrue(thrown.getMessage().contains("reload"), thrown.getMessage());
    }
}
