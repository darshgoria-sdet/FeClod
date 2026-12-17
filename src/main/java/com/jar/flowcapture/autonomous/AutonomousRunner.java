package com.jar.flowcapture.autonomous;

import com.jar.flowcapture.appium.AppiumSessionService;
import com.jar.flowcapture.autonomous.ScreenDigestService.ScreenDigest;
import com.jar.flowcapture.autonomous.ScreenDigestService.ScreenElement;
import com.jar.flowcapture.bifrost.BifrostClient;
import com.jar.flowcapture.capture.ElementDescription;
import com.jar.flowcapture.capture.RecordedStep;
import com.jar.flowcapture.capture.StepAssertion;
import com.jar.flowcapture.capture.StepRecordingService;
import com.jar.flowcapture.capture.UtilityArgs;
import com.jar.flowcapture.catalog.ReusableMethod;
import com.jar.flowcapture.codegen.NameUtils;
import com.jar.flowcapture.inspect.PageSourceTreeService;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Drives the app from a written test case, recording what it does as an ordinary flow.
 *
 * <h2>It is a second client of the recording path, not a second recorder</h2>
 *
 * Every action goes through {@link StepRecordingService}, the same code a QA tapping the
 * mirror goes through. So a flow this produces is indistinguishable from a recorded one, and
 * everything the studio already does to a flow — replay, locator re-pointing, loops,
 * assertions, codegen, the style gate — works on it unchanged. When the runner gets a step
 * wrong, and it will, a person opens that flow in the editor and fixes the step. A tool that
 * generated Java directly would have nothing to open.
 *
 * <h2>Stopping is a feature</h2>
 *
 * Most of what follows is about ending the run early and saying why. An agent that keeps
 * going produces a long flow that looks like work and tests nothing, and the cost of that is
 * not the wasted minutes — it is that the next person stops trusting any flow the runner
 * made.
 */
@Slf4j
@Service
public class AutonomousRunner {

    /** Enough for a real journey, few enough that a lost runner is stopped rather than billed. */
    public static final int DEFAULT_STEP_BUDGET = 40;

    /** A model that cannot produce a usable reply three times running will not on the fourth. */
    public static final int MAX_CONSECUTIVE_REJECTIONS = 3;

    /** Two actions that changed nothing means the runner is pressing something inert. */
    public static final int MAX_NO_PROGRESS = 2;

    /** The same action on the same element, three times in a row, is a loop and not persistence. */
    public static final int MAX_REPEATS = 3;

    /**
     * Scrolling the same way several times running is how a long list gets read, so it gets a
     * longer leash than a repeated tap. A scroll that stops moving the screen is caught sooner,
     * by the end-of-list check; this only stops a run spinning through an endless feed.
     */
    public static final int MAX_SCROLLS_IN_A_ROW = 8;

    public enum Outcome {
        /** The model says every step of the test case has been carried out. */
        DONE,
        /** The model could not see a way forward and said so. */
        STUCK,
        /**
         * The app visibly did not do what the test case expects — the bug the test is for.
         * Not a success, but not the runner's failure either: the run worked, the app did not.
         */
        FAILED,
        /** The step budget ran out. */
        BUDGET_EXHAUSTED,
        /** Actions stopped changing the screen. */
        NO_PROGRESS,
        /** The same action, over and over. */
        LOOPING,
        /** The device left the app under test. */
        LEFT_THE_APP,
        /** The model could not be reached, or would not answer in the agreed shape. */
        MODEL_UNAVAILABLE,
        /** The gateway refuses this key: its budget is used up, or it is not valid. No later case can do better. */
        MODEL_REFUSED,
        /** Someone pressed stop. */
        CANCELLED;

        public boolean isSuccess() {
            return this == DONE;
        }
    }

    /** One turn, kept for the dashboard so a reviewer sees what the runner thought it was doing. */
    public record Turn(int number, String action, String reasoning, String note) {}

    /**
     * @param softFailures copy that differs from the test case where the feature works: each
     *                     says which step, what was expected and what the screen shows. A run
     *                     can be DONE and still have these; the plan calls that a soft fail.
     * @param modelCalls   how many times the model was asked
     * @param remembered   actions and checks done without asking it
     * @param quickCalls   of the model calls, those where the cheaper model's answer was used
     * @param dollars      roughly what the calls cost
     */
    public record RunReport(Outcome outcome, String reason, List<Turn> turns, int stepsRecorded,
                            List<String> softFailures, int modelCalls, int remembered,
                            int quickCalls, double dollars) {
        public RunReport(Outcome outcome, String reason, List<Turn> turns, int stepsRecorded, List<String> softFailures) {
            this(outcome, reason, turns, stepsRecorded, softFailures, 0, 0, 0, 0);
        }

        public RunReport(Outcome outcome, String reason, List<Turn> turns, int stepsRecorded) {
            this(outcome, reason, turns, stepsRecorded, List.of());
        }

        public RunReport {
            softFailures = softFailures == null ? List.of() : List.copyOf(softFailures);
        }

        public boolean isSuccess() {
            return outcome.isSuccess();
        }
    }

    @Data
    public static class Settings {
        private int stepBudget = DEFAULT_STEP_BUDGET;
        /**
         * Every test in the FE repo starts and ends on the home feed and proves it with
         * HomeScreenLocators.profileIcon. On, a case is recorded between two RETURN_TO_HOME
         * steps: one that proves where it started, one that takes it back and proves it got
         * there. A case that cannot do either does not pass.
         */
        private boolean homeToHome = true;
        /**
         * Before a FAIL is accepted, the runner scrolls the screen to the bottom and back to
         * the top itself and tells the model what was further down. Something "not on screen"
         * is very often just below the fold — C35 failed on an expanded coupon list it never
         * scrolled.
         */
        private boolean searchBeforeFail = true;
        /**
         * Simple steps are asked of the cheaper model. It only ever chooses what to do next:
         * whether the app is right or wrong is always the usual model's word.
         */
        private boolean cheaperFirst;
        /** Off by default: a first run should be watched, not trusted. */
        private boolean stopOnLowConfidence;
        /**
         * How long the device gets to respond to an action before the screen is called
         * unchanged, and how long a blank, still-loading screen gets to fill in. Generous on
         * purpose: a Jar screen often waits on a network call, and calling a slow app stuck
         * ends a run that was working.
         */
        private long settleTimeoutMs = 5_000;
        /** How often the screen is re-read while waiting. */
        private long settlePollMs = 250;
    }

    private final AppiumSessionService appium;
    private final PageSourceTreeService trees;
    private final ScreenDigestService digests;
    private final DecisionParser parser;
    private final ModelVoice model;
    private final StepRecordingService recorder;
    private final StepMemory memory;

    /** Remembers steps only as long as it lives. */
    AutonomousRunner(AppiumSessionService appium, PageSourceTreeService trees,
                     ScreenDigestService digests, DecisionParser parser,
                     ModelVoice model, StepRecordingService recorder) {
        this(appium, trees, digests, parser, model, recorder, new StepMemory(null));
    }

    @org.springframework.beans.factory.annotation.Autowired
    public AutonomousRunner(AppiumSessionService appium, PageSourceTreeService trees,
                            ScreenDigestService digests, DecisionParser parser,
                            ModelVoice model, StepRecordingService recorder, StepMemory memory) {
        this.memory = memory;
        this.appium = appium;
        this.trees = trees;
        this.digests = digests;
        this.parser = parser;
        this.model = model;
        this.recorder = recorder;
    }

    public RunReport run(RunnerTestCase testCase, Settings settings) {
        return run(testCase, settings, () -> false, turn -> {});
    }

    public RunReport run(RunnerTestCase testCase, Settings settings,
                         java.util.function.BooleanSupplier stopRequested) {
        return run(testCase, settings, stopRequested, turn -> {});
    }

    /**
     * @param stopRequested checked once per turn. A run takes minutes and a person watching it
     *                      go wrong should not have to wait for a guardrail to notice — but it
     *                      stops between turns rather than mid-action, so the flow is never
     *                      left with a tap that happened and was not recorded.
     */
    public RunReport run(RunnerTestCase testCase, Settings settings,
                         java.util.function.BooleanSupplier stopRequested,
                         java.util.function.Consumer<Turn> onTurn) {
        CaseGuide guide = new CaseGuide(testCase, memory);
        double before = model.spent();
        RunReport report = drive(testCase, settings, stopRequested, onTurn, guide);
        guide.ended(report.outcome());
        double dollars = model.spent() - before;
        log.info("{} model call(s), {} of them on the cheaper model, {} action(s) and check(s) without one, about ${}",
                guide.modelCalls, guide.quickCalls, guide.remembered, String.format(java.util.Locale.ROOT, "%.3f", dollars));
        return new RunReport(report.outcome(), report.reason(), report.turns(), report.stepsRecorded(),
                report.softFailures(), guide.modelCalls, guide.remembered, guide.quickCalls, dollars);
    }

    /**
     * Whether the cheaper model's answer can be acted on as it is. A choice of what to tap can:
     * a wrong one shows up as a screen that does not fit, and the usual model takes over. A
     * verdict cannot, since a wrong one is a bug nobody hears about. The one check it may make
     * is that quoted copy is on an element that does show it, which the runner can see itself.
     */
    private boolean goodEnough(String reply, ScreenDigest digest, RunnerTestCase testCase) {
        if (!(parser.parse(reply, digest) instanceof DecisionParser.Result.Accepted accepted)) return false;
        RunnerDecision d = accepted.decision();
        if (d.endsTheRun() || d.confidence() == RunnerDecision.Confidence.LOW) return false;
        if (d.action() != RunnerDecision.Action.ASSERT) return true;
        String expected = expectationOf(testCase, d.testCaseStep());
        return ExpectedText.isOnlyPresence(expected)
                && !shownBy(ExpectedText.required(expected), digest, d.nodeId()).isEmpty();
    }

    private RunReport drive(RunnerTestCase testCase, Settings settings,
                            java.util.function.BooleanSupplier stopRequested,
                            java.util.function.Consumer<Turn> onTurn, CaseGuide guide) {
        softFailures = new ArrayList<>();
        if (!model.isAvailable()) {
            return new RunReport(Outcome.MODEL_UNAVAILABLE,
                    "No model is configured — set flow-capture.bifrost.enabled and an API key.",
                    List.of(), 0);
        }

        List<Turn> turns = new ArrayList<>();
        String previousPageHash = null;
        RunnerDecision lastDecision = null;
        boolean lastActionTouchedTheDevice = false;
        // False for a helper that proves its own result, whose unchanged screen is a success.
        boolean lastActionExpectsChange = false;
        // Steps whose expected result an ASSERT has verified against the screen. DONE is refused
        // while any expectation is missing from here: without it a run "passes" by walking
        // through the app and checking nothing, which is a test that cannot fail.
        java.util.Set<Integer> checked = new java.util.TreeSet<>();
        // Per step, the quoted phrases of its expected result that a check has found on screen.
        // A step with quoted copy is checked only when every phrase has been found.
        java.util.Map<Integer, java.util.Set<String>> found = new java.util.HashMap<>();
        int refusedDones = 0;
        int refusedCopyFails = 0;
        // Whether this screen has been searched top to bottom since the model last acted.
        boolean searched = false;
        int searches = 0;
        // The direction a scroll last ran out of list in. The first scroll that moves nothing is
        // information; a second into the same end is a stall. Cleared whenever the screen moves.
        RunnerDecision.Direction endReached = null;
        String lastFingerprint = null;
        int streak = 0;
        int noProgress = 0;
        int rejections = 0;
        int recorded = 0;
        boolean quickWorks = settings.isCheaperFirst() && model.hasQuick();

        if (settings.isHomeToHome()) {
            String notHome = recordReturnToHome();
            if (notHome != null) {
                return report(Outcome.STUCK, "Not run: the case must start on the home feed, and " + notHome,
                        turns, recorded);
            }
            recorded++;
        }

        if (testCase.paymentMock() != null) {
            String failure = setPaymentMock(testCase.paymentMock());
            if (failure != null) {
                // Never on without it: past this point the case taps pay, and without the mock
                // that is a real payment attempt.
                return report(Outcome.STUCK, failure, turns, recorded);
            }
            recorded++;
        }

        for (int turn = 1; turn <= settings.getStepBudget(); turn++) {
            if (stopRequested.getAsBoolean()) {
                return report(Outcome.CANCELLED, "Stopped by hand after " + turns.size() + " turn(s).",
                        turns, recorded);
            }

            String wandered = foregroundWarningSafely();
            if (wandered != null) {
                // Nobody wants it loose in Settings, and a flow that walks out of the app is
                // not a flow anybody can generate a test from.
                return report(Outcome.LEFT_THE_APP, wandered, turns, recorded);
            }

            // Read only once the device has had time to respond. The instant after a tap the
            // screen is usually mid-transition — a spinner, an animation, a sheet still sliding
            // in — and judging it then calls a working app stuck. BatchRunService learned this
            // for app restarts; it is just as true after every single action.
            String pageSource = lastActionTouchedTheDevice && previousPageHash != null
                    ? awaitResponse(previousPageHash, settings, lastActionExpectsChange)
                    : readScreen();
            WebScreen web = webScreenOf(pageSource);
            ScreenDigest digest = web != null ? web.digest() : digests.digest(trees.build(pageSource, null, null));
            if (digest.elements().isEmpty()) {
                // A screen with nothing readable is a loading screen far more often than a real
                // one. Waiting is free; asking the model costs a vision call to learn it is blank.
                pageSource = awaitContent(pageSource, settings);
                web = webScreenOf(pageSource);
                digest = web != null ? web.digest() : digests.digest(trees.build(pageSource, null, null));
            }
            String pageHash = hashOf(pageSource);

            // Judged against what the device shows after waiting, not against what was asked
            // for. An assertion changes nothing on screen by design, so the turn after one is
            // never read as the device having gone inert.
            String screenNote = null;
            boolean unchanged = lastActionTouchedTheDevice && lastActionExpectsChange && previousPageHash != null
                    && previousPageHash.equals(pageHash);
            if (unchanged && lastDecision.action() == RunnerDecision.Action.SCROLL
                    && lastDecision.direction() != endReached) {
                // A scroll that moves nothing has reached the end of the list. That is a fact the
                // model needs, not a stall: it is how it learns that what it wants is not further on.
                endReached = lastDecision.direction();
                screenNote = endOfListNote(endReached);
            } else if (unchanged) {
                if (++noProgress >= MAX_NO_PROGRESS) {
                    return report(Outcome.NO_PROGRESS,
                            "The screen stayed exactly as it was for " + seconds(settings)
                                    + " after each of the last " + noProgress + " actions (the last was "
                                    + describe(lastDecision) + ").",
                            turns, recorded);
                }
                screenNote = "Note: the screen did not change in the " + seconds(settings)
                        + " after your last action. Whatever you pressed did nothing — try something"
                        + " else rather than pressing it again.";
            } else {
                noProgress = 0;
                endReached = null;
            }
            if (unchanged) guide.nothingHappened();

            String reply = null;
            if (web == null && !unchanged) {
                reply = guide.next(digest, checked, found).orElse(null);
                // What was expected is not here yet. A look costs under a second, the model several.
                for (int look = 0; reply == null && guide.anotherLook() && look < EXTRA_LOOKS && pause(settings); look++) {
                    String now = readScreen();
                    if (webScreenOf(now) != null) break;
                    pageSource = now;
                    pageHash = hashOf(now);
                    digest = digestOf(now);
                    reply = guide.next(digest, checked, found).orElse(null);
                }
            }
            previousPageHash = pageHash;
            boolean fromMemory = reply != null;

            // One self-contained message per turn, carrying only the screen in front of the
            // model. The prompt already restates the test case and every turn so far, including
            // each turn's warnings and refusals, so resending the conversation only paid again
            // for screens that no longer exist: a full screenshot per past turn, on every turn,
            // which grows with the square of the run's length.
            if (!fromMemory) {
                guide.handOver();
                List<BifrostClient.Message> request = List.of(BifrostClient.Message.userWithScreenshot(
                        turnPrompt(testCase, checked, turns, digest, screenNote, web != null),
                        ModelPicture.of(screenshotSafely())));
                // Choosing the next tap needs little thought; a turn that just went wrong gets more.
                boolean troubled = unchanged || rejections > 0 || !turns.isEmpty() && turns.get(turns.size() - 1).note() != null;
                if (quickWorks && !troubled) {
                    guide.modelCalls++;
                    try {
                        String quick = model.respondQuickly(systemPrompt(), request, 1500);
                        if (goodEnough(quick, digest, testCase)) {
                            reply = quick;
                            guide.quickCalls++;
                        }
                    } catch (BifrostClient.RefusedException e) {
                        return report(Outcome.MODEL_REFUSED, e.getMessage(), turns, recorded);
                    } catch (Exception e) {
                        // Not worth a failed case, nor a try on every turn.
                        log.warn("The cheaper model did not answer, going on without it: {}", e.getMessage());
                        quickWorks = false;
                    }
                }
                if (reply == null) try {
                    guide.modelCalls++;
                    reply = model.respond(systemPrompt(), request, 1500, troubled ? "medium" : "low");
                } catch (BifrostClient.RefusedException e) {
                    return report(Outcome.MODEL_REFUSED, e.getMessage(), turns, recorded);
                } catch (Exception e) {
                    return report(Outcome.MODEL_UNAVAILABLE, "The model could not be reached: " + e.getMessage(),
                            turns, recorded);
                }
            }

            DecisionParser.Result result = parser.parse(reply, digest);
            if (result instanceof DecisionParser.Result.Rejected rejected) {
                if (fromMemory) {
                    guide.handOver();
                    lastActionTouchedTheDevice = false;
                    continue;
                }
                if (++rejections >= MAX_CONSECUTIVE_REJECTIONS) {
                    return report(Outcome.MODEL_UNAVAILABLE,
                            "The model would not answer in the agreed shape: " + rejected.feedback(),
                            turns, recorded);
                }
                // Said back to the model rather than thrown: one unusable reply should not end a
                // run that is otherwise going fine. The refusal is a turn of its own, so the next
                // prompt's "Done so far" carries the reason.
                record(turns, new Turn(turn, "rejected", rejected.feedback(), "asked again"), onTurn);
                // The screen did not change because nothing was done to it, and that is not
                // the device being inert.
                lastActionTouchedTheDevice = false;
                continue;
            }
            rejections = 0;

            RunnerDecision decision = ((DecisionParser.Result.Accepted) result).decision();

            if (decision.action() == RunnerDecision.Action.DONE) {
                List<Integer> unchecked = testCase.stepsWithExpectations().stream()
                        .filter(step -> !checked.contains(step)).toList();
                if (!unchecked.isEmpty()) {
                    // Refused rather than accepted with a warning: a DONE with an unchecked
                    // expectation is a pass nobody verified, and a pass is what people stop
                    // reading. Bounded, so a model that will not check ends as not-passed
                    // rather than looping.
                    String why = uncheckedFeedback(testCase, unchecked);
                    if (++refusedDones >= MAX_REPEATS) {
                        record(turns, new Turn(turn, "DONE", decision.reasoning(), "refused"), onTurn);
                        return report(Outcome.STUCK, "Said the case was done " + MAX_REPEATS
                                + " times without checking what it expects. " + why, turns, recorded);
                    }
                    record(turns, new Turn(turn, "DONE", decision.reasoning(), why), onTurn);
                    lastActionTouchedTheDevice = false;
                    continue;
                }
            }

            if (decision.action() == RunnerDecision.Action.FAIL && decision.testCaseStep() != null
                    && !checked.contains(decision.testCaseStep())) {
                Optional<String> onlyCopy = onlyACopyDifference(testCase, decision.testCaseStep(), digest);
                if (onlyCopy.isPresent() && ++refusedCopyFails <= MAX_REPEATS) {
                    // Copy is never a FAIL. Bounded, so a model that insists still ends the run.
                    record(turns, new Turn(turn, "FAIL", decision.reasoning(), onlyCopy.get()), onTurn);
                    lastActionTouchedTheDevice = false;
                    continue;
                }
            }

            boolean givingUp = decision.action() == RunnerDecision.Action.FAIL
                    || decision.action() == RunnerDecision.Action.STUCK;
            if (givingUp && settings.isSearchBeforeFail() && !searched && searches < MAX_SEARCHES) {
                searches++;
                searched = true;
                String searchReport = searchTheScreen(digest, web != null, testCase, decision.testCaseStep(), settings);
                record(turns, new Turn(turn, decision.action().name(), decision.reasoning(), searchReport), onTurn);
                lastActionTouchedTheDevice = false;
                continue;
            }

            if (decision.endsTheRun()) {
                record(turns, new Turn(turn, decision.action().name(), decision.reasoning(), null), onTurn);
                Outcome outcome = switch (decision.action()) {
                    case DONE -> Outcome.DONE;
                    case FAIL -> Outcome.FAILED;
                    default -> Outcome.STUCK;
                };
                String reason = decision.reasoning();
                if (settings.isHomeToHome() && outcome != Outcome.STUCK) {
                    String notHome = recordReturnToHome();
                    if (notHome == null) {
                        recorded++;
                    } else if (outcome == Outcome.DONE) {
                        // Strict: a test that cannot get back to the home feed leaves the next
                        // one stranded, so it has not passed, however well its checks went.
                        return report(Outcome.STUCK, "Every check held, but the case must end on the "
                                + "home feed, and " + notHome, turns, recorded);
                    } else {
                        reason += " (and it could not get back to the home feed: " + notHome + ")";
                    }
                }
                int expectations = testCase.stepsWithExpectations().size();
                if (outcome == Outcome.DONE && expectations > 0) {
                    reason += " (" + (expectations == 1 ? "the expected result was"
                            : "all " + expectations + " expected results were") + " checked on screen)";
                }
                if (outcome == Outcome.FAILED && decision.testCaseStep() != null) {
                    reason = "Step " + decision.testCaseStep() + ": " + reason;
                }
                return report(outcome, reason, turns, recorded);
            }

            if (settings.isStopOnLowConfidence() && decision.confidence() == RunnerDecision.Confidence.LOW) {
                record(turns, new Turn(turn, decision.action().name(), decision.reasoning(),
                        "low confidence"), onTurn);
                return report(Outcome.STUCK,
                        "Stopped at a step the model was not sure about: " + decision.reasoning(),
                        turns, recorded);
            }

            // Consecutive, not cumulative. Counted over a whole run, every scroll fell in one
            // bucket — a scroll names no element, so each was "SCROLL:null" — and the third
            // scroll anywhere in the run, in either direction, ended it as a loop. Reading a long
            // list is not a loop; the identical thing again and again with nothing between is.
            String fingerprint = fingerprintOf(decision);
            streak = fingerprint.equals(lastFingerprint) ? streak + 1 : 1;
            lastFingerprint = fingerprint;
            int limit = decision.action() == RunnerDecision.Action.SCROLL ? MAX_SCROLLS_IN_A_ROW : MAX_REPEATS;
            if (streak >= limit) {
                return report(Outcome.LOOPING,
                        "The same action " + limit + " times in a row: " + fingerprint, turns, recorded);
            }

            lastActionTouchedTheDevice = decision.touchesTheDevice();
            lastActionExpectsChange = decision.expectsTheScreenToChange();
            lastDecision = decision;
            List<String> required = decision.action() == RunnerDecision.Action.ASSERT
                    ? ExpectedText.required(expectationOf(testCase, decision.testCaseStep())) : List.of();
            List<String> shown = shownBy(required, digest, decision.nodeId());
            String copyDifference = null;
            // A text check whose words differ from the screen only as copy does: the check is
            // recorded against what the screen says, so the generated test passes on it too,
            // and the difference is reported as a soft failure.
            RunnerDecision softened = softenTextCheck(decision, digest);
            if (softened != decision && softened.expected().equalsIgnoreCase(decision.expected().strip())) {
                decision = softened; // Capitals only: styling, not copy. Check the exact text, say nothing.
            } else if (softened != decision) {
                copyDifference = "step " + decision.testCaseStep() + ": expected \"" + decision.expected()
                        + "\", the screen shows \"" + softened.expected() + "\"";
                decision = softened;
            }
            // Whichever kind of check found it — VISIBLE, or a text check softened above — a
            // quoted phrase the element shows in other words counts as found: a soft failure,
            // not a reason to refuse the check. (Missing this for text checks failed C19.)
            if (!required.isEmpty() && shown.isEmpty()) {
                String quoted = copyDifference(decision, digest, required);
                if (quoted != null) {
                    shown = required;
                    if (copyDifference == null) copyDifference = quoted;
                }
            }
            Performed performed = !required.isEmpty() && shown.isEmpty()
                    ? Performed.refused(quotedTextMissing(testCase, decision, digest, required))
                    : perform(decision, digest, web);
            if (copyDifference != null && performed.done()) {
                softFailures.add(copyDifference);
                performed = new Performed(true, performed.recorded(), "Checked. The copy differs, noted as a "
                        + "soft failure (" + copyDifference + "). Carry on with the case.");
            }
            // "Did it, but you should know something" and "could not do it" are different
            // things: the first leaves a step in the flow and the second does not, and
            // conflating them makes the run report lie about how much it actually recorded.
            // Either way the feedback rides on the turn, which the next prompt replays.
            if (performed.recorded()) recorded++;
            guide.performed(decision, digest, performed.done(), web != null, fromMemory);
            if (decision.touchesTheDevice()) searched = false;
            if (decision.action() == RunnerDecision.Action.ASSERT && performed.done()
                    && decision.testCaseStep() != null) {
                java.util.Set<String> soFar = found.computeIfAbsent(decision.testCaseStep(), k -> new java.util.HashSet<>());
                soFar.addAll(shown);
                if (soFar.containsAll(required) && checked.add(decision.testCaseStep())) guide.checked(decision.testCaseStep());
            }
            record(turns, new Turn(turn, actionName(decision), decision.reasoning(),
                    performed.feedback()), onTurn);
        }

        return report(Outcome.BUDGET_EXHAUSTED,
                "Ran out of steps after " + settings.getStepBudget()
                        + " without finishing the test case.", turns, recorded);
    }

    /**
     * @param recorded whether a step was appended to the flow
     * @param feedback a sentence for the model, or null when there is nothing to say
     */
    /**
     * @param done     the action happened — false only when it was refused
     * @param recorded it became a step of its own; a check folded into the step before it
     *                 was done but is not a new step
     */
    private record Performed(boolean done, boolean recorded, String feedback) {
        static Performed ok() {
            return new Performed(true, true, null);
        }

        static Performed okWithWarning(String feedback) {
            return new Performed(true, true, feedback);
        }

        static Performed refused(String feedback) {
            return new Performed(false, false, feedback);
        }
    }

    private Performed perform(RunnerDecision decision, ScreenDigest digest, WebScreen web) {
        if (web != null) return performInWebView(decision, digest, web);
        if (decision.action() == RunnerDecision.Action.UTILITY
                && decision.utility().method().getKind() == ReusableMethod.Kind.SWITCH_TO_NATIVE) {
            return Performed.refused("The driver is already in the native app; SWITCH_TO_NATIVE is only for "
                    + "coming back out of a WebView.");
        }
        switch (decision.action()) {
            case TAP -> {
                Optional<ScreenElement> element = elementOf(digest, decision.nodeId());
                if (element.isEmpty() || element.get().centre() == null) {
                    return Performed.refused("Element #" + decision.nodeId() + " has no position on screen.");
                }
                int[] centre = element.get().centre();
                // The model chose an element; the coordinates come from that element's own
                // bounds. A model that invents pixels taps the wrong thing.
                StepRecordingService.Recorded step = recorder.recordTap(centre[0], centre[1], decision.label());
                return warnIfUnfindable(step.step())
                        .map(Performed::okWithWarning)
                        .orElseGet(Performed::ok);
            }
            case INPUT -> {
                Optional<ScreenElement> element = elementOf(digest, decision.nodeId());
                if (element.isEmpty() || element.get().centre() == null) {
                    return Performed.refused("Element #" + decision.nodeId() + " has no position on screen.");
                }
                int[] centre = element.get().centre();
                StepRecordingService.Recorded step =
                        recorder.recordInput(centre[0], centre[1], decision.label(), decision.value());
                return warnIfUnfindable(step.step())
                        .map(Performed::okWithWarning)
                        .orElseGet(Performed::ok);
            }
            case SCROLL -> {
                recorder.recordScroll(decision.direction() == RunnerDecision.Direction.DOWN);
                return Performed.ok();
            }
            case BACK -> {
                recorder.recordBack();
                return Performed.ok();
            }
            case UTILITY -> {
                return performUtility(decision.utility(), digest);
            }
            case ASSERT -> {
                return recordCheck(decision, digest);
            }
            default -> {
                return Performed.refused(decision.action() + " is not something this runner can do yet.");
            }
        }
    }

    /**
     * The same actions, inside the app's WebView, acting through web locators.
     *
     * Each element is found again the way the generated test will find it — by its HTML id,
     * test attribute or text — and the step is recorded only if that works. Scrolling is done
     * but not recorded: the generated test finds web elements anywhere on the page, and a
     * click scrolls to its element by itself, so a recorded scroll would be a gesture the
     * WebView context does not even take.
     */
    private Performed performInWebView(RunnerDecision decision, ScreenDigest digest, WebScreen web) {
        WebScreen.WebNode node = decision.nodeId() == null ? null : web.nodes().get(decision.nodeId());
        try {
            switch (decision.action()) {
                case TAP -> {
                    var step = recorder.recordWebTap(WebScreen.candidates(node), decision.label());
                    return warnIfUnfindable(step.step()).map(Performed::okWithWarning).orElseGet(Performed::ok);
                }
                case INPUT -> {
                    var step = recorder.recordWebInput(WebScreen.candidates(node), decision.label(), decision.value());
                    return warnIfUnfindable(step.step()).map(Performed::okWithWarning).orElseGet(Performed::ok);
                }
                case ASSERT -> {
                    Optional<ScreenElement> element = elementOf(digest, decision.nodeId());
                    if (element.isEmpty()) return Performed.refused("There is no element #" + decision.nodeId() + ".");
                    Optional<String> doesNotHold = mismatch(decision, element.get());
                    if (doesNotHold.isPresent()) return Performed.refused(doesNotHold.get());
                    var recorded = recorder.recordWebCheck(WebScreen.candidates(node),
                            labelFor(decision, element.get()), assertionOf(decision));
                    boolean isOwnStep = recorded.step().getActionType() == RecordedStep.ActionType.CHECK;
                    return new Performed(true, isOwnStep, warnIfUnfindable(recorded.step()).orElse(null));
                }
                case SCROLL -> {
                    appium.scrollWebPage(decision.direction() == RunnerDecision.Direction.DOWN);
                    return new Performed(true, false, "Scrolled the web page. Inside a WebView this is not "
                            + "recorded: the test finds web elements wherever they are on the page.");
                }
                case BACK -> {
                    recorder.recordBack();
                    return Performed.ok();
                }
                case UTILITY -> {
                    if (decision.utility().method().getKind() != ReusableMethod.Kind.SWITCH_TO_NATIVE) {
                        return Performed.refused("Inside the WebView the only helper that applies is "
                                + "SWITCH_TO_NATIVE; the others work on the native app. Tap, type, scroll and "
                                + "check work here as usual.");
                    }
                    return performUtility(decision.utility(), digest);
                }
                default -> {
                    return Performed.refused(decision.action() + " is not something this runner can do yet.");
                }
            }
        } catch (IllegalArgumentException e) {
            // The recorder's way of saying it could not find the element again: nothing was
            // recorded, and the model can pick something else while the page is still up.
            return Performed.refused(e.getMessage());
        }
    }

    /**
     * Calls one of the repo's helpers through the same path the dashboard's quick actions use.
     *
     * Element arguments are resolved the way a person resolves them: an on-screen one from the
     * element's own position, exactly as a tap is; an off-screen one from the words the model
     * gave, exactly as the "describe it" box builds them. The helper then runs, and only if it
     * works is a step recorded.
     *
     * A helper that cannot do what was asked — the text never appeared after six scrolls, the
     * home screen's anchor is not in the target repo — is the model's to hear about, not a
     * reason to end the run: it is the same kind of mistake as tapping the wrong thing, and the
     * model is the one who can try something else while the screen is still up.
     */
    private Performed performUtility(RunnerDecision.UtilityCall call, ScreenDigest digest) {
        UtilityArgs args = new UtilityArgs();
        for (Map.Entry<String, Integer> argument : call.onScreen().entrySet()) {
            Optional<ScreenElement> element = elementOf(digest, argument.getValue());
            if (element.isEmpty() || element.get().centre() == null) {
                return Performed.refused("Element #" + argument.getValue() + " has no position on screen.");
            }
            int[] centre = element.get().centre();
            args.getElements().add(new UtilityArgs.ElementTarget(argument.getKey(),
                    NameUtils.toFieldName(nameOf(element.get(), argument.getKey())),
                    recorder.candidatesAt(centre[0], centre[1]), null));
        }
        for (Map.Entry<String, String> argument : call.offScreen().entrySet()) {
            args.getElements().add(new UtilityArgs.ElementTarget(argument.getKey(),
                    NameUtils.toFieldName(argument.getValue()),
                    ElementDescription.candidates(ElementDescription.Kind.TEXT, argument.getValue()), null));
        }

        try {
            recorder.recordUtility(call.method(), args);
            if (call.method().getKind() == ReusableMethod.Kind.CLOSE_APP) reopen();
            return Performed.ok();
        } catch (IllegalArgumentException e) {
            // The executor's documented way of saying "could not": an element it did not find,
            // an argument it could not use. Nothing was recorded.
            return Performed.refused(call.method().getKind() + " did not work: " + e.getMessage());
        }
    }

    /**
     * The other half of a restart. The wait is recorded too: the generated test needs the app
     * past its splash screen as much as this run does.
     */
    private void reopen() {
        recorder.recordUtility(parser.catalogMethod(ReusableMethod.Kind.OPEN_APP).orElseThrow(), new UtilityArgs());
        UtilityArgs wait = new UtilityArgs();
        wait.getScalars().add(new UtilityArgs.ScalarArg("seconds", "8"));
        recorder.recordUtility(parser.catalogMethod(ReusableMethod.Kind.WAIT_FOR_SECONDS).orElseThrow(), wait);
    }

    /**
     * A field name for an element argument, from what is on it.
     *
     * Falls back to the parameter's own name — "coinElement" — for an element with nothing on
     * it, which in a swipe-to-buy flow is most of them, and is still more use than "element".
     */
    private static String nameOf(ScreenElement element, String parameter) {
        for (String candidate : new String[]{element.text(), element.contentDesc()}) {
            if (candidate != null && !candidate.isBlank()) return candidate;
        }
        return parameter;
    }

    /** How a turn is listed back to the model: a helper by its name, everything else by its action. */
    private static String actionName(RunnerDecision decision) {
        if (decision.action() != RunnerDecision.Action.UTILITY || decision.utility() == null) {
            return decision.action().name();
        }
        RunnerDecision.UtilityCall call = decision.utility();
        StringBuilder name = new StringBuilder("UTILITY ").append(call.method().getKind());
        if (!call.offScreen().isEmpty()) name.append(" ").append(call.offScreen().values());
        if (!call.onScreen().isEmpty()) {
            name.append(" ").append(call.onScreen().values().stream().map(id -> "#" + id).toList());
        }
        return name.toString();
    }

    /**
     * Records the check the model asked for, against the element the model named.
     *
     * The element matters: a UI test almost always verifies something other than the thing it
     * just pressed — tap a tab, check a title appeared. An earlier version ignored the node id
     * and hung every check on the previous step, which generated an assertion against the
     * previous step's element and so asserted the wrong thing. The recorder decides whether
     * this becomes a step of its own or folds into the previous one.
     */
    private Performed recordCheck(RunnerDecision decision, ScreenDigest digest) {
        Optional<ScreenElement> element = elementOf(digest, decision.nodeId());
        if (element.isEmpty() || element.get().centre() == null) {
            return Performed.refused("Element #" + decision.nodeId() + " has no position on screen, "
                    + "so there is nothing to check. Name an element from the list.");
        }

        Optional<String> doesNotHold = mismatch(decision, element.get());
        if (doesNotHold.isPresent()) return Performed.refused(doesNotHold.get());

        StepAssertion assertion = assertionOf(decision);
        // Deliberately no message: codegen writes one from the element and the kind
        // ("rewards title was not visible"), which is what a failure report should say. The
        // model's reasoning is first-person narration about its own turn — "Step 1 is done;
        // for step 2 I assert..." — which reads as nonsense in CI. It is kept in the run log,
        // where it explains the decision to whoever is watching.

        int[] centre = element.get().centre();
        StepRecordingService.Recorded recorded =
                recorder.recordCheck(centre[0], centre[1], labelFor(decision, element.get()), assertion);

        // Whether this became a step of its own is the recorder's call, so ask rather than
        // assume: the run report must not claim a step that was folded into the previous one.
        boolean isOwnStep = recorded.step().getActionType() == RecordedStep.ActionType.CHECK;
        return warnIfUnfindable(recorded.step())
                .map(warning -> new Performed(true, isOwnStep, warning))
                .orElseGet(() -> new Performed(true, isOwnStep, null));
    }

    private static StepAssertion assertionOf(RunnerDecision decision) {
        StepAssertion assertion = new StepAssertion();
        assertion.setKind(StepAssertion.Kind.valueOf(decision.assertKind().name()));
        assertion.setExpected(decision.expected());
        return assertion;
    }

    /**
     * Whether the check holds on the screen the model was looking at, judged the way the
     * generated test will judge it.
     *
     * Without this a check was recorded on the model's word. A TEXT_EQUALS for "₹500" on an
     * element reading "₹400" became an assertion that fails the first time the test runs, and
     * the run that produced it still reported DONE. Comparing against the element's own text,
     * exactly and case-sensitively, matches the generated getText() assertion; words that are
     * only the element's content-description would pass here and fail in CI, so they are
     * refused with the check that would work instead.
     */
    private static Optional<String> mismatch(RunnerDecision decision, ScreenElement element) {
        String id = "#" + element.id();
        String text = element.text() == null ? "" : element.text();
        String expected = decision.expected() == null ? "" : decision.expected();
        String desc = element.contentDesc() == null ? "" : element.contentDesc();
        return switch (decision.assertKind()) {
            case VISIBLE -> Optional.empty();
            case ENABLED -> element.enabled() ? Optional.empty()
                    : Optional.of(id + " is disabled, so ENABLED does not hold. If the step expects it "
                    + "enabled and it is not, that is FAIL; if another element is meant, check that one.");
            case TEXT_EQUALS -> text.equals(expected) ? Optional.empty()
                    : Optional.of(textMismatch(id, text, desc, expected, "reads"));
            case TEXT_CONTAINS -> text.contains(expected) ? Optional.empty()
                    : Optional.of(textMismatch(id, text, desc, expected, "does not contain"));
        };
    }

    private static String textMismatch(String id, String text, String desc, String expected, String verb) {
        if (text.isBlank() && desc.contains(expected)) {
            return id + " has no text; \"" + expected + "\" is its content-description, which a text "
                    + "check cannot see when the test runs. ASSERT VISIBLE on it instead.";
        }
        String actual = text.isBlank() ? id + " has no text" : id + " reads \"" + text + "\"";
        return actual + ", so that check does not hold"
                + ("reads".equals(verb) ? " (it must match exactly)" : "")
                + ". If the step expects \"" + expected + "\" and the screen really shows otherwise, "
                + "that is FAIL; if you picked the wrong element, check the one that shows it.";
    }

    private static String expectationOf(RunnerTestCase testCase, Integer step) {
        if (step == null || step < 1 || testCase.expected() == null || step > testCase.expected().size()) return null;
        return testCase.expected().get(step - 1);
    }

    private List<String> shownBy(List<String> required, ScreenDigest digest, Integer nodeId) {
        if (required.isEmpty()) return List.of();
        return elementOf(digest, nodeId)
                .map(e -> ExpectedText.shownBy(required, e.text(), e.contentDesc()))
                .orElse(List.of());
    }

    /**
     * A check tied to a step whose expected result quotes copy, on an element that does not
     * show that copy. Said plainly, with what the element does show, because the likely truth
     * is that the app's copy differs from the PRD — which is a FAIL, not a pass.
     */
    private String quotedTextMissing(RunnerTestCase testCase, RunnerDecision decision, ScreenDigest digest,
                                     List<String> required) {
        String shows = elementOf(digest, decision.nodeId())
                .map(e -> e.text() != null && !e.text().isBlank() ? "reads \"" + e.text() + "\""
                        : e.contentDesc() != null && !e.contentDesc().isBlank()
                        ? "is described as \"" + e.contentDesc() + "\"" : "has no text")
                .orElse("is not on this screen");
        String phrases = String.join("\", \"", required);
        return "Step " + decision.testCaseStep() + " expects \"" + phrases + "\" on screen, and #"
                + decision.nodeId() + " " + shows + ", which is not the same text (case aside). Check the "
                + "element that shows \"" + phrases + "\". If no element shows it, the app's copy differs "
                + "from the test case: that is FAIL, quoting both.";
    }

    /** What to say when DONE comes too early: which expectations, and how to check them. */
    private static String uncheckedFeedback(RunnerTestCase testCase, List<Integer> unchecked) {
        StringBuilder out = new StringBuilder("Not done: ");
        for (int i = 0; i < unchecked.size(); i++) {
            int step = unchecked.get(i);
            if (i > 0) out.append("; ");
            out.append("step ").append(step).append(" expects \"")
                    .append(testCase.expected().get(step - 1)).append("\"");
        }
        return out.append(" and nothing has checked ").append(unchecked.size() == 1 ? "it" : "them")
                .append(". ASSERT each on the element that shows it, with \"testCaseStep\" set — or FAIL ")
                .append("if the screen shows it is not so.").toString();
    }

    /**
     * A name for the checked element, since the schema does not ask the model for one.
     *
     * Falls back to what is on the element, because the name becomes a Java field on the
     * generated Locators class and "element47" helps nobody reading the test later.
     */
    private String labelFor(RunnerDecision decision, ScreenElement element) {
        if (decision.label() != null && !decision.label().isBlank()) return decision.label();
        for (String candidate : new String[]{element.text(), element.contentDesc(), element.resourceId()}) {
            if (candidate != null && !candidate.isBlank()) return candidate + " check";
        }
        return "element " + decision.nodeId() + " check";
    }

    /**
     * A step whose element cannot be found again is recorded, but the model is told.
     *
     * Not an abort: on a Compose screen plenty of elements are only reachable by an index, and
     * a human recording would hit the same thing and carry on. But a run that quietly
     * accumulates unfindable elements generates a test that passes without doing anything,
     * and the model is the one that can choose a different element while the screen is still up.
     */
    private Optional<String> warnIfUnfindable(RecordedStep step) {
        if (step.getCandidateLocators() == null || step.getCandidateLocators().isEmpty()) {
            return Optional.of("That element exposes nothing to find it by again. If anything else "
                    + "on screen does the same job, prefer it.");
        }
        var best = step.getCandidateLocators().get(0);
        if (best.isAmbiguous()) {
            return Optional.of("The best locator for that element matches " + best.getMatchCount()
                    + " elements, so a generated test could click the wrong one. Prefer an element "
                    + "with its own id if there is one.");
        }
        return Optional.empty();
    }

    /**
     * Records RETURN_TO_HOME: back presses until HomeScreenLocators.profileIcon shows, which
     * is a no-op when it already does. The generated test calls the same helper, and a flow
     * ending on it gets the repo's "back on the home screen" assertion.
     *
     * @return why the home feed was not reached, or null when it was
     */
    private String recordReturnToHome() {
        Optional<ReusableMethod> method = parser.catalogMethod(ReusableMethod.Kind.RETURN_TO_HOME);
        if (method.isEmpty()) return "the RETURN_TO_HOME helper is not in the catalog.";
        try {
            if (appium.isInWebView()) appium.switchToNative();
        } catch (RuntimeException e) {
            log.debug("Could not leave the WebView before going home: {}", e.getMessage());
        }
        try {
            recorder.recordUtility(method.get(), new UtilityArgs());
            return null;
        } catch (RuntimeException e) {
            return "the home feed could not be reached: " + e.getMessage();
        }
    }

    /**
     * Sets the payment mock and records it as the case's first step, so the generated test calls
     * ActionUtils.changePaymentStatus exactly as the repo's own payment tests do.
     *
     * @return why it could not be set, or null when it was
     */
    private String setPaymentMock(RunnerTestCase.PaymentMock mock) {
        Optional<ReusableMethod> method = parser.catalogMethod(ReusableMethod.Kind.CHANGE_PAYMENT_STATUS);
        if (method.isEmpty()) {
            return "The case needs the payment mock, and changePaymentStatus is not in the catalog.";
        }
        UtilityArgs args = new UtilityArgs();
        args.getScalars().add(new UtilityArgs.ScalarArg("autoPayStatus", mock.autoPay()));
        args.getScalars().add(new UtilityArgs.ScalarArg("manualPayStatus", mock.manualPay()));
        try {
            recorder.recordUtility(method.get(), args);
            return null;
        } catch (RuntimeException e) {
            return "Could not set the payment mock, so the case was not run: " + e.getMessage();
        }
    }

    private String systemPrompt() {
        return """
                You are driving a real Android phone to carry out a written test case, one action
                at a time. You see the screen as a screenshot and as a list of its elements.

                What you are producing is a recording that will become an automated test, so
                prefer elements with stable ids, and stop rather than guess.

                """ + DecisionParser.SCHEMA_INSTRUCTIONS + "\n" + parser.utilityInstructions();
    }

    private String turnPrompt(RunnerTestCase testCase, java.util.Set<Integer> checked, List<Turn> turns,
                              ScreenDigest digest, String screenNote, boolean inWebView) {
        StringBuilder prompt = new StringBuilder();
        // Which expectations are already checked rides on the case itself, so the model does
        // not have to work it out from the turn log — it keeps no memory between calls.
        prompt.append(testCase.asPromptText(checked)).append("\n");

        if (turns.isEmpty()) {
            prompt.append("Nothing has been done yet. This is the first action.\n\n");
        } else {
            prompt.append("Done so far:\n");
            for (int i = 0; i < turns.size(); i++) {
                Turn turn = turns.get(i);
                // Sent on every turn, so only the latest are told in full.
                boolean recent = i >= turns.size() - RECENT_TURNS;
                prompt.append("- ").append(turn.action());
                if (turn.reasoning() != null && !turn.reasoning().isBlank()) {
                    prompt.append(" (").append(recent ? turn.reasoning() : cut(turn.reasoning(), 100)).append(")");
                }
                if (turn.note() != null) prompt.append(" [").append(recent ? turn.note() : cut(turn.note(), 160)).append("]");
                prompt.append("\n");
            }
            prompt.append("\n");
        }

        if (screenNote != null) {
            prompt.append(screenNote).append("\n\n");
        }

        if (inWebView) {
            prompt.append("You are inside the app's WebView: the elements below are the web page's own. ")
                    .append("Tap, type, scroll and check work as usual. When the web part of the case is ")
                    .append("done, UTILITY SWITCH_TO_NATIVE returns to the app.\n\n");
        }
        prompt.append(digest.asPromptText());
        return prompt.toString();
    }

    private static String cut(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    private Optional<ScreenElement> elementOf(ScreenDigest digest, Integer nodeId) {
        if (nodeId == null) return Optional.empty();
        return digest.elements().stream().filter(e -> e.id() == nodeId).findFirst();
    }

    /**
     * Keeps the turn and tells whoever is watching.
     *
     * Published as it happens rather than with the final report, because a run takes minutes
     * and the whole value of watching one is being able to press stop at turn 3 instead of
     * reading a wrong flow at turn 30.
     */
    private void record(List<Turn> turns, Turn turn, java.util.function.Consumer<Turn> onTurn) {
        turns.add(turn);
        try {
            onTurn.accept(turn);
        } catch (Exception e) {
            // A watcher that throws must not take the run down with it.
            log.debug("Turn listener threw: {}", e.getMessage());
        }
    }

    private RunReport report(Outcome outcome, String reason, List<Turn> turns, int recorded) {
        recorded += leaveWebView(outcome);
        List<String> soft = softFailures == null ? List.of() : List.copyOf(softFailures);
        if (!soft.isEmpty() && outcome == Outcome.DONE) {
            reason += " Copy differs from the test case: " + String.join("; ", soft) + ".";
        }
        log.info("Autonomous run ended: {} — {} ({} step(s) recorded, {} soft failure(s))", outcome, reason,
                recorded, soft.size());
        return new RunReport(outcome, reason, List.copyOf(turns), recorded, soft);
    }

    /** Copy differences found in the run under way; reset at the start of each run. */
    private List<String> softFailures;

    /** Extra reads of the screen before the model is asked about something that should be on it. */
    static final int EXTRA_LOOKS = 4;
    /** Turns retold to the model word for word; earlier ones are shortened. */
    static final int RECENT_TURNS = 4;

    /** Searches per run: enough for a case that fails on a later screen, bounded for one that will not stop. */
    static final int MAX_SEARCHES = 3;
    /** Swipes each way: past this a list is longer than any screen a test case means. */
    static final int MAX_SEARCH_SCROLLS = 6;

    /**
     * Scrolls to the bottom of the screen and back to the top, and says what was further down.
     *
     * Not recorded: it is the runner looking, not a step of the test. The model hears what is
     * below, and if what it needs is there it scrolls to it as a step of its own.
     */
    private String searchTheScreen(ScreenDigest start, boolean web, RunnerTestCase testCase, Integer step,
                                   Settings settings) {
        java.util.Set<String> seen = new java.util.LinkedHashSet<>(labels(start));
        List<String> below = new ArrayList<>();
        int down = scrollUntilStill(true, web, settings, seen, below);
        int up = scrollUntilStill(false, web, settings, null, null);

        StringBuilder out = new StringBuilder("Before a FAIL or STUCK the whole screen is searched: scrolled down ")
                .append(down).append(down == 1 ? " time" : " times").append(" and back up ").append(up)
                .append(" to the top, so the screen is as it was. ");
        if (below.isEmpty()) {
            out.append("Nothing new was further down. ");
        } else {
            out.append("Further down: ").append(below.stream().limit(40).map(l -> "\"" + l + "\"")
                    .collect(java.util.stream.Collectors.joining(", "))).append(". ");
            List<String> wanted = step == null ? List.of() : ExpectedText.required(expectationOf(testCase, step));
            List<String> there = wanted.stream().filter(w -> below.stream().anyMatch(b -> ExpectedText.shows(b, w)
                    || ExpectedText.similar(b, w))).toList();
            if (!there.isEmpty()) {
                out.append("What step ").append(step).append(" expects (\"").append(String.join("\", \"", there))
                        .append("\") is down there. ");
            }
        }
        return out.append("If what the step needs is further down, SCROLL DOWN to it and carry on. If it is "
                + "truly not on this screen, answer FAIL (or STUCK) again.").toString();
    }

    /** Swipes one way until the screen stops changing; collects labels not seen before into {@code into}. */
    private int scrollUntilStill(boolean down, boolean web, Settings settings, java.util.Set<String> seen,
                                 List<String> into) {
        String before = readScreen();
        int swipes = 0;
        for (; swipes < MAX_SEARCH_SCROLLS; swipes++) {
            try {
                if (web) appium.scrollWebPage(down);
                else if (down) appium.scrollDown();
                else appium.scrollUp();
                Thread.sleep(Math.min(800, settings.getSettleTimeoutMs()));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (RuntimeException e) {
                log.debug("Scroll while searching failed: {}", e.getMessage());
                break;
            }
            String now = readScreen();
            if (now == null || now.equals(before)) break;
            before = now;
            if (into != null) {
                WebScreen webNow = webScreenOf(now);
                ScreenDigest digest = webNow != null ? webNow.digest() : digests.digest(trees.build(now, null, null));
                for (String label : labels(digest)) if (seen.add(label)) into.add(label);
            }
        }
        return swipes;
    }

    private static List<String> labels(ScreenDigest digest) {
        List<String> out = new ArrayList<>();
        for (ScreenElement e : digest.elements()) {
            String l = e.text() != null && !e.text().isBlank() ? e.text() : e.contentDesc();
            if (l != null && !l.isBlank()) out.add(l.strip());
        }
        return out;
    }

    /**
     * Why a FAIL on this step is only about wording: an element on screen shows every phrase
     * the step's expected result quotes, in other words. Empty when it is more than that.
     */
    private Optional<String> onlyACopyDifference(RunnerTestCase testCase, int step, ScreenDigest digest) {
        List<String> required = ExpectedText.required(expectationOf(testCase, step));
        if (required.isEmpty()) return Optional.empty();
        for (ScreenElement e : digest.elements()) {
            if (e.centre() == null) continue;
            String shows = e.text() != null && !e.text().isBlank() ? e.text() : e.contentDesc();
            if (shows == null || shows.isBlank()) continue;
            if (required.stream().allMatch(p -> ExpectedText.shows(shows, p) || ExpectedText.similar(shows, p))) {
                return Optional.of("Not a FAIL: step " + step + " differs only in copy — #" + e.id() + " shows \""
                        + shows + "\" where the test case says \"" + String.join("\", \"", required) + "\". ASSERT VISIBLE "
                        + "on #" + e.id() + " with \"testCaseStep\": " + step + "; it is recorded as a soft failure "
                        + "and the case carries on.");
            }
        }
        return Optional.empty();
    }

    /**
     * A TEXT_EQUALS or TEXT_CONTAINS that fails only because the copy differs, rewritten to check
     * the element's actual text; the decision unchanged when it holds or the difference is real.
     */
    private RunnerDecision softenTextCheck(RunnerDecision d, ScreenDigest digest) {
        if (d.action() != RunnerDecision.Action.ASSERT || d.expected() == null || d.expected().isBlank()) return d;
        if (d.assertKind() != RunnerDecision.AssertKind.TEXT_EQUALS
                && d.assertKind() != RunnerDecision.AssertKind.TEXT_CONTAINS) return d;
        Optional<ScreenElement> element = elementOf(digest, d.nodeId());
        if (element.isEmpty() || element.get().text() == null || element.get().text().isBlank()) return d;
        String text = element.get().text();
        boolean holds = d.assertKind() == RunnerDecision.AssertKind.TEXT_EQUALS
                ? text.equals(d.expected()) : text.contains(d.expected());
        if (holds || !ExpectedText.similar(text, d.expected())) return d;
        return new RunnerDecision(d.action(), d.reasoning(), d.nodeId(), d.label(), d.value(), d.direction(),
                RunnerDecision.AssertKind.TEXT_EQUALS, text, d.testCaseStep(), d.confidence(), d.utility());
    }

    /** "Step 1: expected "Instant Save", the screen shows "INSTANT SAVING"" — or null when not merely a copy difference. */
    private String copyDifference(RunnerDecision decision, ScreenDigest digest, List<String> required) {
        return elementOf(digest, decision.nodeId())
                .map(e -> e.text() != null && !e.text().isBlank() ? e.text() : e.contentDesc())
                .filter(actual -> required.stream().allMatch(phrase -> ExpectedText.similar(actual, phrase)))
                .map(actual -> "step " + decision.testCaseStep() + ": expected \"" + String.join("\", \"", required)
                        + "\", the screen shows \"" + actual + "\"")
                .orElse(null);
    }

    /**
     * What the screen holds right now: the native page source, or — inside the app's WebView —
     * the page's own description of its visible elements. Either way a string, so waiting,
     * settling and "did anything change" work the same in both.
     *
     * A WebView that cannot be read (the page navigated away, chromedriver went) drops the
     * driver back to native rather than ending the run: the model then sees the app again,
     * and the prompt says which context it is in.
     */
    private String readScreen() {
        if (appium.isInWebView()) {
            try {
                return WEB_PREFIX + appium.webSnapshot();
            } catch (Exception e) {
                log.warn("Could not read the WebView, returning to native: {}", e.getMessage());
                try {
                    appium.switchToNative();
                } catch (Exception ignored) {
                    // Reading native below will say whether the session is still usable.
                }
            }
        }
        return appium.capturePageSource();
    }

    /** Marks a reading as a web snapshot, so it can never be mistaken for, or hash equal to, native XML. */
    private static final String WEB_PREFIX = "webview:";

    private static WebScreen webScreenOf(String reading) {
        if (reading == null || !reading.startsWith(WEB_PREFIX)) return null;
        try {
            return WebScreen.parse(reading.substring(WEB_PREFIX.length()));
        } catch (IllegalArgumentException e) {
            return WebScreen.parse("[]");
        }
    }

    private ScreenDigest digestOf(String reading) {
        WebScreen web = webScreenOf(reading);
        return web != null ? web.digest() : digests.digest(trees.build(reading, null, null));
    }

    /**
     * Never ends a run inside the WebView. The next case, home recovery and the person at the
     * phone all expect the native app, and restarting it from the WebView context fails.
     *
     * A finished case also records the switch, so the generated test leaves the driver where
     * it found it — the repo's silverPage does the same in a finally. A case that stopped
     * early switches without recording: its flow ends where it went wrong.
     *
     * @return 1 if a step was recorded
     */
    private int leaveWebView(Outcome outcome) {
        if (!appium.isInWebView()) return 0;
        try {
            if (outcome == Outcome.DONE) {
                Optional<ReusableMethod> back = parser.autopilotMethod(ReusableMethod.Kind.SWITCH_TO_NATIVE);
                if (back.isPresent()) {
                    recorder.recordUtility(back.get(), new UtilityArgs());
                    return 1;
                }
            }
            appium.switchToNative();
        } catch (Exception e) {
            log.warn("Could not leave the WebView at the end of the run: {}", e.getMessage());
        }
        return 0;
    }

    /**
     * The screen after an action, read once the device has responded to it.
     *
     * Waits for the page to move away from {@code before}, then for it to stop moving — two
     * reads in a row that match — so the model is handed the screen the action led to rather
     * than a frame of the transition. Gives up at the settle timeout and returns whatever is
     * there; whether "unchanged" means stuck is the caller's judgment, not this method's.
     *
     * Digits ticking on an otherwise still screen (a live price, a video's clock) count as still;
     * waiting for them cost the full timeout on every turn. An auto-advancing carousel still does.
     *
     * @param expectChange false for a helper that proves its own result. Scrolling to something
     *                     already on screen moves nothing, and waiting out the full timeout for a
     *                     change that was never coming would cost five seconds for a success.
     */
    private String awaitResponse(String before, Settings settings, boolean expectChange) {
        long deadline = System.currentTimeMillis() + settings.getSettleTimeoutMs();
        String source = readScreen();
        while (expectChange && hashOf(source).equals(before) && System.currentTimeMillis() < deadline) {
            if (!pause(settings)) return source;
            source = readScreen();
        }
        if (expectChange && hashOf(source).equals(before)) return source;

        String settledOn = withoutDigits(source);
        while (System.currentTimeMillis() < deadline) {
            if (!pause(settings)) return source;
            String next = readScreen();
            if (withoutDigits(next).equals(settledOn)) return next;
            source = next;
            settledOn = withoutDigits(next);
        }
        return source;
    }

    /** Re-reads a blank screen until something readable appears, or the settle timeout passes. */
    private String awaitContent(String pageSource, Settings settings) {
        long deadline = System.currentTimeMillis() + settings.getSettleTimeoutMs();
        String source = pageSource;
        while (System.currentTimeMillis() < deadline) {
            if (!pause(settings)) break;
            source = readScreen();
            if (!digestOf(source).elements().isEmpty()) break;
        }
        return source;
    }

    /** @return false if interrupted, so a wait never swallows a stop. */
    private static boolean pause(Settings settings) {
        try {
            Thread.sleep(Math.max(1, settings.getSettlePollMs()));
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * What counts as "the same action" for the loop check.
     *
     * Direction is part of a scroll's identity — down, down, up is reading a list, not
     * repeating — and two different checks on one element are two checks.
     */
    private static String fingerprintOf(RunnerDecision decision) {
        return switch (decision.action()) {
            case SCROLL -> "SCROLL:" + decision.direction();
            case BACK -> "BACK";
            case ASSERT -> "ASSERT:" + decision.nodeId() + ":" + decision.assertKind();
            case UTILITY -> "UTILITY:" + decision.utility().method().getKind()
                    + decision.utility().onScreen() + decision.utility().offScreen();
            default -> decision.action() + ":" + decision.nodeId();
        };
    }

    /** An action as a person would say it, for a stop reason. */
    private static String describe(RunnerDecision decision) {
        if (decision.action() == RunnerDecision.Action.UTILITY) return actionName(decision);
        if (decision.action() == RunnerDecision.Action.SCROLL && decision.direction() != null) {
            return "scroll " + decision.direction().name().toLowerCase(Locale.ROOT);
        }
        String what = decision.action().name().toLowerCase(Locale.ROOT);
        return decision.label() == null || decision.label().isBlank()
                ? what : what + " \"" + decision.label() + "\"";
    }

    private static String endOfListNote(RunnerDecision.Direction direction) {
        boolean down = direction == RunnerDecision.Direction.DOWN;
        return "Note: that scroll " + (down ? "down" : "up") + " moved nothing — you are at the "
                + (down ? "bottom" : "top") + " of what scrolls here. What you are looking for is not further "
                + (down ? "down" : "up") + ". Use what is on screen, scroll the other way, or say STUCK "
                + "if it is not here.";
    }

    private static String seconds(Settings settings) {
        long ms = settings.getSettleTimeoutMs();
        if (ms < 1000) return ms + "ms";
        return ms % 1000 == 0 ? (ms / 1000) + "s" : String.format(Locale.ROOT, "%.1fs", ms / 1000.0);
    }

    /** Cheap identity for a screen: if this is unchanged, the device did not move. */
    private String hashOf(String pageSource) {
        return pageSource == null ? "" : Integer.toHexString(pageSource.hashCode()) + ":" + pageSource.length();
    }

    private static final java.util.regex.Pattern WORDS_ON_SCREEN = java.util.regex.Pattern.compile("(?:text|content-desc)=\"[^\"]*\"");

    /** The screen with the digits taken out of its words. Positions keep theirs: a moving sheet is not still. */
    private static String withoutDigits(String pageSource) {
        return pageSource == null ? "" : WORDS_ON_SCREEN.matcher(pageSource)
                .replaceAll(m -> java.util.regex.Matcher.quoteReplacement(m.group().replaceAll("\\d+", "0")));
    }

    private String foregroundWarningSafely() {
        try {
            return appium.foregroundPackageWarning();
        } catch (Exception e) {
            return null;
        }
    }

    private String screenshotSafely() {
        try {
            return appium.captureScreenshotBase64();
        } catch (Exception e) {
            log.debug("Screenshot failed this turn: {}", e.getMessage());
            return null;
        }
    }
}
