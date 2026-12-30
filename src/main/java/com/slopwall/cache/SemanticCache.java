package com.slopwall.cache;

import com.slopwall.client.AiRequest;
import java.time.Duration;
import java.util.Optional;

/** A stored answer may only be returned for the same tenant, model and maxTokens. */
public interface SemanticCache {
    Optional<String> lookup(AiRequest request);
    void store(AiRequest request, String response);

    /** @deprecated uses an empty model and maxTokens Integer.MIN_VALUE, so it does not see answers cached by the gateway. */
    @Deprecated
    default Optional<String> lookup(String tenantId, String prompt) {
        return lookup(new AiRequest(tenantId, "", prompt, Integer.MIN_VALUE, Duration.ZERO));
    }

    /** @deprecated uses an empty model and maxTokens Integer.MIN_VALUE, so the gateway does not see the answer. */
    @Deprecated
    default void store(String tenantId, String prompt, String response) {
        store(new AiRequest(tenantId, "", prompt, Integer.MIN_VALUE, Duration.ZERO), response);
    }
}
