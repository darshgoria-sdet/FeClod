package com.jar.flowcapture.capture;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;

import java.util.List;
import java.util.UUID;

/**
 * One captured user action during exploration: a tap, a text entry, or an explicit
 * scroll (QA presses "I scrolled" rather than us inferring gestures from screenshots —
 * explicit beats inferred for v1 reliability).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@Data
public class RecordedStep {

    public enum ActionType {
        TAP, INPUT, SCROLL_DOWN, SCROLL_UP, SCREEN_BOUNDARY, UTILITY_CALL,
        /**
         * Look, do not touch: an element checked without being acted on.
         *
         * A UI test almost always verifies something other than the thing it just pressed —
         * you tap a tab and check that a title appeared. Before this existed, such a check
         * had nowhere to live but the previous step, so it was generated against the
         * previous step's element and asserted the wrong thing.
         */
        CHECK
    }

    /**
     * Stable identity for this step, assigned once and never reused.
     *
     * Everything that edits a flow — moving, copying, deleting, wrapping, grouping into a
     * method — used to address steps by their position in the list. Position is the one
     * property of a step that changes every time anybody edits anything, and a tree-shaped
     * step list has no single position to read off the DOM at all. TryBlock already learned
     * this lesson ("indexes move the moment a step is inserted or deleted"); this applies the
     * same answer to the steps themselves.
     *
     * Flows recorded before this field existed deserialize with a fresh id, which is correct:
     * the id only has to be unique within the flow it is loaded into.
     */
    private String id = UUID.randomUUID().toString();

    private ActionType actionType;

    /** Human label, e.g. "tap ABC button" — QA types this once per step, drives generated method/variable naming. */
    private String actionLabel;

    /** Candidate locators for the tapped/typed element, ranked best-first by LocatorRanker. */
    private List<CandidateLocator> candidateLocators;

    /** Chosen candidate's Java field name, e.g. "abcButton" — derived from actionLabel. */
    private String elementFieldName;

    /** Only set for ActionType.INPUT. */
    private String inputValue;

    /** Only set for ActionType.SCREEN_BOUNDARY — QA-given name for the screen entered, e.g. "InstantSaveNewScreen". */
    private String screenName;

    /** Set when MethodCatalogService finds an existing reusable method matching this step (e.g. a scroll helper). */
    private String matchedExistingMethod;

    /**
     * Only set for ActionType.UTILITY_CALL — the ReusableMethod.Kind name() of an
     * explicit quick-action the QA engineer invoked directly (Back, close keyboard,
     * open/close app, switch WebView context, etc.), distinct from matchedExistingMethod
     * which records an *accepted suggestion* for an inferred step (e.g. scroll-then-tap).
     * A UTILITY_CALL is never inferred — it's a deliberate dashboard button press.
     */
    private String utilityMethodKind;

    /**
     * UTILITY_CALL only: the resolved arguments for a parameterised method, in MethodParam
     * order. Null for a parameterless quick action like Back, which needs none.
     */
    private UtilityArgs utilityArgs;

    /**
     * TAP/INPUT only: set when this element's locator already exists elsewhere in the target
     * repo and QA chose to reuse it rather than declare it again. When set, the Locators
     * class emits no field for this step and the Page class calls through the existing
     * class instead.
     */
    private ExistingLocatorRef reusedLocator;

    /**
     * Base64 PNG thumbnail captured right after this step executed on the device —
     * lets QA visually confirm what a step actually did when reviewing the log,
     * instead of trusting a text label alone. Null if the screenshot capture failed
     * (never blocks recording — a missing thumbnail is not worth losing the step over).
     */
    private String screenshotThumbnailBase64;

    /**
     * Set after FlowSessionController re-resolves this step's chosen locator against
     * the device's current page-source right before the flow is finished — confirms
     * the generated locator still finds the same element rather than shipping a
     * locator that looked fine when recorded but silently stopped matching.
     */
    private Boolean verifiedBeforeWrite;

    /**
     * The id of the MethodGroup this step belongs to, or null when it belongs to the flow's
     * own top-level method.
     *
     * This is what turns one 40-step recording into redirectToRewards(), spinTheWheel() and
     * claimReward() — named methods somebody else's test can call — instead of a single
     * method nobody can reuse a third of.
     */
    private String methodGroup;

    /**
     * Steps can be muted instead of deleted: kept in the list, skipped by replay and left out
     * of the generated code.
     *
     * Deleting is the destructive way to answer "is this step the problem?", and it loses the
     * locator work that went into the step. Muting answers the same question and is one click
     * to undo.
     */
    private boolean disabled;

    /** QA's own note on this step. Emitted as a comment above it in the generated code. */
    private String note;

    /**
     * The id of the LoopBlock this step repeats inside, or null when it runs once.
     */
    private String loopGroup;

    /**
     * A check made right here, after this step runs.
     *
     * The flow-level assertion can only say "we arrived". It cannot say the balance was right
     * before we navigated away, and a tap that silently did nothing still arrives.
     */
    private StepAssertion assertion;

    /**
     * INPUT only: the name this value is given when the flow is data-driven.
     *
     * Set, the generated method takes it as a parameter and the test feeds it from a
     * @DataProvider, so one recording covers three amounts instead of three recordings
     * differing by one literal.
     */
    private String parameterName;

    /**
     * The id of the TryBlock this step belongs to, or null when it stands on its own.
     *
     * Membership lives on the step rather than as a range on the block so that inserting or
     * deleting a step cannot quietly move the boundaries of a try block onto steps nobody
     * meant to wrap.
     */
    private String tryGroup;

    /**
     * The id of the TryBlock whose CATCH this step belongs to — a backup step, run only when
     * the try failed. A step is in a try or in a catch, never both.
     */
    private String catchGroup;
}
