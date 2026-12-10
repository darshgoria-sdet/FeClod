package com.jar.flowcapture.capture;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Undo and redo over whole-flow snapshots.
 *
 * The case that matters is the one a command log gets wrong: a wrong drop in a long flow,
 * undone, then a different edit made — the redo of the first must be gone, not replayable onto
 * a flow it no longer describes.
 */
class FlowHistoryServiceTest {

    private final FlowHistoryService history = new FlowHistoryService();

    private RecordedFlow flowWith(String... labels) {
        RecordedFlow flow = new RecordedFlow();
        flow.setFlowName("History");
        for (String label : labels) {
            RecordedStep step = new RecordedStep();
            step.setActionType(RecordedStep.ActionType.TAP);
            step.setActionLabel(label);
            flow.addStep(step);
        }
        return flow;
    }

    @Test
    void nothingToUndoAtTheStart() {
        history.reset(flowWith("a"));
        assertFalse(history.canUndo());
        assertFalse(history.canRedo());
    }

    @Test
    void undoGoesBackToThePreviousState() {
        history.reset(flowWith("a"));
        history.record(flowWith("a", "b"));

        assertTrue(history.canUndo());
        RecordedFlow back = history.undo().orElseThrow();
        assertEquals(1, back.getSteps().size());
        assertTrue(history.canRedo());
    }

    @Test
    void redoComesForwardAgain() {
        history.reset(flowWith("a"));
        history.record(flowWith("a", "b"));
        history.undo();

        RecordedFlow forward = history.redo().orElseThrow();
        assertEquals(2, forward.getSteps().size());
        assertFalse(history.canRedo());
    }

    @Test
    void anEditAfterAnUndoDropsTheRedoBranch() {
        history.reset(flowWith("a"));
        history.record(flowWith("a", "b"));
        history.undo();
        history.record(flowWith("a", "c"));

        // That future is unreachable: redoing into it would restore a flow nobody now has.
        assertFalse(history.canRedo());
        assertTrue(history.canUndo());
    }

    @Test
    void anIdenticalStateIsNotRecordedTwice() {
        RecordedFlow flow = flowWith("a");
        history.reset(flow);
        // A persist that changed nothing must not cost an undo step, or the first press of
        // undo would appear to do nothing at all.
        history.record(flow);
        assertFalse(history.canUndo());
    }

    @Test
    void restoringDoesNotRecordItselfAsANewState() {
        history.reset(flowWith("a"));
        history.record(flowWith("a", "b"));
        history.undo();
        history.whileRestoring(() -> history.record(flowWith("a")));
        // Still able to come forward: the restore did not overwrite the branch it came from.
        assertTrue(history.canRedo());
    }
}
