package com.jar.flowcapture.library;

import com.jar.flowcapture.capture.RecordedStep;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** The fragment library, which is what stops every flow carrying its own copy of "log in". */
class FragmentLibraryServiceTest {

    @TempDir
    Path tempDir;

    private RecordedStep step(String label) {
        RecordedStep step = new RecordedStep();
        step.setActionType(RecordedStep.ActionType.TAP);
        step.setActionLabel(label);
        return step;
    }

    @Test
    void aSavedFragmentComesBackWithItsSteps() {
        FragmentLibraryService service = new FragmentLibraryService(tempDir);
        var saved = service.save("go to rewards", "from home", "Rewards",
                List.of(step("menu"), step("rewards")));

        assertEquals(2, saved.stepCount());
        var reloaded = new FragmentLibraryService(tempDir).byId(saved.getId()).orElseThrow();
        assertEquals("go to rewards", reloaded.getName());
        assertEquals("from home", reloaded.getNote());
        assertEquals("Rewards", reloaded.getFromFlow());
        assertEquals(List.of("menu", "rewards"),
                reloaded.getSteps().stream().map(RecordedStep::getActionLabel).toList());
    }

    @Test
    void theNewestFragmentIsListedFirst() throws Exception {
        FragmentLibraryService service = new FragmentLibraryService(tempDir);
        service.save("first", null, null, List.of(step("a")));
        Thread.sleep(10);
        service.save("second", null, null, List.of(step("b")));

        assertEquals(List.of("second", "first"),
                service.all().stream().map(FragmentLibraryService.Fragment::getName).toList());
    }

    @Test
    void anUnnamedOrEmptyFragmentIsRefusedWithSomethingToDoAboutIt() {
        FragmentLibraryService service = new FragmentLibraryService(tempDir);
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> service.save(" ", null, null, List.of(step("a")))).getMessage().contains("Name the fragment"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> service.save("empty", null, null, List.of())).getMessage().contains("Select the steps"));
    }

    @Test
    void oneUnreadableFileDoesNotHideTheRestOfTheLibrary() throws Exception {
        FragmentLibraryService service = new FragmentLibraryService(tempDir);
        service.save("good one", null, null, List.of(step("a")));
        java.nio.file.Files.writeString(tempDir.resolve("broken.json"), "{not json");

        assertEquals(List.of("good one"),
                service.all().stream().map(FragmentLibraryService.Fragment::getName).toList());
    }

    @Test
    void aForgottenFragmentIsGone() {
        FragmentLibraryService service = new FragmentLibraryService(tempDir);
        var saved = service.save("temporary", null, null, List.of(step("a")));
        service.delete(saved.getId());
        assertTrue(service.all().isEmpty());
    }
}
