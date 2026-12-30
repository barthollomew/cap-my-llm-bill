# SLOPWALL Architecture

## Request Flow

```
Caller
  |
  v
SlopwallGateway.chat()
  |
  +-- RateLimiter.tryConsume()        [reserve the estimate, CAS loop]
  |
  +-- SemanticCache.lookup()          [optional; SQLite + cosine scan]
  |     hit -> reconcile to 0, return cached response
  |
  +-- FallbackRouter.route()
  |     |
  |     +-- primaryBreaker.allowRequest()
  |     |     OPEN -> skip primary, go direct to fallback
  |     |
  |     +-- callWithTimeout(primary, fallbackTimeout)
  |     |     success -> recordSuccess(), return
  |     |     429/503/timeout -> recordFailure(), go to fallback
  |     |     other error -> recordFailure(), throw
  |     |
  |     +-- callWithBreaker(fallback, fallbackBreaker, request)
  |
  +-- RateLimiter.reconcile()         [correct estimated vs actual tokens]
  |
  +-- JFR event commit                [TokenUsage, ProviderLatency]
  |
  +-- cache.store() [virtual thread, fire-and-forget]
  +-- shadowTester.maybeShadow()      [virtual thread, sampled]
```

## Reservation and Post-hoc Accounting

The gateway does both. It reserves an estimate before the call and corrects it after the call.

With post-hoc accounting alone, concurrent requests would all see the same balance and all pass. `tryConsume()` checks and subtracts in one compare-and-swap, so a request is admitted only if its estimate fits in what is left.

The estimate always comes from the primary provider, even when the fallback serves the call:

| Provider | Estimate |
|---|---|
| `OpenAiProvider` | prompt tokens counted by jtokkit, plus `maxTokens` |
| `AnthropicProvider` | prompt length / 4, plus `maxTokens` |
| `OllamaProvider` | returns -1, so the gateway uses 200. `maxTokens` is not sent to Ollama |

What the tenant is charged when `chat()` ends:

| Outcome | Charge |
|---|---|
| Success | prompt and completion tokens reported by the provider that answered |
| Cache hit | 0 |
| Every failure was a 429, a 503 or an open breaker | 0 |
| Any other `ProviderException` from the router | the full estimate, because the provider may have billed the call |
| Cache lookup throws | the full estimate, although no provider was called |

Limits of this design:

- The budget is hard for estimates, not for actual usage. When actual usage is higher, `reconcile()` can push the balance below zero. The tenant is then refused until refill or refunds bring it back.
- A large `maxTokens` reserves a large amount, so a tenant can be refused while its calls in flight hold tokens they will not use.
- The reservation comes before the cache lookup, so a tenant without budget gets a 429 even for a cached prompt.
- If the primary times out and the fallback succeeds, only the fallback usage is charged. Tokens the primary billed for the lost call are not counted.
- A 200 response without usage fields is charged as 0 tokens.
- Shadow calls are not charged. Tenants that were never registered are not limited.
- Refill rounds down to whole tokens and drops the remainder each time it runs. A tenant that calls every millisecond at a rate below 1000 tokens per second can get no refill at all.

## Failover After the First Token

The gateway does not stream. `chat()` returns one complete `AiResponse`, and the built-in providers read the whole body before they parse it. The caller never sees a first token from a call that later fails, and an answer is never stitched together from two providers.

When the primary has already sent part of the body:

| Primary | Fallback called | Charge |
|---|---|---|
| Stalls until `fallbackTimeout` | yes, with the original request, unless its breaker is open | fallback usage only, or the full estimate if the fallback fails too |
| Drops the connection | no, `chat()` throws with status 0 | the full estimate |

A dropped connection is not a timeout, a 429 or a 503, so `triggersFallback()` is false.

`fallbackTimeout` covers the whole primary answer, not the time to the first token. A slow but healthy answer that runs past it is thrown away and requested again from the fallback. The fallback then gets its own `AiRequest.timeout()`, and the same model name, so both providers must accept that name.

Streaming would need a different rule. Once a token has reached the caller, a silent switch to another provider is no longer safe.

## Cache Key Safety

The gateway passes `SemanticCache` a scope built from the tenant, `maxTokens` and the model in place of the bare tenant id. `SqliteSemanticCache` stores it in the `tenant` column and filters both the exact match and the cosine scan by it:

- **Tenant:** one tenant never gets an answer cached for another. The scope includes the length of the tenant id, so a separator inside an id cannot make two scopes equal.
- **Model:** an answer from one model is never returned for a request to another.
- **maxTokens:** an answer cut short by a low limit is never returned for a request with a higher one.

Rows written before the scope existed hold a bare tenant id. The gateway no longer matches them and does not delete them. A scope starts with the length of the tenant id, a colon, the id and a colon. To delete the rows of tenant `t1`, run `DELETE FROM semantic_cache WHERE substr(tenant, 1, 5) = '2:t1:';`.

What the key does not cover:

- **Malformed ids:** SQLite stores an unpaired surrogate as `?`, so a tenant id that holds one shares entries with the id that has `?` in its place. Tenant ids must be valid Unicode.
- **Provider:** an answer from the fallback is stored under the requested model and is still served after the primary recovers.
- **Age:** entries do not expire. The cosine scan reads only the 1000 newest rows of a scope, but the exact match reads all of them.
- **Embedding model:** vectors from different models are compared if their sizes match, and the lookup throws if they do not. Clear the table when the model changes, as [RUNBOOK.md](RUNBOOK.md) says.
- **Meaning:** a near match can still be the wrong answer, for example when two prompts differ only in a number or a name.
- **Long prompts:** the placeholder tokenizer in `OnnxEmbeddingEngine` reads only the first 510 words. Longer prompts that start with the same 510 words get the same vector and match each other.

Prompts and answers are stored as plain text in the database file.

## Semantic Cache Math

Cosine similarity formula: dot product divided by product of magnitudes.

The threshold is a required constructor argument. The README example uses 0.95. Lowering it to 0.85 allows broader semantic matches but increases false hit risk. Exact prompt SHA-256 shortcut bypasses the cosine scan for identical strings.

## Structured Concurrency Thread Model

`FallbackRouter.callWithTimeout()` uses `StructuredTaskScope.ShutdownOnFailure`:

- `scope.fork(() -> provider.call(req))` spawns one virtual thread per call.
- `scope.joinUntil(Instant.now().plus(timeout))` blocks until the task completes or the deadline is reached.
- On `TimeoutException`: the scope cancels the forked task via thread interruption and throws a `ProviderException(status=0, cause=HttpTimeoutException)`.
- `throwIfFailed` re-raises any task exception. `ProviderException` instances pass through unchanged so timeout and retryable semantics stay intact.

The scope owns the virtual thread lifetime. Closing it waits for the forked task to end, so no forked provider thread outlives the call. A custom provider that ignores interruption delays the fallback until it returns.

## Lock-Free Token Accounting

`TenantBucket.tryConsume()` uses an atomic long compare-and-swap loop:

```
do {
    cur = available.get();
    if (cur < tokens) return false;
} while (!available.compareAndSet(cur, cur - tokens));
```

An atomic long is used instead of a long adder because the operation is conditional. We must read and decrement atomically. Long adders are optimised for unconditional increments and do not support conditional decrement.

## Overhead Budget

The on-path cost target is under 1ms:
- Rate limiter check: 1 map lookup plus compare-and-swap updates for refill and consume
- Circuit breaker state check: 1 volatile read while closed
- JFR event commit: no-op when no recording is active

Semantic cache lookup sits outside this budget because it performs SQLite input and output.
