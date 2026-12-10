package com.jar.flowcapture.replay;

import com.jar.flowcapture.capture.LoopBlock;
import com.jar.flowcapture.capture.RecordedFlow;
import com.jar.flowcapture.capture.RecordedStep;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Replay has to perform a loop the number of times the generated test will, or it is checking
 * a flow that does not exist.
 */
class ReplayLoopExpansionTest {

    private final FlowReplayService replay = new FlowReplayService(null, null, null, null);

    private RecordedStep step(String label) {
        RecordedStep step = new RecordedStep();
        step.setActionType(RecordedStep.ActionType.TAP);
        step.setActionLabel(label);
        return step;
    }

    @Test
    void aLoopRepeatsItsStepsAsABlockAndInOrder() {
        RecordedFlow flow = new RecordedFlow();
        RecordedStep before = step("before");
        RecordedStep first = step("first");
        RecordedStep second = step("second");
        RecordedStep after = step("after");
        List.of(before, first, second, after).forEach(flow::addStep);

        LoopBlock loop = new LoopBlock();
        loop.setTimes(3);
        flow.repeat(List.of(first.getId(), second.getId()), loop);

        // "tap next, swipe" three times — not "tap next three times, then swipe three times".
        assertEquals(List.of(0, 1, 2, 1, 2, 1, 2, 3),
                replay.executionPlan(flow).stream().map(FlowReplayService.Pass::index).toList());
    }

    @Test
    void aFlowWithNoLoopRunsEachStepExactlyOnce() {
        RecordedFlow flow = new RecordedFlow();
        List.of(step("a"), step("b")).forEach(flow::addStep);

        assertEquals(List.of(0, 1),
                replay.executionPlan(flow).stream().map(FlowReplayService.Pass::index).toList());
        assertEquals(List.of(1, 1),
                replay.executionPlan(flow).stream().map(FlowReplayService.Pass::of).toList());
    }
}
