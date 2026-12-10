package com.jar.flowcapture.capture;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Undo and redo for the whole flow, not just the last recorded step.
 *
 * Until now the only way back was "undo the last step", which is the right tool for a mis-tap
 * and useless for everything else. Once a flow can be dragged, pasted, regrouped and muted, a
 * single wrong drop in a forty-step flow is unrecoverable, and the fear of that is what stops
 * people editing a recording at all — they re-record instead.
 *
 * Whole-flow JSON snapshots rather than a command log: a command log needs an inverse for
 * every operation, and a missing or wrong inverse corrupts the flow in a way nobody notices
 * until codegen. A flow is a few hundred kilobytes at worst, and this is a local tool with one
 * user, so the simple thing that cannot be subtly wrong is the right trade.
 */
@Slf4j
@Service
public class FlowHistoryService {

    /** Enough to cover a bad editing run without holding a session's entire history in memory. */
    private static final int MAX_STATES = 60;

    private final ObjectMapper objectMapper = new ObjectMapper()
            .findAndRegisterModules();

    private final List<String> states = new ArrayList<>();
    private int cursor = -1;
    /** Set while undo/redo is itself restoring, so the restore does not get recorded as a new state. */
    private boolean restoring;

    /** Called after every mutation. Anything after the cursor is dropped — that future is now unreachable. */
    public synchronized void record(RecordedFlow flow) {
        if (flow == null || restoring) return;
        try {
            String json = objectMapper.writeValueAsString(flow);
            if (cursor >= 0 && cursor < states.size() && states.get(cursor).equals(json)) return;
            while (states.size() > cursor + 1) states.remove(states.size() - 1);
            states.add(json);
            if (states.size() > MAX_STATES) states.remove(0);
            cursor = states.size() - 1;
        } catch (Exception e) {
            // History is a convenience. Losing a snapshot must never cost someone their step.
            log.warn("Could not snapshot the flow for undo ({})", e.getMessage());
        }
    }

    public synchronized boolean canUndo() {
        return cursor > 0;
    }

    public synchronized boolean canRedo() {
        return cursor >= 0 && cursor < states.size() - 1;
    }

    public synchronized Optional<RecordedFlow> undo() {
        if (!canUndo()) return Optional.empty();
        cursor--;
        return read(states.get(cursor));
    }

    public synchronized Optional<RecordedFlow> redo() {
        if (!canRedo()) return Optional.empty();
        cursor++;
        return read(states.get(cursor));
    }

    /** A new or re-opened flow starts its own history — undoing into a different flow would be nonsense. */
    public synchronized void reset(RecordedFlow flow) {
        states.clear();
        cursor = -1;
        record(flow);
    }

    synchronized void whileRestoring(Runnable action) {
        restoring = true;
        try {
            action.run();
        } finally {
            restoring = false;
        }
    }

    private Optional<RecordedFlow> read(String json) {
        try {
            return Optional.of(objectMapper.readValue(json, RecordedFlow.class));
        } catch (Exception e) {
            log.warn("Could not restore that step of history ({})", e.getMessage());
            return Optional.empty();
        }
    }
}
