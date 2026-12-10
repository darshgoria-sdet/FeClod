package com.jar.flowcapture.capture;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;

import java.util.UUID;

/**
 * A run of steps the generated test repeats.
 *
 * The case it exists for is the one people were solving with copy-paste: swipe the coin five
 * times, add four nominees, tap next through six onboarding cards. Pasted five times that is
 * five places to fix when the screen changes, and a step list nobody can read. Written as a
 * loop it is one place and one idea.
 *
 * Membership lives on the step, like TryBlock and MethodGroup, so inserting or deleting a step
 * cannot silently move the loop's boundaries onto steps nobody meant to repeat.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@Data
public class LoopBlock {

    private String id = UUID.randomUUID().toString();

    /** How many times the steps run in total. One would be a loop that is not a loop. */
    private int times = 2;

    /** Why it repeats, in the author's words. Becomes a comment on the generated loop. */
    private String note;
}
