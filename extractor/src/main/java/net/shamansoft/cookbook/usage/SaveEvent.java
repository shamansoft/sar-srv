package net.shamansoft.cookbook.usage;

import net.shamansoft.cookbook.client.ClientException;
import net.shamansoft.cookbook.entitlement.EntitlementException;
import net.shamansoft.cookbook.exception.DatabaseUnavailableException;
import net.shamansoft.cookbook.exception.ExtractionFailedException;
import net.shamansoft.cookbook.exception.SaveInProgressException;
import net.shamansoft.cookbook.exception.StorageNotConnectedException;
import net.shamansoft.cookbook.exception.UrlFetchException;
import net.shamansoft.cookbook.exception.UserNotFoundException;
import net.shamansoft.cookbook.html.strategy.Strategy;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.util.Locale;
import java.util.Set;

/**
 * What happened during one recipe save, printed as a single {@code save} event when the save ends, whether it
 * succeeded or threw. The save path runs on the request's thread, so the code that knows a value records it through
 * {@link #current()}; the scoped value ends with the save and cannot leak into another request.
 */
public final class SaveEvent {

    /** How far the save got; decides what an unexpected exception means. */
    public enum Phase { CONNECT, INPUT, BILLING, EXTRACT, STORE }

    /** The parts of a save that wait for something else. Each is printed as {@code <name>_ms}, 0 when it did not run. */
    public enum Step {
        /** Reading the storage connection and refreshing its token. */
        CONNECT,
        /** Reserving quota, including the wait for another save of the page. */
        RESERVE,
        /** Reading and writing the recipe cache. */
        CACHE,
        /** Loading the page, with Jev's URL check before markdown.new. */
        PAGE,
        /** Every Gemini and Jev call. */
        MODEL,
        /** Looking for existing files of the page and reading them. */
        STORAGE_FIND,
        STORAGE_WRITE,
        /** Spending or returning the reserved quota. */
        SETTLE
    }

    private static final ScopedValue<SaveEvent> CURRENT = ScopedValue.newInstance();
    private static final Set<String> CALLER_OR_PAGE = Set.of("quota_denied", "storage_not_connected", "storage_rejected",
            "fetch_failed", "extraction_failed", "invalid_request", "save_in_progress");
    private static final Set<String> GOOD = Set.of("saved", "unchanged", "not_recipe");

    private final String endpoint;
    private final long startNanos = System.nanoTime();
    private final long[] stepNanos = new long[Step.values().length];
    private Phase phase = Phase.CONNECT;
    private String outcome;
    private String errorClass;
    private String cache;
    private boolean cacheWriteFailed;
    private String pageSource;
    private String screen;
    private String strategyFirst;
    private String strategyFinal;
    private String strategyBy;
    private int adaptiveRetries;
    private String validation;
    private int recipesDropped;
    private int recipes;
    private int modelCalls;
    private int tokensIn;
    private int tokensOut;

    private SaveEvent(String endpoint) {
        this.endpoint = endpoint;
    }

    /** Runs one save and prints its event. */
    public static <T, X extends Throwable> T record(String endpoint, ScopedValue.CallableOp<T, X> save) throws X {
        SaveEvent event = new SaveEvent(endpoint);
        try {
            return ScopedValue.where(CURRENT, event).call(save);
        } catch (Throwable t) {
            event.failed(t);
            throw t;
        } finally {
            event.print();
        }
    }

    /** The save in progress; outside a save, a throwaway that is never printed. */
    public static SaveEvent current() {
        return CURRENT.isBound() ? CURRENT.get() : new SaveEvent("none");
    }

    /** Runs one part of the save and adds the time it took, also when it throws. */
    public <T, X extends Throwable> T time(Step step, ScopedValue.CallableOp<T, X> part) throws X {
        long start = System.nanoTime();
        try {
            return part.call();
        } finally {
            stepNanos[step.ordinal()] += System.nanoTime() - start;
        }
    }

    public void phase(Phase next) {
        phase = next;
    }

    /** {@code saved}, {@code unchanged}, {@code not_recipe} or {@code empty_result} (a recipe page, but no recipe). */
    public void outcome(String value, int recipeCount) {
        // The model saw a recipe but gave none, or none passed validation: the user loses a recipe, unlike on a page without one
        outcome = "not_recipe".equals(value) && ("failed".equals(validation) || "empty".equals(validation))
                ? "empty_result" : value;
        recipes = recipeCount;
    }

    /** {@code hit_fresh}, {@code hit_unchanged}, {@code refreshed}, {@code stale_served}, {@code lookup_failed}, {@code disabled}. */
    public void cache(String value) {
        cache = value;
    }

    /** No entry was found: a miss, unless the lookup itself failed or the cache is off. */
    public void cacheMiss() {
        if (cache == null) {
            cache = "miss";
        }
    }

    public void cacheWriteFailed() {
        cacheWriteFailed = true;
    }

    /** {@code provided}, {@code direct}, {@code direct_unchecked}, {@code markdown_new} or {@code description}. */
    public void pageSource(String value) {
        pageSource = value;
    }

    /** The Jev screen: {@code use}, {@code not_recipe}, {@code undecided}, {@code error} or {@code disabled}. */
    public void screen(String value) {
        screen = value;
    }

    /** @param by {@code jev} or {@code cascade} */
    public void cleaned(Strategy strategy, String by) {
        strategyFirst = strategy.name();
        strategyFinal = strategy.name();
        strategyBy = by;
    }

    public void adaptiveRetry(Strategy strategy) {
        strategyFinal = strategy.name();
        adaptiveRetries++;
        validation = null; // belongs to the previous cleaning
        recipesDropped = 0;
    }

    /** Markdown is not cleaned. */
    public void markdown() {
        strategyFirst = "MARKDOWN";
        strategyFinal = "MARKDOWN";
        strategyBy = "none";
    }

    /** {@code first_pass}, {@code after_feedback}, {@code partial}, {@code failed}, {@code flipped}, {@code empty} or
     * {@code skipped}. */
    public void validation(String value, int dropped) {
        validation = value;
        recipesDropped = dropped;
    }

    void modelCall(int in, int out, long nanos) {
        stepNanos[Step.MODEL.ordinal()] += nanos;
        modelCalls++;
        tokensIn += in;
        tokensOut += out;
    }

    private void failed(Throwable t) {
        errorClass = t.getClass().getSimpleName();
        outcome = switch (t) {
            case EntitlementException _ -> "quota_denied";
            case StorageNotConnectedException _ -> "storage_not_connected";
            case UserNotFoundException _ -> "storage_not_connected";
            case SaveInProgressException _ -> "save_in_progress";
            case DatabaseUnavailableException _ -> "database_unavailable";
            case UrlFetchException _ -> "fetch_failed";
            case ExtractionFailedException _ -> "extraction_failed";
            case ClientException _ when phase == Phase.EXTRACT -> "model_error";
            case IOException _ when phase == Phase.EXTRACT -> "fetch_failed";
            default -> switch (phase) {
                case STORE, CONNECT -> storageOutcome(t);
                case INPUT -> "invalid_request";
                default -> "error";
            };
        };
    }

    /** Access revoked, a full disk or a deleted folder is for the user to fix; anything else may be ours. */
    private static String storageOutcome(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof RestClientResponseException http) {
                return switch (http.getStatusCode().value()) {
                    case 401 -> "storage_not_connected";
                    case 403, 404, 409 -> "storage_rejected";
                    default -> "storage_error";
                };
            }
        }
        return "storage_error";
    }

    private void print() {
        String result = outcome == null ? "error" : outcome;
        ObjectNode event = UsageLog.event("save")
                .put("endpoint", endpoint)
                .put("outcome", result)
                .put("cache", cache == null ? "none" : cache)
                .put("cache_write_failed", cacheWriteFailed)
                .put("page_source", pageSource == null ? "none" : pageSource)
                .put("screen", screen == null ? "none" : screen)
                .put("strategy_first", strategyFirst == null ? "none" : strategyFirst)
                .put("strategy_final", strategyFinal == null ? "none" : strategyFinal)
                .put("strategy_by", strategyBy == null ? "none" : strategyBy)
                .put("adaptive_retries", adaptiveRetries)
                .put("validation", validation == null ? "none" : validation)
                .put("recipes", recipes)
                .put("recipes_dropped", recipesDropped)
                .put("model_calls", modelCalls)
                .put("tokens_in", tokensIn)
                .put("tokens_out", tokensOut)
                .put("duration_ms", (System.nanoTime() - startNanos) / 1_000_000);
        for (Step step : Step.values()) {
            event.put(step.name().toLowerCase(Locale.ROOT) + "_ms", stepNanos[step.ordinal()] / 1_000_000);
        }
        if (errorClass != null) {
            event.put("error_class", errorClass);
        }
        UsageLog.print(event, GOOD.contains(result) ? UsageLog.INFO
                : CALLER_OR_PAGE.contains(result) ? UsageLog.WARNING : UsageLog.ERROR);
    }
}
