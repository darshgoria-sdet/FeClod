package com.jar.flowcapture.plan;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Plans on disk, one JSON file each, next to the flow library.
 *
 * Only the plan: the PRD and the Figma renders are read once to draft it and not kept. The
 * plan names where they came from, which is what someone checking it needs.
 */
@Slf4j
@Service
public class TestPlanStore {

    private static final Pattern SAFE_ID = Pattern.compile("[a-z0-9-]{1,64}");

    private final Path dir;
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    public TestPlanStore() {
        this(Paths.get(System.getProperty("user.home"), ".flow-capture-studio", "plans"));
    }

    TestPlanStore(Path dir) {
        this.dir = dir;
    }

    public synchronized void save(TestPlan plan) {
        try {
            Files.createDirectories(dir);
            Path target = fileFor(plan.getId());
            Path temp = target.resolveSibling(target.getFileName() + ".tmp");
            Files.writeString(temp, json.writerWithDefaultPrettyPrinter().writeValueAsString(plan));
            // Written whole, then moved: a plan is edited while it is being drafted and run, and
            // a half-written file would lose every case in it.
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not save test plan " + plan.getId(), e);
        }
    }

    public synchronized Optional<TestPlan> find(String id) {
        if (id == null || !SAFE_ID.matcher(id).matches()) return Optional.empty();
        Path file = fileFor(id);
        if (!Files.isRegularFile(file)) return Optional.empty();
        try {
            return Optional.of(json.readValue(file.toFile(), TestPlan.class));
        } catch (IOException e) {
            log.warn("Unreadable test plan {}: {}", file, e.getMessage());
            return Optional.empty();
        }
    }

    /** Newest first. */
    public synchronized List<TestPlan> all() {
        if (!Files.isDirectory(dir)) return List.of();
        List<TestPlan> plans = new ArrayList<>();
        try (Stream<Path> files = Files.list(dir)) {
            files.filter(f -> f.getFileName().toString().endsWith(".json"))
                    .forEach(f -> find(f.getFileName().toString().replaceFirst("\\.json$", "")).ifPresent(plans::add));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        plans.sort(Comparator.comparing((TestPlan p) -> p.getCreatedAt() == null ? "" : p.getCreatedAt()).reversed());
        return plans;
    }

    public synchronized boolean delete(String id) {
        if (id == null || !SAFE_ID.matcher(id).matches()) return false;
        try {
            return Files.deleteIfExists(fileFor(id));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private Path fileFor(String id) {
        if (!SAFE_ID.matcher(id).matches()) throw new IllegalArgumentException("Not a plan id: " + id);
        return dir.resolve(id + ".json");
    }
}
