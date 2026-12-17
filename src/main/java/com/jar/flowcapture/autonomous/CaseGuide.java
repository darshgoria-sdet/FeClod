package com.jar.flowcapture.autonomous;

import com.jar.flowcapture.autonomous.ScreenDigestService.ScreenDigest;
import com.jar.flowcapture.autonomous.ScreenDigestService.ScreenElement;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Follows one case step by step, and answers for the model wherever no judgement is needed:
 * a step done before ({@link StepMemory}), an expected result that only says some words are on
 * screen, and the end of a case whose every result is checked.
 *
 * It answers in the model's own JSON, so the parser and the runner's guardrails treat both
 * alike. When it is unsure it says nothing, and the model is asked.
 *
 * It also decides what is worth remembering. A step is learned when a check at or after it
 * holds, because that shows the actions led where the case meant to go.
 */
final class CaseGuide {

    /** More than this for one step is a search, not a way to do it. */
    private static final int MAX_MOVES = 4;
    private static final Pattern ONLY_LOOKS = Pattern.compile("^(check|verify|confirm|observe|see that|look at)\\b(?!.*\\b(box|checkbox)\\b).*",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern GOES_BACK = Pattern.compile("\\b(back|close|dismiss|return|leave|exit|cancel)\\b",
            Pattern.CASE_INSENSITIVE);

    private final RunnerTestCase testCase;
    private final StepMemory memory;

    /** The step being worked on, from 1; past the last one when all are done. */
    private int cursor = 1;
    /** The step the model has taken over, or 0. */
    private int handed;
    private final Set<Integer> finished = new HashSet<>();

    private StepMemory.Way way;
    private int at;
    private boolean anotherLook;

    private final Map<Integer, List<StepMemory.Move>> did = new HashMap<>();
    /** Steps whose actions are not fit to repeat: wandered, or an element with nothing to know it by. */
    private final Set<Integer> unfit = new HashSet<>();
    private final Map<Integer, StepMemory.Way> replayed = new HashMap<>();
    private final Set<Integer> confirmed = new HashSet<>();

    int modelCalls;
    /** Of those, how many the cheaper model answered well enough to act on. */
    int quickCalls;
    int remembered;

    CaseGuide(RunnerTestCase testCase, StepMemory memory) {
        this.testCase = testCase;
        this.memory = memory;
    }

    /** What to do next without asking anyone, as a model would have answered; empty when the model must be asked. */
    Optional<String> next(ScreenDigest digest, Set<Integer> checked, Map<Integer, Set<String>> found) {
        anotherLook = false;
        while (cursor <= testCase.steps().size()) {
            int step = cursor;
            String text = testCase.steps().get(step - 1);
            if (checked.contains(step)) {
                finish(step);
                cursor++;
                continue;
            }
            if (!finished.contains(step)) {
                if (handed == step) {
                    // The model is in the middle of this step; its result showing is the end of it.
                    return did.containsKey(step) ? check(step, digest, found) : Optional.empty();
                }
                if (way == null) {
                    way = memory.recall(text, digest);
                    at = 0;
                    if (way == null) {
                        if (ONLY_LOOKS.matcher(text).matches()) {
                            finished.add(step);
                            continue;
                        }
                        anotherLook = memory.knows(text);
                        return Optional.empty();
                    }
                    replayed.put(step, way);
                }
                skipNeedlessScrolls(digest);
                if (at < way.getMoves().size()) {
                    JSONObject reply = way.getMoves().get(at).reply(digest);
                    if (reply == null) {
                        anotherLook = true;
                        return Optional.empty();
                    }
                    return answer(reply, step, "Step " + step + " done the way it worked before");
                }
                finish(step);
            }
            if (testCase.expected().get(step - 1).isBlank()) {
                cursor++;
                continue;
            }
            Optional<String> check = check(step, digest, found);
            anotherLook = check.isEmpty() && ExpectedText.isOnlyPresence(testCase.expected().get(step - 1));
            return check;
        }
        // Only where something was checked: a case with nothing to check is the model's to call done.
        List<Integer> expectations = testCase.stepsWithExpectations();
        if (expectations.isEmpty() || !checked.containsAll(expectations)) return Optional.empty();
        return Optional.of(new JSONObject().put("action", "DONE").put("confidence", "HIGH")
                .put("reasoning", "Every step was carried out and every expected result was found on screen.").toString());
    }

    /** True when the answer may only be a moment away: the screen it belongs to could still be loading. */
    boolean anotherLook() {
        return anotherLook;
    }

    /** Nothing here could answer, or what it answered did not work: this step is the model's. */
    void handOver() {
        if (way != null) {
            memory.doubt(way);
            replayed.remove(cursor);
            if (at > 0) unfit.add(cursor); // The model only does the rest of it.
            way = null;
        }
        handed = cursor;
    }

    /** The last action left the screen as it was, so it is no way to do the step. */
    void nothingHappened() {
        if (way != null && at > 0) {
            memory.forget(way);
            replayed.remove(cursor);
            way = null;
            unfit.add(cursor);
        } else {
            List<StepMemory.Move> moves = did.get(cursor);
            if (moves != null && !moves.isEmpty()) moves.remove(moves.size() - 1);
            finished.remove(cursor);
        }
        handed = cursor;
    }

    /** @param digest the screen the action was chosen on */
    void performed(RunnerDecision d, ScreenDigest digest, boolean done, boolean inWebView, boolean fromMemory) {
        if (!done) {
            if (fromMemory) handOver();
            return;
        }
        if (fromMemory) remembered++;
        if (!d.touchesTheDevice()) return;
        if (fromMemory) {
            at++;
            return;
        }
        boolean known = d.testCaseStep() != null && d.testCaseStep() >= 1 && d.testCaseStep() <= testCase.steps().size();
        int step = known ? d.testCaseStep() : Math.min(cursor, testCase.steps().size());
        if (step > cursor) {
            // Acting on a later step is the model saying the ones before it are done.
            for (int s = cursor; s < step; s++) finish(s);
            cursor = step;
        }
        StepMemory.Move move = inWebView ? null : StepMemory.Move.of(d, digest);
        boolean strays = d.action() == RunnerDecision.Action.BACK && !GOES_BACK.matcher(testCase.steps().get(step - 1)).find();
        if (!known || step < cursor || move == null || strays) unfit.add(step);
        else did.computeIfAbsent(step, s -> new ArrayList<>()).add(move);
        handed = step;
        if (d.stepDone()) finish(step);
    }

    /** This step's expected result was found on screen, which also vouches for the steps that led here. */
    void checked(int step) {
        for (int s = 1; s <= step && s <= testCase.steps().size(); s++) vouchFor(s);
        // A result can be on screen before the steps to it are done. Only steps that were done
        // are passed over; for the rest the case is not finished, whatever has been checked.
        while (cursor <= step && (finished.contains(cursor) || did.containsKey(cursor) || unfit.contains(cursor)
                || ONLY_LOOKS.matcher(testCase.steps().get(cursor - 1)).matches())) {
            finish(cursor);
            cursor++;
        }
    }

    void ended(AutonomousRunner.Outcome outcome) {
        switch (outcome) {
            case DONE -> {
                for (int s = 1; s <= testCase.steps().size(); s++) vouchFor(s);
            }
            case STUCK, FAILED, NO_PROGRESS, LOOPING, LEFT_THE_APP, BUDGET_EXHAUSTED ->
                    replayed.forEach((step, used) -> {
                        if (!confirmed.contains(step)) memory.doubt(used);
                    });
            default -> {
                // Stopped from outside: says nothing about the steps.
            }
        }
    }

    private void vouchFor(int step) {
        if (confirmed.contains(step)) return;
        StepMemory.Way used = replayed.get(step);
        List<StepMemory.Move> moves = did.getOrDefault(step, List.of());
        if (used != null) memory.worked(used);
        else if (!unfit.contains(step) && !moves.isEmpty() && moves.size() <= MAX_MOVES) {
            memory.learn(testCase.steps().get(step - 1), moves);
        } else return;
        confirmed.add(step);
    }

    private void finish(int step) {
        finished.add(step);
        if (step == cursor) way = null;
        if (handed == step) handed = 0;
    }

    /** Scrolling past an element already in view would lose it. */
    private void skipNeedlessScrolls(ScreenDigest digest) {
        List<StepMemory.Move> moves = way.getMoves();
        int to = at;
        while (to < moves.size() && moves.get(to).isScroll()) to++;
        if (to > at && to < moves.size() && moves.get(to).target() != null && moves.get(to).reply(digest) != null) at = to;
    }

    /** A check for the first quoted phrase not found yet, when finding the phrases is all the expected result asks. */
    private Optional<String> check(int step, ScreenDigest digest, Map<Integer, Set<String>> found) {
        String expected = testCase.expected().get(step - 1);
        if (!ExpectedText.isOnlyPresence(expected)) return Optional.empty();
        for (String phrase : ExpectedText.required(expected)) {
            if (found.getOrDefault(step, Set.of()).contains(phrase)) continue;
            List<ScreenElement> showing = digest.elements().stream().filter(e -> e.centre() != null
                    && !ExpectedText.shownBy(List.of(phrase), e.text(), e.contentDesc()).isEmpty()).toList();
            if (showing.isEmpty()) return Optional.empty();
            ScreenElement best = showing.stream()
                    .filter(e -> phrase.equalsIgnoreCase(e.text().strip()) || phrase.equalsIgnoreCase(e.contentDesc().strip()))
                    .findFirst().orElse(showing.size() == 1 ? showing.get(0) : null);
            if (best == null) return Optional.empty();
            return answer(new JSONObject().put("action", "ASSERT").put("assertKind", "VISIBLE").put("nodeId", best.id())
                    .put("confidence", "HIGH"), step, "Step " + step + " expects \"" + phrase + "\", and it is on screen");
        }
        return Optional.empty();
    }

    private static Optional<String> answer(JSONObject reply, int step, String why) {
        return Optional.of(reply.put("testCaseStep", step).put("reasoning", why).toString());
    }
}
