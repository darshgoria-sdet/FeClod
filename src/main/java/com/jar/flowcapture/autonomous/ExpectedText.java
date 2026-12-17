package com.jar.flowcapture.autonomous;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The words a test case's expected result quotes, and whether an element on screen shows them.
 *
 * Without this, which text to check was the model's choice. Case C1 expected
 * 'The "Instant Save" header is visible'; the app shows "INSTANT SAVING", the model checked the
 * header as it found it, and the case passed. A quoted phrase in an expected result is the
 * copy the PRD or design specifies, so it is what the screen must show.
 *
 * Matching ignores case (Android renders much copy in capitals) and how digits are grouped
 * (₹1,00,000 and ₹100000 are the same amount), but is otherwise whole-phrase: "Instant Save"
 * is not in "INSTANT SAVING", and "₹2" is not in "₹2000".
 */
final class ExpectedText {

    private static final Pattern QUOTED = Pattern.compile("[\"“”]([^\"“”]{1,120})[\"“”]");
    /**
     * An expectation that something is NOT on screen. A check on an element can never prove
     * absence, so quoted text there is not something to find.
     */
    private static final Pattern ABSENCE = Pattern.compile(
            "\\b(not|no longer|never|hidden|disappears?|disappeared|absent|removed|isn't|aren't|gone)\\b",
            Pattern.CASE_INSENSITIVE);

    private ExpectedText() {
    }

    /** The phrases a check for this expected result must find on screen; empty when there are none to find. */
    static List<String> required(String expected) {
        List<String> out = new ArrayList<>();
        if (expected == null || expected.isBlank() || ABSENCE.matcher(expected).find()) return out;
        Matcher m = QUOTED.matcher(expected);
        while (m.find()) {
            String phrase = m.group(1).strip();
            if (!phrase.isEmpty() && !out.contains(phrase)) out.add(phrase);
        }
        return out;
    }

    /** Words that only say "it is there", around the quoted copy. */
    private static final java.util.Set<String> PRESENCE_WORDS = java.util.Set.of((
            "a an the is are and be on in of at with its both all screen page visible shown displayed appears appear opens "
            + "header title text label message copy line button buttons cta link tab option options card sheet bottom calendar "
            + "popup dialog overlay section banner toast tooltip").split(" "));

    /**
     * Whether finding the quoted phrases on screen is the whole of what this expects. "The
     * "Buy Now" button is visible" is; "Buy Now" being disabled, selected or above something
     * needs somebody to judge it.
     */
    static boolean isOnlyPresence(String expected) {
        if (required(expected).isEmpty()) return false;
        for (String word : QUOTED.matcher(expected).replaceAll(" ").toLowerCase(Locale.ROOT).split("[\\s,.;:]+")) {
            if (!word.isEmpty() && !PRESENCE_WORDS.contains(word)) return false;
        }
        return true;
    }

    /** The required phrases that this element's text or description shows. */
    static List<String> shownBy(List<String> phrases, String text, String contentDesc) {
        List<String> out = new ArrayList<>();
        for (String phrase : phrases) {
            if (shows(text, phrase) || shows(contentDesc, phrase)) out.add(phrase);
        }
        return out;
    }

    /**
     * The screen shows the same thing in different words: "INSTANT SAVING" for "Instant Save".
     * That is a copy difference — a soft failure the run notes and carries on past — not a
     * broken feature. Similar means a word of three or more letters in common and no number
     * changed: "₹2000" for "₹2" or a different limit is a real difference, never soft.
     */
    static boolean similar(String screen, String phrase) {
        if (screen == null || phrase == null || screen.isBlank()) return false;
        if (!numbers(phrase).equals(numbers(screen)) && !numbers(phrase).isEmpty()) return false;
        java.util.Set<String> screenWords = words(screen);
        return words(phrase).stream().anyMatch(screenWords::contains);
    }

    private static java.util.Set<String> words(String s) {
        java.util.Set<String> out = new java.util.HashSet<>();
        for (String w : normalise(s).split("[^\\p{L}]+")) if (w.length() >= 3) out.add(w);
        return out;
    }

    private static List<String> numbers(String s) {
        List<String> out = new ArrayList<>();
        Matcher m = Pattern.compile("\\d+").matcher(normalise(s));
        while (m.find()) out.add(m.group());
        return out;
    }

    static boolean shows(String screen, String phrase) {
        if (screen == null || phrase == null) return false;
        String haystack = normalise(screen);
        String needle = normalise(phrase);
        if (needle.isEmpty()) return false;
        for (int at = haystack.indexOf(needle); at >= 0; at = haystack.indexOf(needle, at + 1)) {
            boolean startsClean = at == 0 || !Character.isLetterOrDigit(haystack.charAt(at - 1))
                    || !Character.isLetterOrDigit(needle.charAt(0));
            int end = at + needle.length();
            boolean endsClean = end == haystack.length() || !Character.isLetterOrDigit(haystack.charAt(end))
                    || !Character.isLetterOrDigit(needle.charAt(needle.length() - 1));
            if (startsClean && endsClean) return true;
        }
        return false;
    }

    /** Lower case, one space between words, digit grouping removed. */
    private static String normalise(String s) {
        return s.toLowerCase(Locale.ROOT)
                .replaceAll("(?<=\\d)[,\\s](?=\\d)", "")
                .replaceAll("\\s+", " ")
                .strip();
    }
}
