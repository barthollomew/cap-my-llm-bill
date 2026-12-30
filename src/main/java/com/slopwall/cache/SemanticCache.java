package com.slopwall.cache;

import com.slopwall.client.AiRequest;
import java.time.Duration;
import java.util.Optional;

/** A stored answer may only be returned for the same tenant, model and maxTokens. */
public interface SemanticCache {
    Optional<String> lookup(AiRequest request);
    void store(AiRequest request, String response);

    /** @deprecated uses an empty model and maxTokens 0, so it does not see answers to requests that set them. */
    @Deprecated
    default Optional<String> lookup(String tenantId, String prompt) {
        return lookup(new AiRequest(tenantId, "", prompt, 0, Duration.ZERO));
    }

    /** @deprecated uses an empty model and maxTokens 0, so requests that set them do not see the answer. */
    @Deprecated
    default void store(String tenantId, String prompt, String response) {
        store(new AiRequest(tenantId, "", prompt, 0, Duration.ZERO), response);
    }
}
