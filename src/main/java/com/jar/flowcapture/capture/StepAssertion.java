package com.jar.flowcapture.capture;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;

/**
 * A check made at one step of the flow, rather than only at the end of it.
 *
 * The flow-level assertion answers "did we arrive?". It cannot answer "was the balance right
 * after the deposit, before we navigated away?" — and that is usually the thing the test was
 * written for. A tap that silently did nothing still reaches the end screen, so an end-state
 * assertion passes a test that proved nothing.
 *
 * Every kind here renders as something the repo already writes by hand: TestNG's Assert
 * against WaitUtils.isVisible or the element's own text, as CommonAssertionPage does.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@Data
public class StepAssertion {

    public enum Kind {
        /** The element is on screen within the usual wait. */
        VISIBLE,
        /** The element's text is exactly this. */
        TEXT_EQUALS,
        /** The element's text contains this — for amounts and names inside a sentence. */
        TEXT_CONTAINS,
        /** The element is enabled, i.e. the CTA actually became tappable. */
        ENABLED
    }

    private Kind kind = Kind.VISIBLE;

    /** The expected text for TEXT_EQUALS / TEXT_CONTAINS. Unused by the others. */
    private String expected;

    /** The message the failure carries. Without one, a reviewer gets "expected true". */
    private String message;
}
