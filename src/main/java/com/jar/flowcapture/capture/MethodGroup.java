package com.jar.flowcapture.capture;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;

import java.util.UUID;

/**
 * A run of steps that becomes its own named method in the generated Page class.
 *
 * One recording is rarely one unit of meaning. A QA engineer exploring the rewards area walks
 * from home to the rewards screen, spins the wheel, then claims the reward — three things, and
 * the next test to be written needs the first of them and nothing else. Generated as a single
 * forty-line method, that first third cannot be reused; it gets re-recorded, or copy-pasted,
 * and then the two copies drift. Named groups are how one recording turns into
 * redirectToRewards(), spinTheWheel() and claimReward(), each callable on its own.
 *
 * Membership lives on the step (RecordedStep.methodGroup), not as a range here, for the same
 * reason TryBlock does it that way: a range of indexes silently slides onto the wrong steps
 * the moment anybody inserts or deletes one.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@Data
public class MethodGroup {

    private String id = UUID.randomUUID().toString();

    /**
     * What QA called it, in their own words — "redirection to rewards", "coin swipe flow".
     * NameUtils turns it into the Java method name, so the stored value stays human and the
     * generated identifier stays legal.
     */
    private String name;

    /** Optional: why this group exists. Emitted as a Javadoc line on the generated method. */
    private String note;
}
