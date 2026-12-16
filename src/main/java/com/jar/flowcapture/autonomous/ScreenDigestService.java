package com.jar.flowcapture.autonomous;

import com.jar.flowcapture.inspect.PageSourceTreeService;
import com.jar.flowcapture.inspect.PageSourceTreeService.SourceNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Turns a screen into something a model can actually read.
 *
 * The raw page source for one Jar screen is well over a hundred nodes, and the overwhelming
 * majority are layout containers — FrameLayouts and ViewGroups that exist to position things
 * and can never be the answer to "what do I tap next". Sending the lot wastes most of the
 * context window on scaffolding and, worse, buries the handful of nodes that matter among
 * things that look just like them.
 *
 * This keeps the nodes a person would point at — anything interactive, and anything carrying
 * text — and prints each on one line with the id the runner will use to act on it.
 *
 * <h2>Why ids and not coordinates</h2>
 *
 * Each line is addressed by {@code SourceNode.id}. The runner looks the id back up and reads
 * the node's own {@code rect} to get a tap point. A model that invents pixel coordinates is a
 * model that taps the wrong thing; making the id the only way to refer to an element removes
 * that failure mode entirely, and means none of the existing coordinate-based endpoints have
 * to change.
 */
@Slf4j
@Service
public class ScreenDigestService {

    /**
     * How many elements one digest may carry.
     *
     * A long list costs tokens on every single turn of the loop, and a screen with more than
     * this many interactive elements is a screen where the model's problem is not "too few
     * options". Overflow is reported rather than hidden.
     */
    public static final int MAX_ELEMENTS = 120;

    /** One thing on screen worth telling the model about. */
    public record ScreenElement(
            int id,
            String className,
            String resourceId,
            String text,
            String contentDesc,
            boolean clickable,
            boolean scrollable,
            boolean editable,
            boolean enabled,
            int[] rect) {

        /** The point the runner taps for this element. */
        public int[] centre() {
            if (rect == null) return null;
            return new int[]{(rect[0] + rect[2]) / 2, (rect[1] + rect[3]) / 2};
        }
    }

    /**
     * @param totalNodes how many nodes the raw page source held
     * @param truncated  true when the screen had more interesting elements than {@link #MAX_ELEMENTS}
     */
    public record ScreenDigest(List<ScreenElement> elements, int totalNodes, boolean truncated) {

        /**
         * The digest as the model sees it.
         *
         * Deliberately one line per element and no indentation: nesting depth is not something
         * the model needs in order to choose what to tap, and a tree costs far more tokens than
         * it earns.
         */
        public String asPromptText() {
            if (elements.isEmpty()) {
                return "The screen has no interactive or text-bearing elements. "
                        + "It is probably still loading.";
            }
            StringBuilder out = new StringBuilder();
            out.append("Elements on screen (").append(elements.size())
                    .append(" of ").append(totalNodes).append(" nodes");
            if (truncated) out.append(", list truncated");
            out.append("):\n");
            for (ScreenElement element : elements) {
                out.append(line(element)).append("\n");
            }
            if (elements.stream().anyMatch(ScreenDigestService::isWebView)) {
                // A WebView's page is not part of the native screen: what is listed inside it may
                // be partial or nothing at all, and nothing in it can be found by the native
                // locators a test would be given.
                out.append("Part of this screen is a web page [webview]. To act on what is inside it, ")
                        .append("call UTILITY SWITCH_TO_WEBVIEW first; the list then shows the page's own ")
                        .append("elements.\n");
            }
            return out.toString();
        }

        private String line(ScreenElement e) {
            StringBuilder line = new StringBuilder();
            line.append("#").append(e.id());
            line.append(" ").append(flags(e));
            line.append(" ").append(shortClass(e.className()));
            if (!e.resourceId().isBlank()) line.append(" id=").append(shortId(e.resourceId()));
            if (!e.text().isBlank()) line.append(" text=\"").append(clip(e.text())).append("\"");
            if (!e.contentDesc().isBlank()) line.append(" desc=\"").append(clip(e.contentDesc())).append("\"");
            // Position only where it is the one way to tell an element apart. The model never
            // acts on coordinates — the runner reads them from the node — but a Compose card with
            // no text, id or description is otherwise identical to every other bare View, and
            // where it sits is all that matches it to the screenshot. On a named element the
            // position was tokens paid for on every line of every turn, for nothing.
            boolean anonymous = e.resourceId().isBlank() && e.text().isBlank() && e.contentDesc().isBlank();
            int[] centre = e.centre();
            if (anonymous && centre != null) {
                line.append(" at=(").append(centre[0]).append(",").append(centre[1]).append(")");
            }
            return line.toString();
        }

        private String flags(ScreenElement e) {
            List<String> flags = new ArrayList<>();
            if (e.editable()) flags.add("input");
            else if (e.clickable()) flags.add("tappable");
            if (e.scrollable()) flags.add("scrollable");
            if (!e.enabled()) flags.add("disabled");
            if (isWebView(e)) flags.add("webview");
            return flags.isEmpty() ? "[text]" : "[" + String.join(",", flags) + "]";
        }

        /** "android.widget.TextView" says nothing "TextView" does not. */
        private String shortClass(String className) {
            if (className == null || className.isBlank()) return "?";
            int dot = className.lastIndexOf('.');
            return dot < 0 ? className : className.substring(dot + 1);
        }

        /** The package prefix is the same for every element in the app. */
        private String shortId(String resourceId) {
            int slash = resourceId.lastIndexOf('/');
            return slash < 0 ? resourceId : resourceId.substring(slash + 1);
        }

        private String clip(String value) {
            String flat = value.replace("\n", " ").trim();
            return flat.length() <= 80 ? flat : flat.substring(0, 77) + "...";
        }
    }

    public ScreenDigest digest(PageSourceTreeService.Tree tree) {
        List<ScreenElement> kept = new ArrayList<>();
        Set<Integer> absorbed = new HashSet<>();
        collect(tree.root(), kept, absorbed);

        // Absorption is decided while walking, so a label pulled into its tappable parent may
        // already have been added. Dropping them at the end keeps the walk simple.
        kept.removeIf(element -> absorbed.contains(element.id()));

        boolean truncated = kept.size() > MAX_ELEMENTS;
        if (truncated) kept = new ArrayList<>(kept.subList(0, MAX_ELEMENTS));
        return new ScreenDigest(List.copyOf(kept), tree.nodeCount(), truncated);
    }

    private void collect(SourceNode node, List<ScreenElement> kept, Set<Integer> absorbed) {
        if (node == null) return;

        if (isWorthMentioning(node)) {
            ScreenElement element = toElement(node);
            // A tappable container with no words of its own, wrapping a label: the thing to tap
            // is the container, but the thing that identifies it is the label. Report them as
            // one line, or the model has to infer the relationship from indentation it cannot see.
            if (element.clickable() && element.text().isBlank() && element.contentDesc().isBlank()) {
                SourceNode label = soleLabelDescendant(node);
                if (label != null) {
                    absorbed.add(label.id());
                    element = new ScreenElement(element.id(), element.className(), element.resourceId(),
                            label.text(), label.contentDesc(), element.clickable(), element.scrollable(),
                            element.editable(), element.enabled(), element.rect());
                }
            }
            kept.add(element);
        }

        for (SourceNode child : node.children()) {
            collect(child, kept, absorbed);
        }
    }

    /**
     * Something a person could point at: anything they could act on, or any words they could
     * read. Everything else is scaffolding.
     */
    static boolean isWebView(ScreenElement element) {
        return element.className() != null && element.className().endsWith("WebView");
    }

    private boolean isWorthMentioning(SourceNode node) {
        if (hasNoArea(node)) return false;
        // Kept even when bare: it is the one sign that part of the screen is a web page,
        // which nothing else in the native tree says.
        if (node.className() != null && node.className().endsWith("WebView")) return true;
        return isClickable(node) || isScrollable(node) || isEditable(node)
                || flag(node, "checkable") || flag(node, "long-clickable")
                || !node.text().isBlank() || !node.contentDesc().isBlank();
    }

    /**
     * A node with no area cannot be tapped and cannot be read, whatever its attributes claim.
     * These are common once allowInvisibleElements is on, which is exactly when this matters.
     */
    private boolean hasNoArea(SourceNode node) {
        int[] rect = node.rect();
        return rect == null || rect[2] - rect[0] <= 0 || rect[3] - rect[1] <= 0;
    }

    /**
     * The one descendant carrying words, if there is exactly one and nothing below is itself
     * interactive. "Exactly one" matters: a row with a title and a subtitle and a price has no
     * single label, and picking one of them would quietly misname the element.
     */
    private SourceNode soleLabelDescendant(SourceNode node) {
        // Anything tappable below gets its own line, so this container must not claim its words.
        if (hasInteractiveDescendant(node)) return null;
        List<SourceNode> labels = new ArrayList<>();
        gatherLabels(node, labels);
        return labels.size() == 1 ? labels.get(0) : null;
    }

    private boolean hasInteractiveDescendant(SourceNode node) {
        for (SourceNode child : node.children()) {
            if (isClickable(child) || isEditable(child) || hasInteractiveDescendant(child)) return true;
        }
        return false;
    }

    private void gatherLabels(SourceNode node, List<SourceNode> found) {
        for (SourceNode child : node.children()) {
            if (!child.text().isBlank() || !child.contentDesc().isBlank()) found.add(child);
            gatherLabels(child, found);
        }
    }

    private ScreenElement toElement(SourceNode node) {
        return new ScreenElement(
                node.id(),
                node.className() == null ? "" : node.className(),
                node.resourceId() == null ? "" : node.resourceId(),
                node.text() == null ? "" : node.text(),
                node.contentDesc() == null ? "" : node.contentDesc(),
                isClickable(node), isScrollable(node), isEditable(node),
                !"false".equals(node.attributes().get("enabled")),
                node.rect());
    }

    private boolean isClickable(SourceNode node) {
        return flag(node, "clickable");
    }

    private boolean isScrollable(SourceNode node) {
        return flag(node, "scrollable");
    }

    /** EditText and its subclasses are where typing goes; the page source has no "editable" flag. */
    private boolean isEditable(SourceNode node) {
        String className = node.className();
        return className != null && className.contains("EditText");
    }

    private boolean flag(SourceNode node, String name) {
        return "true".equals(node.attributes().get(name));
    }
}
