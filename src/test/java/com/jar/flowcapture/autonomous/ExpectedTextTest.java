package com.jar.flowcapture.autonomous;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ExpectedTextTest {

    @Test
    void quotedCopyIsWhatMustBeOnScreen() {
        assertEquals(List.of("Instant Save"), ExpectedText.required("The \"Instant Save\" header is visible"));
        assertEquals(List.of("You Pay", "You Get"), ExpectedText.required("\"You Pay\" and “You Get” are visible"));
        assertEquals(List.of(), ExpectedText.required("The numeric keypad is visible"), "nothing quoted, nothing required");
    }

    @Test
    void anExpectationOfAbsenceRequiresNothingToBeFound() {
        assertEquals(List.of(), ExpectedText.required("\"Buy Now\" is not visible"));
        assertEquals(List.of(), ExpectedText.required("The \"Shubh Muhurat\" text is removed"));
    }

    /** The two real cases from the Buy Gold run. */
    @Test
    void wholePhrasesOnlyWhateverTheCapitals() {
        assertFalse(ExpectedText.shows("INSTANT SAVING", "Instant Save"), "C1: the app's copy differs");
        assertTrue(ExpectedText.shows("INSTANT SAVE", "Instant Save"), "capitals are styling");
        assertTrue(ExpectedText.shows("₹2", "₹2"));
        assertFalse(ExpectedText.shows("₹2000", "₹2"), "C46: ₹2 is not ₹2000");
        assertTrue(ExpectedText.shows("Please enter an amount between ₹10 and ₹1,00,000",
                "Please enter an amount between ₹10 and ₹100000"), "digit grouping is formatting");
        assertTrue(ExpectedText.shows("Save instantly and save upto 200 Jar Points", "200 Jar Points"));
        assertFalse(ExpectedText.shows(null, "x"));
    }

    @Test
    void wordingThatDiffersIsSoftButNumbersAreNot() {
        assertTrue(ExpectedText.similar("INSTANT SAVING", "Instant Save"), "C1: a copy difference");
        assertFalse(ExpectedText.similar("₹2000", "₹2"), "a different amount is a real failure");
        assertFalse(ExpectedText.similar("Min ₹10", "Min ₹100"));
        assertFalse(ExpectedText.similar("Next", "Continue"), "no word in common: a different element");
        assertFalse(ExpectedText.similar("", "Instant Save"));
    }

    @Test
    void onlyAPlainItIsThereCanBeCheckedWithoutJudgement() {
        assertTrue(ExpectedText.isOnlyPresence("The \"Pause Daily Savings\" header is visible"));
        assertTrue(ExpectedText.isOnlyPresence("\"Till Tomorrow\" and \"For 1 Week\" are visible"));
        assertFalse(ExpectedText.isOnlyPresence("The \"Pause Daily Savings\" button is disabled"));
        assertFalse(ExpectedText.isOnlyPresence("\"Till Tomorrow\" is shown as selected"));
        assertFalse(ExpectedText.isOnlyPresence("\"See More\" is not visible"));
        assertFalse(ExpectedText.isOnlyPresence("A duration such as \"39s\" is visible"));
        assertFalse(ExpectedText.isOnlyPresence("The overlay is closed"));
    }
}
