package com.slopwall.cache;

import java.util.Optional;

/** The gateway passes a scope of tenant, model and maxTokens as tenantId. Entries must not be shared between scopes. */
public interface SemanticCache {
    Optional<String> lookup(String tenantId, String prompt);
    void store(String tenantId, String prompt, String response);
}
