package net.shamansoft.cookbook.usage;

import tools.jackson.databind.node.ObjectNode;

import java.util.Set;

/**
 * One HTTP call to a model, printed as a {@code model_call} event. Every attempt is its own event, retries included;
 * the totals also go to the current {@link SaveEvent}.
 */
public final class ModelCall {

    /** Bad key, retired model, or quota spent: every later call fails too, so it needs a person. */
    private static final Set<Integer> NEEDS_ATTENTION = Set.of(401, 403, 404, 429);

    private final String provider;
    private final String model;
    private final String purpose;
    private final long startNanos = System.nanoTime();
    private Integer httpStatus;
    private String finishReason;
    private int promptTokens;
    private int cachedTokens;
    private int outputTokens;
    private int thinkingTokens;

    private ModelCall(String provider, String model, String purpose) {
        this.provider = provider;
        this.model = model;
        this.purpose = purpose == null ? "unknown" : purpose;
    }

    public static ModelCall start(String provider, String model, String purpose) {
        return new ModelCall(provider, model, purpose);
    }

    /** The status of a failed HTTP call. */
    public void httpStatus(int status) {
        this.httpStatus = status;
    }

    public void finishReason(String reason) {
        this.finishReason = reason;
    }

    /** @param cached the part of {@code prompt} served from the provider's cache */
    public void tokens(int prompt, int cached, int output, int thinking) {
        this.promptTokens = prompt;
        this.cachedTokens = cached;
        this.outputTokens = output;
        this.thinkingTokens = thinking;
    }

    /** Prints the event. */
    public void finish(String outcome, boolean success) {
        long nanos = System.nanoTime() - startNanos;
        SaveEvent.current().modelCall(promptTokens, outputTokens + thinkingTokens, nanos);
        ObjectNode event = UsageLog.event("model_call")
                .put("provider", provider)
                .put("model", model)
                .put("purpose", purpose)
                .put("outcome", outcome)
                .put("prompt_tokens", promptTokens)
                .put("cached_tokens", cachedTokens)
                .put("output_tokens", outputTokens)
                .put("thinking_tokens", thinkingTokens)
                .put("latency_ms", nanos / 1_000_000);
        if (httpStatus != null) {
            event.put("http_status", httpStatus);
        }
        if (finishReason != null && !finishReason.isEmpty()) {
            event.put("finish_reason", finishReason);
        }
        UsageLog.print(event, severity(success));
    }

    private String severity(boolean success) {
        if (success) {
            return UsageLog.INFO;
        }
        return httpStatus != null && NEEDS_ATTENTION.contains(httpStatus) ? UsageLog.ERROR : UsageLog.WARNING;
    }
}
