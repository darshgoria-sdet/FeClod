package com.jar.flowcapture.autonomous;

import com.jar.flowcapture.bifrost.BifrostClient;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * Whatever is answering the runner's questions.
 *
 * A seam, and a deliberate one: the runner's loop — its guardrails, its bookkeeping, its
 * decision about when to stop — is the part most worth testing and the part that a real
 * model makes impossible to test, because a real model is slow, costs money and answers
 * differently every time. Behind this interface a test can script exactly the sequence of
 * replies that provokes the behaviour it wants to check, including the bad ones.
 */
public interface ModelVoice {

    String respond(String systemContext, List<BifrostClient.Message> conversation, int maxTokens);

    /** With a reasoning effort ("low", "medium", "high"); voices that have no such setting ignore it. */
    default String respond(String systemContext, List<BifrostClient.Message> conversation, int maxTokens, String effort) {
        return respond(systemContext, conversation, maxTokens);
    }

    /** True when there is actually something to ask. */
    boolean isAvailable();

    /** The real one. */
    @Service
    class ViaBifrost implements ModelVoice {

        private final BifrostClient bifrost;

        public ViaBifrost(BifrostClient bifrost) {
            this.bifrost = bifrost;
        }

        @Override
        public String respond(String systemContext, List<BifrostClient.Message> conversation, int maxTokens) {
            return bifrost.ask(systemContext, conversation, maxTokens);
        }

        @Override
        public String respond(String systemContext, List<BifrostClient.Message> conversation, int maxTokens, String effort) {
            return bifrost.ask(systemContext, conversation, maxTokens, effort);
        }

        @Override
        public boolean isAvailable() {
            return bifrost.isEnabled();
        }
    }
}
