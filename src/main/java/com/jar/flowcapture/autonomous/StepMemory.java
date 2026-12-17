package com.jar.flowcapture.autonomous;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jar.flowcapture.autonomous.ScreenDigestService.ScreenDigest;
import com.jar.flowcapture.autonomous.ScreenDigestService.ScreenElement;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONObject;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * How each written step was carried out the last time it worked, so it need not be worked out
 * by the model again.
 *
 * "Tap Profile on the home screen" opens nearly every case of a plan, and each time a
 * screenshot was sent to a model to find the same icon. Here the step's own words lead to the
 * element that was tapped, by its id, text and description.
 *
 * Nothing is learned from a guess: a step is kept only once a later check on the screen held
 * ({@link CaseGuide} decides that). And a remembered element is used only when exactly one
 * element on the screen is that element. Anything else goes to the model, as before.
 */
@Slf4j
@Service
public class StepMemory {

    /** Ways one step may be carried out: the same words can mean different screens. */
    static final int MAX_WAYS = 5;
    /** Runs that went wrong after a remembered step, before it is forgotten. */
    static final int MAX_FAILURES = 2;

    /** What makes an element itself. Never its position, which moves. */
    public record Target(String resourceId, String text, String contentDesc, String className) {

        static Target of(ScreenElement e) {
            return new Target(e.resourceId(), e.text(), e.contentDesc(), e.className());
        }

        private boolean named() {
            return !blank(resourceId) || !blank(text) || !blank(contentDesc);
        }

        private boolean is(ScreenElement e) {
            return same(resourceId, e.resourceId()) && same(text, e.text()) && same(contentDesc, e.contentDesc())
                    && same(className, e.className());
        }

        private static boolean same(String a, String b) {
            return (a == null ? "" : a).equals(b == null ? "" : b);
        }

        private static boolean blank(String s) {
            return s == null || s.isBlank();
        }
    }

    /** One action of a step. Only what the action uses is set. */
    public record Move(String action, Target target, String label, String value, String direction,
                       String method, Map<String, Target> onScreen, Map<String, String> offScreen) {

        /** Null when an element in it could not be told apart from others next time. */
        static Move of(RunnerDecision d, ScreenDigest digest) {
            Target target = null;
            if (d.nodeId() != null) {
                target = targetOf(d.nodeId(), digest);
                if (target == null) return null;
            }
            String method = null;
            Map<String, Target> onScreen = new LinkedHashMap<>();
            Map<String, String> offScreen = new LinkedHashMap<>();
            if (d.utility() != null) {
                method = d.utility().method().getKind().name();
                for (var arg : d.utility().onScreen().entrySet()) {
                    Target t = targetOf(arg.getValue(), digest);
                    if (t == null) return null;
                    onScreen.put(arg.getKey(), t);
                }
                offScreen.putAll(d.utility().offScreen());
            }
            return new Move(d.action().name(), target, d.label(), d.value(),
                    d.direction() == null ? null : d.direction().name(), method, onScreen, offScreen);
        }

        private static Target targetOf(int id, ScreenDigest digest) {
            ScreenElement chosen = digest.elements().stream().filter(e -> e.id() == id).findFirst().orElse(null);
            if (chosen == null) return null;
            Target own = Target.of(chosen);
            if (own.named() && idOf(own, digest) != null) return own;
            // Many Compose buttons carry nothing themselves, only words inside them. A tap on
            // those words is a tap on the button. Past a few labels it is a card, not a button.
            List<Target> inside = digest.elements().stream().filter(e -> e.id() != id && within(e, chosen)).map(Target::of)
                    .filter(t -> !Target.blank(t.text()) || !Target.blank(t.contentDesc())).toList();
            return inside.size() > MAX_LABELS ? null
                    : inside.stream().filter(t -> idOf(t, digest) != null).findFirst().orElse(null);
        }

        private static final int MAX_LABELS = 3;

        private static boolean within(ScreenElement e, ScreenElement box) {
            int[] in = e.rect(), out = box.rect();
            return in != null && out != null && in[0] >= out[0] && in[1] >= out[1] && in[2] <= out[2] && in[3] <= out[3];
        }

        boolean isScroll() {
            return "SCROLL".equals(action);
        }

        /** The action as a model would answer it for this screen, or null when its element is not here. */
        JSONObject reply(ScreenDigest digest) {
            JSONObject out = new JSONObject().put("action", action).put("confidence", "HIGH");
            if (target != null) {
                Integer id = idOf(target, digest);
                if (id == null) return null;
                out.put("nodeId", id).put("label", label);
            }
            if (value != null) out.put("value", value);
            if (direction != null) out.put("direction", direction);
            if (method != null) {
                JSONObject args = new JSONObject();
                for (var arg : onScreen.entrySet()) {
                    Integer id = idOf(arg.getValue(), digest);
                    if (id == null) return null;
                    args.put(arg.getKey(), id);
                }
                offScreen.forEach(args::put);
                out.put("method", method).put("args", args);
            }
            return out;
        }
    }

    /** The one enabled element this is, or null when there is none or more than one. */
    private static Integer idOf(Target target, ScreenDigest digest) {
        List<ScreenElement> hits = digest.elements().stream()
                .filter(e -> e.centre() != null && e.enabled() && target.is(e)).toList();
        return hits.size() == 1 ? hits.get(0).id() : null;
    }

    /** One way a step was carried out. */
    @Data
    @NoArgsConstructor
    public static class Way {
        private List<Move> moves = new ArrayList<>();
        private int worked;
        private int failed;
    }

    private final Path file;
    private final ObjectMapper json = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    private final Map<String, List<Way>> steps = new LinkedHashMap<>();

    public StepMemory() {
        this(Paths.get(System.getProperty("user.home"), ".flow-capture-studio", "step-memory.json"));
    }

    /** @param file where it is kept, or null to keep it only while this object lives */
    StepMemory(Path file) {
        this.file = file;
        if (file == null || !Files.isRegularFile(file)) return;
        try {
            steps.putAll(json.readValue(file.toFile(), new TypeReference<Map<String, List<Way>>>() {}));
        } catch (IOException e) {
            log.warn("Could not read what was learned about steps, starting afresh: {}", e.getMessage());
        }
    }

    /**
     * The way to carry out this step from this screen, or null when none is known or it is not
     * clear which. A way whose element is on screen comes before one that starts by scrolling.
     */
    synchronized Way recall(String step, ScreenDigest digest) {
        List<Way> ways = steps.getOrDefault(key(step), List.of());
        List<Way> direct = ways.stream().filter(w -> startsHere(w, digest)).toList();
        if (direct.isEmpty()) {
            List<Way> blind = ways.stream().filter(w -> firstTarget(w) == null || w.getMoves().get(0).isScroll())
                    .filter(w -> w.getMoves().get(0).reply(digest) != null).toList();
            return blind.size() == 1 ? blind.get(0) : null;
        }
        if (direct.stream().map(StepMemory::firstTarget).distinct().count() > 1) return null;
        return direct.stream().max(Comparator.comparingInt(w -> w.getWorked() - w.getFailed())).orElse(null);
    }

    private static Target firstTarget(Way way) {
        return way.getMoves().stream().filter(m -> !m.isScroll()).findFirst().map(Move::target).orElse(null);
    }

    private static boolean startsHere(Way way, ScreenDigest digest) {
        Target first = firstTarget(way);
        return first != null && idOf(first, digest) != null;
    }

    synchronized boolean knows(String step) {
        return steps.containsKey(key(step));
    }

    synchronized void learn(String step, List<Move> moves) {
        if (moves.isEmpty()) return;
        List<Way> ways = steps.computeIfAbsent(key(step), k -> new ArrayList<>());
        Way known = ways.stream().filter(w -> w.getMoves().equals(moves)).findFirst().orElse(null);
        if (known == null) {
            known = new Way();
            known.setMoves(new ArrayList<>(moves));
            if (ways.size() >= MAX_WAYS) ways.remove(ways.stream().min(Comparator.comparingInt(Way::getWorked)).orElseThrow());
            ways.add(known);
        }
        worked(known);
    }

    synchronized void worked(Way way) {
        way.setWorked(way.getWorked() + 1);
        way.setFailed(0);
        save();
    }

    /** A run went wrong after this way was used, though it may not be to blame. */
    synchronized void doubt(Way way) {
        way.setFailed(way.getFailed() + 1);
        if (way.getFailed() >= MAX_FAILURES) forget(way);
        else save();
    }

    synchronized void forget(Way way) {
        steps.values().forEach(ways -> ways.removeIf(w -> w == way));
        steps.values().removeIf(List::isEmpty);
        save();
    }

    public synchronized int size() {
        return steps.size();
    }

    public synchronized void forgetAll() {
        steps.clear();
        save();
    }

    private static String key(String step) {
        return step.toLowerCase(Locale.ROOT).replaceAll("[\"“”'‘’]", "").replaceAll("\\s+", " ").replaceAll("[.\\s]+$", "").strip();
    }

    private void save() {
        if (file == null) return;
        try {
            Files.createDirectories(file.getParent());
            Path temp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(temp, json.writerWithDefaultPrettyPrinter().writeValueAsString(steps));
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            // Costs tokens next time, nothing else: never a reason to stop a run.
            log.warn("Could not save what was learned about steps: {}", e.getMessage());
        }
    }
}
