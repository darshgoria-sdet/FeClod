package com.jar.flowcapture.library;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jar.flowcapture.capture.RecordedStep;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Named runs of steps that can be dropped into any flow.
 *
 * This is the answer to the thing copy-paste only half solves. Logging in, walking from home
 * to the rewards tab, returning to the home screen and proving it — these are in every flow
 * anybody records, and today each recording gets its own copy. Four copies means four places
 * to fix when the screen changes, and in practice three of them are never fixed; that is
 * exactly how Daily/Weekly/Monthly ended up with near-identical logic that has since drifted.
 *
 * A fragment is stored as ordinary recorded steps, locators and all, so inserting one is the
 * same as having recorded it: it replays, it generates and it can be edited afterwards like
 * anything else. Deliberately a copy rather than a live reference — a shared reference would
 * mean editing one flow silently changed another, which is a worse surprise than a stale copy
 * you can see.
 */
@Slf4j
@Service
public class FragmentLibraryService {

    private final Path fragmentsDir;
    private final ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();

    public FragmentLibraryService() {
        this(Paths.get(System.getProperty("user.home"), ".flow-capture-studio", "fragments"));
    }

    /** Directory injected so a test can exercise this without writing into a real home directory. */
    FragmentLibraryService(Path fragmentsDir) {
        this.fragmentsDir = fragmentsDir;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Fragment {
        private String id = UUID.randomUUID().toString();
        private String name;
        private String note;
        private Instant savedAt = Instant.now();
        /** The flow this was taken from, so a fragment that turns out to be wrong can be traced. */
        private String fromFlow;
        private List<RecordedStep> steps = new ArrayList<>();

        public int stepCount() {
            return steps == null ? 0 : steps.size();
        }
    }

    public Fragment save(String name, String note, String fromFlow, List<RecordedStep> steps) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Name the fragment — e.g. \"log in\" or \"go to rewards\"");
        }
        if (steps == null || steps.isEmpty()) {
            throw new IllegalArgumentException("Select the steps the fragment should contain");
        }
        Fragment fragment = new Fragment();
        fragment.setName(name.trim());
        fragment.setNote(note == null || note.isBlank() ? null : note.trim());
        fragment.setFromFlow(fromFlow);
        fragment.setSteps(steps);
        try {
            Files.createDirectories(fragmentsDir);
            objectMapper.writerWithDefaultPrettyPrinter()
                    .writeValue(fragmentsDir.resolve(fragment.getId() + ".json").toFile(), fragment);
            log.info("Saved fragment '{}' with {} step(s)", fragment.getName(), fragment.stepCount());
        } catch (Exception e) {
            throw new IllegalStateException("Could not save that fragment: " + e.getMessage(), e);
        }
        return fragment;
    }

    /** Newest first — the one just saved is the one most likely wanted next. */
    public List<Fragment> all() {
        if (!Files.isDirectory(fragmentsDir)) return List.of();
        List<Fragment> fragments = new ArrayList<>();
        try (var files = Files.list(fragmentsDir)) {
            files.filter(path -> path.toString().endsWith(".json")).forEach(path -> {
                try {
                    fragments.add(objectMapper.readValue(path.toFile(), Fragment.class));
                } catch (Exception e) {
                    // One unreadable file must not hide the rest of the library.
                    log.warn("Skipping unreadable fragment {} ({})", path.getFileName(), e.getMessage());
                }
            });
        } catch (Exception e) {
            log.warn("Could not list fragments ({})", e.getMessage());
        }
        fragments.sort(Comparator.comparing(Fragment::getSavedAt).reversed());
        return fragments;
    }

    public Optional<Fragment> byId(String id) {
        return all().stream().filter(f -> f.getId().equals(id)).findFirst();
    }

    public void delete(String id) {
        try {
            Files.deleteIfExists(fragmentsDir.resolve(id + ".json"));
        } catch (Exception e) {
            throw new IllegalStateException("Could not delete that fragment: " + e.getMessage(), e);
        }
    }
}
