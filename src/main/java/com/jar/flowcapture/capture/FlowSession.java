package com.jar.flowcapture.capture;

/**
 * The part of the flow session anything outside this package actually needs.
 *
 * {@link FlowSessionService} does rather more than this — undo history, persistence, loading
 * the session back after a restart — and reads from disk in its constructor. A caller that
 * only starts flows and reads the current one should not have to care about any of that, nor
 * be impossible to test without a home directory.
 */
public interface FlowSession {

    RecordedFlow startNewFlow(String flowName);

    RecordedFlow requireCurrentFlow();

    void persistCurrentState();
}
