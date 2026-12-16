package com.jar.flowcapture.capture;

import java.util.ArrayList;
import java.util.List;

/**
 * Candidate locators for an element that is described rather than pointed at.
 *
 * The case is an element NOT on screen yet — the target of scrollUntilElementFound, which
 * exists precisely because it is below the fold and so cannot be tapped on the mirror. A
 * person types what they can see; the autopilot names the text it is looking for. Both go
 * through here, so a described element means the same thing whoever described it.
 */
public final class ElementDescription {

    public enum Kind { TEXT, RESOURCE_ID, CONTENT_DESC }

    private ElementDescription() {}

    /**
     * @param kind  null is read as TEXT, the common case
     * @throws IllegalArgumentException when there is nothing to describe the element by
     */
    public static List<CandidateLocator> candidates(Kind kind, String value) {
        String trimmed = value == null ? "" : value.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException(
                    "Describe the element by its visible text, resource-id or content-description");
        }
        return switch (kind == null ? Kind.TEXT : kind) {
            case RESOURCE_ID -> List.of(new CandidateLocator(CandidateLocator.Strategy.RESOURCE_ID, trimmed, null));
            case CONTENT_DESC -> List.of(new CandidateLocator(CandidateLocator.Strategy.CONTENT_DESC, trimmed, null));
            case TEXT -> textCandidates(trimmed);
        };
    }

    /**
     * Every plausible way a typed label identifies an element, best-first.
     *
     * What is typed is what can be SEEN, which is not necessarily what the element exposes. On
     * this app in particular the visible label is often a Compose content-desc rather than a
     * text attribute, exact matches miss when the label wraps or carries a suffix ("Offers"
     * inside "View all offers"), and the capitalisation on screen is a guess. Each of these is
     * a separate reason a correct-looking description finds nothing, so all of them get a
     * candidate — and the one that actually matches on the device is promoted to the front
     * before codegen, so the generated locator is the proven one rather than the first guess.
     */
    private static List<CandidateLocator> textCandidates(String value) {
        String escaped = value.replace("\"", "\\\"");
        List<CandidateLocator> candidates = new ArrayList<>();
        candidates.add(new CandidateLocator(CandidateLocator.Strategy.EXACT_TEXT_XPATH,
                "//*[@text=\"" + escaped + "\"]", null));
        candidates.add(new CandidateLocator(CandidateLocator.Strategy.CONTENT_DESC, value, null));
        candidates.add(new CandidateLocator(CandidateLocator.Strategy.TEXT_CONTAINS_UIAUTOMATOR,
                "new UiSelector().textContains(\"" + escaped + "\")", null));
        candidates.add(new CandidateLocator(CandidateLocator.Strategy.EXACT_TEXT_XPATH,
                "//*[contains(@content-desc,\"" + escaped + "\")]", null));
        // Last resort: same substring, ignoring case. Quoted so a label containing regex
        // metacharacters ("Save ₹500+", "24K gold (live)") matches literally.
        candidates.add(new CandidateLocator(CandidateLocator.Strategy.TEXT_CONTAINS_UIAUTOMATOR,
                "new UiSelector().textMatches(\"(?i).*\\\\Q" + escaped + "\\\\E.*\")", null));
        return candidates;
    }
}
