package com.jar.flowcapture.capture;

import com.jar.flowcapture.appium.AppiumSessionService;
import com.jar.flowcapture.catalog.MethodCatalogService;
import com.jar.flowcapture.catalog.ReusableMethod;
import com.jar.flowcapture.config.FlowCaptureProperties;
import com.jar.flowcapture.execute.UtilityExecutor;
import com.jar.flowcapture.reuse.LocatorIndexService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The one path every utility call is recorded through — the dashboard's quick actions and
 * the autopilot alike. What matters is the order: name, run, and only then append.
 */
class StepRecordingServiceUtilityTest {

    private final MethodCatalogService catalog = new MethodCatalogService();
    private final RecordedFlow flow = new RecordedFlow();
    private final List<String> ran = new ArrayList<>();
    private String executorFailure;
    private Optional<LocatorIndexService.DeclaredLocator> declared = Optional.empty();
    private int refreshes;
    private StepRecordingService service;

    @BeforeEach
    void setUp() {
        flow.setFlowName("Gold Flow");
        AppiumSessionService appium = new AppiumSessionService(new FlowCaptureProperties()) {
            @Override
            public synchronized String captureScreenshotBase64() {
                return "thumb";
            }
        };
        FlowPersistenceService nothingSaved = new FlowPersistenceService() {
            @Override
            public RecordedFlow loadIfPresent() {
                return null;
            }
        };
        FlowSessionService session = new FlowSessionService(nothingSaved, null) {
            @Override
            public RecordedFlow requireCurrentFlow() {
                return flow;
            }

            @Override
            public void persistCurrentState() {
            }
        };
        LocatorIndexService index = new LocatorIndexService(new FlowCaptureProperties()) {
            @Override
            public Optional<DeclaredLocator> findDeclared(String className, String fieldName) {
                return declared;
            }

            @Override
            public synchronized void refresh() {
                refreshes++;
            }

            @Override
            public Optional<ExistingLocatorRef> findExisting(List<CandidateLocator> candidates, String generating) {
                return Optional.empty();
            }
        };
        UtilityExecutor executor = new UtilityExecutor(appium) {
            @Override
            public void execute(ReusableMethod method, UtilityArgs args) {
                if (executorFailure != null) throw new IllegalArgumentException(executorFailure);
                ran.add(method.getKind().name());
            }
        };
        service = new StepRecordingService(appium, null, session, index, executor);
    }

    private ReusableMethod method(ReusableMethod.Kind kind) {
        return catalog.byKind(kind.name()).orElseThrow();
    }

    private UtilityArgs described(String words) {
        UtilityArgs args = new UtilityArgs();
        args.getElements().add(new UtilityArgs.ElementTarget("element", null,
                ElementDescription.candidates(ElementDescription.Kind.TEXT, words), null));
        return args;
    }

    @Test
    void aHelperThatRunsIsRecordedOnceWithItsArgumentsNamed() {
        var recorded = service.recordUtility(method(ReusableMethod.Kind.SCROLL_DOWN_UNTIL_VISIBLE), described("Gold SIP"));

        assertEquals(List.of("SCROLL_DOWN_UNTIL_VISIBLE"), ran);
        assertEquals(List.of(recorded.step()), flow.getSteps());
        RecordedStep step = recorded.step();
        assertEquals(RecordedStep.ActionType.UTILITY_CALL, step.getActionType());
        assertEquals("SCROLL_DOWN_UNTIL_VISIBLE", step.getUtilityMethodKind());
        assertEquals("thumb", step.getScreenshotThumbnailBase64());
        assertEquals("element", step.getUtilityArgs().elementsFor("element").get(0).getFieldName(),
                "an unnamed argument is named after its parameter");
    }

    @Test
    void aHelperThatFailsLeavesTheFlowAsItWas() {
        executorFailure = "Not found after 6 downward scrolls";

        var thrown = assertThrows(IllegalArgumentException.class, () ->
                service.recordUtility(method(ReusableMethod.Kind.SCROLL_DOWN_UNTIL_VISIBLE), described("Gold SIP")));

        assertEquals("Not found after 6 downward scrolls", thrown.getMessage());
        assertTrue(flow.getSteps().isEmpty());
    }

    @Test
    void aPresetAnchorMissingFromTheRepoIsLookedForTwiceThenRefusedBeforeAnythingRuns() {
        var thrown = assertThrows(IllegalArgumentException.class, () ->
                service.recordUtility(method(ReusableMethod.Kind.RETURN_TO_HOME), null));

        assertTrue(thrown.getMessage().contains("was not found in the target repo"), thrown.getMessage());
        assertEquals(1, refreshes, "one refresh, for a file that appeared after the flow started");
        assertTrue(ran.isEmpty(), "nothing ran");
        assertTrue(flow.getSteps().isEmpty(), "nothing recorded");
    }

    @Test
    void aPresetAnchorFoundInTheRepoIsReusedRatherThanDeclaredAgain() {
        ExistingLocatorRef ref = new ExistingLocatorRef();
        ref.setLocatorsClassName("HomeScreenLocators");
        ref.setFieldName("profileIcon");
        declared = Optional.of(new LocatorIndexService.DeclaredLocator(ref, List.of(
                new CandidateLocator(CandidateLocator.Strategy.RESOURCE_ID, "com.jar.app:id/profile", null))));

        var recorded = service.recordUtility(method(ReusableMethod.Kind.RETURN_TO_HOME), null);

        UtilityArgs.ElementTarget target = recorded.step().getUtilityArgs().elementsFor("element").get(0);
        assertSame(ref, target.getReusedFrom());
        assertEquals("profileIcon", target.getFieldName());
        assertEquals(List.of("RETURN_TO_HOME"), ran);
    }

    @Test
    void preparingArgumentsForAnInsertedStepRunsNothing() {
        UtilityArgs args = described("Gold SIP");

        service.prepareUtilityArgs(method(ReusableMethod.Kind.SCROLL_DOWN_UNTIL_VISIBLE), args);

        assertTrue(ran.isEmpty());
        assertTrue(flow.getSteps().isEmpty());
        assertEquals("element", args.elementsFor("element").get(0).getFieldName());
    }
}
