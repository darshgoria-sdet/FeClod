package com.jar.flowcapture.autonomous;

import com.jar.flowcapture.autonomous.ScreenDigestService.ScreenDigest;
import com.jar.flowcapture.autonomous.ScreenDigestService.ScreenElement;
import com.jar.flowcapture.capture.CandidateLocator;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What is on screen inside the app's WebView, in the same shape as a native screen.
 *
 * The model reads one element list whichever context it is in, so it needs no second set of
 * rules; what differs is behind each #id — an HTML element, found again by the locators the
 * repo's own web page objects use (silverHomeScreen: {@code @FindBy(id = ...)}).
 *
 * @param nodes the HTML behind each #id in the digest
 */
public record WebScreen(ScreenDigest digest, Map<Integer, WebNode> nodes) {

    /**
     * Runs in the page. Keeps what a person would point at: anything that can be tapped or
     * typed into, and anything carrying words of its own — and only what is actually showing
     * in the viewport, which the raw HTML cannot say.
     *
     * Two traps it steps around. cursor:pointer is inherited, so every descendant of a button
     * would count as tappable; only the outermost one does. And the words inside a button are
     * already its label, so its children are not listed again.
     */
    public static final String SNAPSHOT_SCRIPT = """
            return JSON.stringify((function () {
              var out = [], kept = [], vw = window.innerWidth, vh = window.innerHeight;
              var all = document.body ? document.body.querySelectorAll('*') : [];
              var squash = function (s) { return (s || '').replace(/\\s+/g, ' ').trim(); };
              var insideKept = function (e) {
                for (var p = e.parentElement; p; p = p.parentElement) if (kept.indexOf(p) >= 0) return true;
                return false;
              };
              for (var i = 0; i < all.length && out.length < 200; i++) {
                var e = all[i], tag = e.tagName.toLowerCase();
                if (/^(script|style|noscript|svg|path|head|meta|link|br)$/.test(tag)) continue;
                var r = e.getBoundingClientRect();
                if (r.width <= 0 || r.height <= 0 || r.bottom < 0 || r.top > vh || r.right < 0 || r.left > vw) continue;
                var cs = getComputedStyle(e);
                if (cs.visibility === 'hidden' || cs.display === 'none' || parseFloat(cs.opacity) === 0) continue;
                var type = (e.getAttribute('type') || '').toLowerCase();
                var role = e.getAttribute('role') || '';
                var editable = (tag === 'input' && !/^(button|submit|reset|checkbox|radio|hidden|image)$/.test(type))
                    || tag === 'textarea' || e.isContentEditable;
                var pointer = cs.cursor === 'pointer' && !(e.parentElement && getComputedStyle(e.parentElement).cursor === 'pointer');
                var clickable = !editable && (tag === 'a' || tag === 'button' || tag === 'select' || tag === 'input'
                    || role === 'button' || role === 'link' || role === 'tab' || e.hasAttribute('onclick') || pointer);
                var own = '';
                for (var c = e.firstChild; c; c = c.nextSibling) if (c.nodeType === 3) own += c.nodeValue;
                var text = squash(editable ? e.value : (clickable ? e.innerText : own)).slice(0, 150);
                var labelAttr = e.getAttribute('aria-label') ? 'aria-label' : (e.getAttribute('placeholder') ? 'placeholder' : '');
                var label = labelAttr ? squash(e.getAttribute(labelAttr)) : '';
                if (!clickable && !editable && !text && !label) continue;
                if (insideKept(e)) continue;
                var testAttr = ['data-testid', 'data-test-id', 'data-test', 'data-qa'].filter(function (a) { return e.hasAttribute(a); })[0] || '';
                if (clickable || editable) kept.push(e);
                out.push({tag: tag, id: e.id || '', testAttr: testAttr, testValue: testAttr ? e.getAttribute(testAttr) : '',
                  text: text, labelAttr: labelAttr, label: label, clickable: clickable, editable: editable,
                  enabled: !e.disabled && e.getAttribute('aria-disabled') !== 'true',
                  x: Math.round(r.left), y: Math.round(r.top), w: Math.round(r.width), h: Math.round(r.height)});
              }
              return out;
            })());
            """;

    /** One HTML element from the snapshot. Rect is in page pixels, for the record only. */
    public record WebNode(String tag, String htmlId, String testAttr, String testValue, String text,
                          String labelAttr, String label, boolean clickable, boolean editable,
                          boolean enabled, int[] rect) {}

    /**
     * @throws IllegalArgumentException when the snapshot is not the JSON the script returns
     */
    public static WebScreen parse(String json) {
        JSONArray array;
        try {
            array = new JSONArray(json == null ? "[]" : json);
        } catch (JSONException e) {
            throw new IllegalArgumentException("The WebView did not describe itself in a form that could be read");
        }
        List<ScreenElement> elements = new ArrayList<>();
        Map<Integer, WebNode> nodes = new LinkedHashMap<>();
        for (int i = 0; i < array.length() && elements.size() < ScreenDigestService.MAX_ELEMENTS; i++) {
            JSONObject o = array.optJSONObject(i);
            if (o == null) continue;
            int x = o.optInt("x"), y = o.optInt("y");
            int[] rect = {x, y, x + o.optInt("w"), y + o.optInt("h")};
            WebNode node = new WebNode(o.optString("tag", "div"), o.optString("id", ""),
                    o.optString("testAttr", ""), o.optString("testValue", ""), o.optString("text", ""),
                    o.optString("labelAttr", ""), o.optString("label", ""),
                    o.optBoolean("clickable"), o.optBoolean("editable"), o.optBoolean("enabled", true), rect);
            int id = elements.size() + 1;
            // An HTML element reads to the model as a native one does: its tag where the class
            // would be, its id where the resource-id would be, its accessible label where the
            // content-description would be.
            elements.add(new ScreenElement(id, node.tag(), node.htmlId(), node.text(), node.label(),
                    node.clickable(), false, node.editable(), node.enabled(), rect));
            nodes.put(id, node);
        }
        return new WebScreen(new ScreenDigest(elements, array.length(), array.length() > elements.size()), nodes);
    }

    /**
     * Ways to find this element again, best first — the order a person writing the repo's web
     * page objects would reach for them. The repo's own web locators use only the id.
     *
     * Empty when the element offers nothing stable: no id, no test attribute, no words. That
     * is reported back rather than papered over with a positional selector that breaks on the
     * next release.
     */
    public static List<CandidateLocator> candidates(WebNode node) {
        List<CandidateLocator> out = new ArrayList<>();
        if (!node.htmlId().isBlank()) {
            out.add(new CandidateLocator(CandidateLocator.Strategy.WEB_ID, node.htmlId(), node.tag()));
        }
        if (!node.testAttr().isBlank() && !node.testValue().isBlank()) {
            out.add(new CandidateLocator(CandidateLocator.Strategy.WEB_CSS,
                    "[" + node.testAttr() + "=" + cssString(node.testValue()) + "]", node.tag()));
        }
        String literal = xpathString(node.text());
        if (!node.text().isBlank() && !node.editable() && literal != null) {
            out.add(new CandidateLocator(CandidateLocator.Strategy.WEB_XPATH,
                    "//" + node.tag() + "[normalize-space()=" + literal + "]", node.tag()));
        }
        if (!node.labelAttr().isBlank() && !node.label().isBlank()) {
            out.add(new CandidateLocator(CandidateLocator.Strategy.WEB_CSS,
                    node.tag() + "[" + node.labelAttr() + "=" + cssString(node.label()) + "]", node.tag()));
        }
        return out;
    }

    private static String cssString(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    /** XPath 1.0 has no escapes: a value holding both quote kinds cannot be written as one literal. */
    private static String xpathString(String value) {
        if (!value.contains("\"")) return "\"" + value + "\"";
        if (!value.contains("'")) return "'" + value + "'";
        return null;
    }
}
