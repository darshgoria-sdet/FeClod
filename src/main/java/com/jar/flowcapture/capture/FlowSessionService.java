package com.jar.flowcapture.capture;

import org.springframework.stereotype.Service;

/**
 * Holds the single in-progress recording session. v1 is intentionally single-session
 * (one QA engineer, one flow, one dashboard instance at a time) — matches how the tool
 * is meant to be run locally per engineer, not as a shared multi-user service.
 *
 * Every mutation is persisted to disk (FlowPersistenceService) so a crashed process
 * or a paused recording can resume instead of losing the whole session.
 */
@Service
public class FlowSessionService implements FlowSession {

    private final FlowPersistenceService persistenceService;
    private final FlowHistoryService history;
    private volatile RecordedFlow currentFlow;

    public FlowSessionService(FlowPersistenceService persistenceService, FlowHistoryService history) {
        this.persistenceService = persistenceService;
        this.history = history;
        this.currentFlow = persistenceService.loadIfPresent();
        if (currentFlow != null) history.reset(currentFlow);
    }

    public synchronized RecordedFlow startNewFlow(String flowName) {
        currentFlow = new RecordedFlow();
        currentFlow.setFlowName(flowName);
        persistenceService.save(currentFlow);
        history.reset(currentFlow);
        return currentFlow;
    }

    public RecordedFlow requireCurrentFlow() {
        if (currentFlow == null) {
            throw new IllegalStateException("No recording in progress — start a flow first");
        }
        return currentFlow;
    }

    /** Call after any mutation to the current flow's steps (add/remove/update), so the on-disk copy never falls behind. */
    public void persistCurrentState() {
        if (currentFlow != null) {
            persistenceService.save(currentFlow);
            // One hook for history, here, because this is already the one place every mutation
            // funnels through. Snapshotting at each call site instead would mean a new editing
            // operation silently arrives with no undo.
            history.record(currentFlow);
        }
    }

    /**
     * Steps back or forward through this flow's editing history.
     *
     * @return the flow as it now stands, or empty when there is nothing in that direction
     */
    public synchronized java.util.Optional<RecordedFlow> timeTravel(boolean forward) {
        java.util.Optional<RecordedFlow> restored = forward ? history.redo() : history.undo();
        restored.ifPresent(flow -> history.whileRestoring(() -> {
            currentFlow = flow;
            persistenceService.save(flow);
        }));
        return restored;
    }

    public boolean canUndo() {
        return history.canUndo();
    }

    public boolean canRedo() {
        return history.canRedo();
    }

    public boolean hasActiveFlow() {
        return currentFlow != null;
    }

    /**
     * Makes an already-recorded flow the current one again — re-opening a finished recording
     * so it can be edited and regenerated, rather than re-walked on the phone.
     *
     * It keeps the flow's own id, which is what lets a second finish recognise the files it
     * wrote the first time and update them instead of leaving another *GeneratedDraft.java.
     */
    public synchronized RecordedFlow adoptFlow(RecordedFlow flow) {
        if (flow == null) throw new IllegalArgumentException("No flow to open");
        currentFlow = flow;
        persistenceService.save(flow);
        history.reset(flow);
        return currentFlow;
    }

    public synchronized void endFlow() {
        currentFlow = null;
        persistenceService.clear();
    }
}
