package com.jar.flowcapture.capture;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Deep-copies steps so a run of them can be pasted somewhere else in the flow.
 *
 * Done by serialize-and-read-back rather than a hand-written copy constructor: a step carries
 * a dozen fields today and will carry more, and a copy constructor that quietly forgets a new
 * one produces a pasted step that looks right and behaves differently — the worst kind of bug
 * to find, because the list shows what you expected.
 */
@Service
public class StepCloner {

    private final ObjectMapper objectMapper = new ObjectMapper();

    /**
     * @param keepGrouping true to keep the copies inside the same try/catch and named method
     *                     as the originals, false to paste them plain. Pasting into the middle
     *                     of a different part of the flow usually means "the actions, not the
     *                     structure", so the dashboard passes false.
     */
    public List<RecordedStep> copies(List<RecordedStep> originals, boolean keepGrouping) {
        List<RecordedStep> copies = new ArrayList<>(originals.size());
        for (RecordedStep original : originals) {
            copies.add(copy(original, keepGrouping));
        }
        return copies;
    }

    public RecordedStep copy(RecordedStep original, boolean keepGrouping) {
        try {
            RecordedStep copy = objectMapper.readValue(
                    objectMapper.writeValueAsBytes(original), RecordedStep.class);
            // A new id, always: two steps sharing an id would make every edit ambiguous, and the
            // copy is a different step that happens to do the same thing.
            copy.setId(UUID.randomUUID().toString());
            // The thumbnail is a photograph of a moment that will not repeat. Keeping it on the
            // copy would show QA a picture of a screen this step never ran on.
            copy.setScreenshotThumbnailBase64(null);
            // Verification belongs to the original's moment too.
            copy.setVerifiedBeforeWrite(null);
            if (!keepGrouping) {
                copy.setTryGroup(null);
                copy.setCatchGroup(null);
                copy.setMethodGroup(null);
            }
            return copy;
        } catch (Exception e) {
            throw new IllegalStateException("Could not copy that step: " + e.getMessage(), e);
        }
    }
}
