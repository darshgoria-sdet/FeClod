package com.jar.flowcapture.capture;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.jar.flowcapture.codegen.TargetArea;
import lombok.Data;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** A full exploration session: one new flow, a sequence of steps, ready to hand to codegen. */
@JsonIgnoreProperties(ignoreUnknown = true)
@Data
public class RecordedFlow {

    private String id = UUID.randomUUID().toString();
    private String flowName;
    private TargetArea targetArea = TargetArea.GOLD;
    private Instant startedAt = Instant.now();
    private List<RecordedStep> steps = new ArrayList<>();

    /**
     * Whether the generated test carries assertions. On by default — a test with no assertion
     * only proves the app did not crash — but QA can turn it off, because an assertion the
     * tool inferred is a claim about intent, and a wrong one is worse than none.
     */
    private boolean generateAssertions = true;

    /** The try/catch blocks this flow's steps belong to, keyed from RecordedStep.tryGroup. */
    private List<TryBlock> tryBlocks = new ArrayList<>();

    /** The named methods this flow's steps are grouped into, keyed from RecordedStep.methodGroup. */
    private List<MethodGroup> methodGroups = new ArrayList<>();

    /** The loops this flow's steps repeat inside, keyed from RecordedStep.loopGroup. */
    private List<LoopBlock> loops = new ArrayList<>();

    /**
     * The rows a data-driven flow runs for, keyed by RecordedStep.parameterName.
     *
     * Empty means the flow runs once with the values that were recorded, which is what every
     * flow did before parameters existed and still the right default — a flow is not
     * data-driven until somebody says which value is the data.
     */
    private List<java.util.LinkedHashMap<String, String>> dataRows = new ArrayList<>();

    public Optional<LoopBlock> loop(String id) {
        if (id == null) return Optional.empty();
        return loops.stream().filter(l -> l.getId().equals(id)).findFirst();
    }

    /**
     * Repeats a run of steps.
     *
     * Refused when it would cut a try/catch or a named method in half, for the same reason
     * those refuse each other: half a block inside a loop and half outside cannot be generated
     * as the thing the author drew.
     */
    public LoopBlock repeat(List<String> stepIds, LoopBlock loop) {
        List<RecordedStep> chosen = stepsByIds(stepIds);
        if (chosen.isEmpty()) throw new IllegalArgumentException("Pick the steps that should repeat");
        if (loop.getTimes() < 2) {
            throw new IllegalArgumentException("A loop that runs once is not a loop — give it 2 or more");
        }
        Set<String> moving = chosen.stream().map(RecordedStep::getId).collect(java.util.stream.Collectors.toSet());
        requireWholeBlock(moving, "try/catch", s -> s.getTryGroup() == null ? s.getCatchGroup() : s.getTryGroup());
        requireWholeBlock(moving, "method", RecordedStep::getMethodGroup);
        if (loop(loop.getId()).isEmpty()) loops.add(loop);
        chosen.forEach(s -> s.setLoopGroup(loop.getId()));
        pruneEmptyLoops();
        return loop;
    }

    public void unloop(String loopId) {
        if (loopId == null) return;
        steps.stream().filter(s -> loopId.equals(s.getLoopGroup())).forEach(s -> s.setLoopGroup(null));
        loops.removeIf(l -> l.getId().equals(loopId));
    }

    public void pruneEmptyLoops() {
        loops.removeIf(l -> steps.stream().noneMatch(s -> l.getId().equals(s.getLoopGroup())));
    }

    /**
     * Refuses a selection that takes some but not all of a block.
     *
     * Said here, in the author's terms, rather than discovered later as generated Java that
     * does not compile or — worse — compiles and means something else.
     */
    private void requireWholeBlock(Set<String> moving, String what,
                                   java.util.function.Function<RecordedStep, String> groupOf) {
        java.util.Map<String, List<RecordedStep>> blocks = new java.util.LinkedHashMap<>();
        for (RecordedStep step : steps) {
            String group = groupOf.apply(step);
            if (group != null) blocks.computeIfAbsent(group, k -> new ArrayList<>()).add(step);
        }
        for (List<RecordedStep> block : blocks.values()) {
            long inside = block.stream().filter(s -> moving.contains(s.getId())).count();
            if (inside > 0 && inside < block.size()) {
                throw new IllegalArgumentException(
                        "That would cut a " + what + " in half. Include the whole of it, or none of it.");
            }
        }
    }

    /** The parameters this flow takes, in the order their steps first appear. */
    public List<String> parameterNames() {
        return steps.stream()
                .filter(s -> !s.isDisabled())
                .map(RecordedStep::getParameterName)
                .filter(name -> name != null && !name.isBlank())
                .distinct()
                .toList();
    }

    /** True when the generated test should run this flow once per data row. */
    public boolean isDataDriven() {
        return !parameterNames().isEmpty() && !dataRows.isEmpty();
    }

    public Optional<MethodGroup> methodGroup(String id) {
        if (id == null) return Optional.empty();
        return methodGroups.stream().filter(g -> g.getId().equals(id)).findFirst();
    }

    /** @throws IllegalArgumentException when no step in this flow has that id */
    public int indexOfStep(String stepId) {
        for (int i = 0; i < steps.size(); i++) {
            if (steps.get(i).getId().equals(stepId)) return i;
        }
        throw new IllegalArgumentException("That step is no longer in this flow — reload the step list");
    }

    public Optional<RecordedStep> stepById(String stepId) {
        if (stepId == null) return Optional.empty();
        return steps.stream().filter(s -> s.getId().equals(stepId)).findFirst();
    }

    /** The steps with these ids, in flow order rather than the order they were named in. */
    public List<RecordedStep> stepsByIds(List<String> stepIds) {
        if (stepIds == null || stepIds.isEmpty()) return List.of();
        Set<String> wanted = new LinkedHashSet<>(stepIds);
        return steps.stream().filter(s -> wanted.contains(s.getId())).toList();
    }

    /**
     * Puts a run of steps into a named method.
     *
     * A try/catch is not allowed to straddle the boundary: half a try block in one method and
     * half in another cannot be generated as valid Java, and silently splitting it into two
     * try blocks would change what the test means. Said plainly here rather than discovered as
     * a compile error in the target repo.
     */
    public MethodGroup assignToMethod(List<String> stepIds, MethodGroup group) {
        List<RecordedStep> chosen = stepsByIds(stepIds);
        if (chosen.isEmpty()) {
            throw new IllegalArgumentException("Pick the steps that should go into this method");
        }
        Set<String> movingIds = chosen.stream().map(RecordedStep::getId).collect(java.util.stream.Collectors.toSet());
        for (TryBlock block : tryBlocks) {
            List<RecordedStep> blockSteps = steps.stream()
                    .filter(s -> block.getId().equals(s.getTryGroup()) || block.getId().equals(s.getCatchGroup()))
                    .toList();
            long inside = blockSteps.stream().filter(s -> movingIds.contains(s.getId())).count();
            if (inside > 0 && inside < blockSteps.size()) {
                throw new IllegalArgumentException(
                        "Steps " + (block.getNote() == null ? "in a try/catch block" : "in \"" + block.getNote() + "\"")
                                + " would be split across two methods. Include the whole try/catch, or none of it.");
            }
        }
        if (methodGroup(group.getId()).isEmpty()) methodGroups.add(group);
        chosen.forEach(s -> s.setMethodGroup(group.getId()));
        pruneEmptyMethodGroups();
        return group;
    }

    /** Dissolves a named method, leaving its steps in the flow's own top-level method. */
    public void ungroup(String groupId) {
        if (groupId == null) return;
        steps.stream().filter(s -> groupId.equals(s.getMethodGroup())).forEach(s -> s.setMethodGroup(null));
        methodGroups.removeIf(g -> g.getId().equals(groupId));
    }

    /** Drops groups nothing points at any more — deleting or regrouping steps can empty one. */
    public void pruneEmptyMethodGroups() {
        methodGroups.removeIf(g -> steps.stream().noneMatch(s -> g.getId().equals(s.getMethodGroup())));
        pruneEmptyLoops();
    }

    /**
     * Moves a run of steps to one position, keeping their relative order.
     *
     * Multi-step moves cannot be expressed as repeated single moves: each one shifts the
     * indexes the next one was chosen against, so a two-step drag lands them apart.
     *
     * @param beforeStepId the step they should end up in front of, or null to move them to the end
     */
    public void moveSteps(List<String> stepIds, String beforeStepId) {
        List<RecordedStep> moving = stepsByIds(stepIds);
        if (moving.isEmpty()) return;
        RecordedStep anchor = beforeStepId == null ? null : stepById(beforeStepId).orElse(null);
        if (anchor != null && moving.contains(anchor)) {
            // Dropping a selection onto itself is a no-op, not an error worth a dialog.
            return;
        }
        steps.removeAll(moving);
        int at = anchor == null ? steps.size() : steps.indexOf(anchor);
        steps.addAll(at, moving);
    }

    /** Puts already-built steps in at a position — what pasting a copied selection does. */
    public void insertSteps(int index, List<RecordedStep> newSteps) {
        if (index < 0 || index > steps.size()) {
            throw new IllegalArgumentException(
                    "Cannot insert at position " + (index + 1) + " — this flow has " + steps.size() + " step(s)");
        }
        steps.addAll(index, newSteps);
    }

    /** Removes one step by id, wherever it currently sits. */
    public RecordedStep removeStepById(String stepId) {
        return steps.remove(indexOfStep(stepId));
    }

    /**
     * The steps the generated code and replay should actually run: muted steps are still in
     * the flow, and still in the list in front of QA, but they are not part of the program.
     */
    public List<RecordedStep> activeSteps() {
        return steps.stream().filter(s -> !s.isDisabled()).toList();
    }

    public Optional<TryBlock> tryBlock(String id) {
        if (id == null) return Optional.empty();
        return tryBlocks.stream().filter(b -> b.getId().equals(id)).findFirst();
    }

    /**
     * Wraps a run of steps in a try/catch.
     *
     * A step can only be in one block, so re-wrapping a step moves it: the alternative,
     * nesting, buys very little here and makes both the generated code and the step list
     * much harder to read.
     *
     * @return the block that now owns those steps
     */
    public TryBlock wrapSteps(int fromIndex, int toIndex, TryBlock block) {
        if (fromIndex < 0 || toIndex >= steps.size() || fromIndex > toIndex) {
            throw new IllegalArgumentException("Steps " + (fromIndex + 1) + " to " + (toIndex + 1)
                    + " are not a valid range — this flow has " + steps.size() + " step(s)");
        }
        tryBlocks.add(block);
        for (int i = fromIndex; i <= toIndex; i++) {
            steps.get(i).setTryGroup(block.getId());
        }
        return block;
    }

    /** The steps that run only if this block's try failed, in flow order. */
    public List<RecordedStep> recoveryStepsFor(String blockId) {
        if (blockId == null) return List.of();
        return steps.stream().filter(s -> blockId.equals(s.getCatchGroup())).toList();
    }

    /**
     * Assigns a run of steps to a block's catch, so they become its backup route.
     *
     * They are taken out of any try they were in: a step cannot be both the thing that might
     * fail and the thing that runs when it does.
     */
    public void assignToCatch(int fromIndex, int toIndex, String blockId) {
        if (tryBlock(blockId).isEmpty()) {
            throw new IllegalArgumentException("No try/catch block with id " + blockId);
        }
        if (fromIndex < 0 || toIndex >= steps.size() || fromIndex > toIndex) {
            throw new IllegalArgumentException("Steps " + (fromIndex + 1) + " to " + (toIndex + 1)
                    + " are not a valid range — this flow has " + steps.size() + " step(s)");
        }
        for (int i = fromIndex; i <= toIndex; i++) {
            RecordedStep step = steps.get(i);
            step.setTryGroup(null);
            step.setCatchGroup(blockId);
        }
    }

    /**
     * Moves a step to another position, the way dragging it in the list does.
     *
     * Reordering is an edit, not a re-recording: nothing runs on the device, and whether the
     * flow still works in the new order is a question for Replay.
     */
    public void moveStep(int fromIndex, int toIndex) {
        if (fromIndex < 0 || fromIndex >= steps.size() || toIndex < 0 || toIndex >= steps.size()) {
            throw new IllegalArgumentException("Cannot move step " + (fromIndex + 1) + " to position "
                    + (toIndex + 1) + " — this flow has " + steps.size() + " step(s)");
        }
        if (fromIndex == toIndex) return;
        steps.add(toIndex, steps.remove(fromIndex));
    }

    /** Removes the try/catch, leaving its steps exactly where they are and no longer wrapped. */
    public void unwrap(String blockId) {
        if (blockId == null) return;
        steps.stream()
                .filter(s -> blockId.equals(s.getTryGroup()))
                .forEach(s -> s.setTryGroup(null));
        steps.stream()
                .filter(s -> blockId.equals(s.getCatchGroup()))
                .forEach(s -> s.setCatchGroup(null));
        tryBlocks.removeIf(b -> b.getId().equals(blockId));
    }

    /** Drops blocks nothing points at any more — a step removal can empty one. */
    public void pruneEmptyTryBlocks() {
        tryBlocks.removeIf(block -> steps.stream().noneMatch(
                s -> block.getId().equals(s.getTryGroup()) || block.getId().equals(s.getCatchGroup())));
    }

    /**
     * The step newly recorded actions should land in front of, or null to append.
     *
     * Recording can only append, because it follows someone's finger in real time — but
     * repairing a flow almost never means "add to the end". It means "step 4 is missing". With
     * no cursor the only way to put a step in the middle was to record it at the end and drag
     * it back up through thirty rows, which is why flows were being re-recorded from scratch
     * instead of fixed.
     *
     * The cursor advances past each step as it is recorded, so a run of actions goes in in the
     * order they were performed rather than in reverse.
     */
    private String insertBeforeStepId;

    public void addStep(RecordedStep step) {
        if (insertBeforeStepId == null) {
            steps.add(step);
            return;
        }
        Optional<RecordedStep> anchor = stepById(insertBeforeStepId);
        if (anchor.isEmpty()) {
            // The step the cursor pointed at has been deleted. Appending is the safe reading —
            // guessing a position would put the step somewhere nobody chose.
            insertBeforeStepId = null;
            steps.add(step);
            return;
        }
        int at = steps.indexOf(anchor.get());
        steps.add(at, step);
        // The new step inherits where it was dropped, so a run of recorded actions reads in the
        // order it was performed.
        RecordedStep anchorStep = anchor.get();
        step.setMethodGroup(anchorStep.getMethodGroup());
    }

    /** True when newly recorded steps are going somewhere other than the end. */
    public boolean isInsertingMidFlow() {
        return insertBeforeStepId != null && stepById(insertBeforeStepId).isPresent();
    }

    /**
     * Puts a step at a chosen position instead of the end.
     *
     * Recording can only ever append, because it follows what someone is doing on a phone in
     * real time. Editing a recorded flow is a different job: the commonest repair is "this
     * screen needs a moment before the next tap", and that belongs between two steps that
     * already exist. An index equal to the current size appends, so the caller does not need
     * a special case for the end of the list.
     *
     * @throws IllegalArgumentException when the position is outside the flow
     */
    public void insertStep(int index, RecordedStep step) {
        if (index < 0 || index > steps.size()) {
            throw new IllegalArgumentException(
                    "Cannot insert at position " + (index + 1) + " — this flow has " + steps.size() + " step(s)");
        }
        steps.add(index, step);
    }

    /** @return the removed step, or null if there was nothing to remove (QA double-clicked undo, etc. — not an error). */
    public RecordedStep removeLastStep() {
        if (steps.isEmpty()) return null;
        return steps.remove(steps.size() - 1);
    }

    /**
     * Removes one step from anywhere in the flow. Unlike undo this is not a mis-tap recovery:
     * it is for a step that turned out to be unnecessary several screens later — a stray tap, a
     * wait that is no longer needed, a scroll that the app no longer requires.
     *
     * Nothing is re-run on the device. The remaining steps are exactly the steps that were
     * recorded, so whether they still work as a sequence is a question for Replay, which is
     * the tool that can actually answer it.
     *
     * @return the removed step
     * @throws IllegalArgumentException when the index is out of range
     */
    public RecordedStep removeStep(int index) {
        if (index < 0 || index >= steps.size()) {
            throw new IllegalArgumentException(
                    "No step at position " + (index + 1) + " — this flow has " + steps.size() + " step(s)");
        }
        return steps.remove(index);
    }
}
