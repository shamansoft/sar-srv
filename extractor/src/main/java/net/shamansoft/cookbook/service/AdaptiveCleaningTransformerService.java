package net.shamansoft.cookbook.service;

import net.shamansoft.cookbook.usage.SaveEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.shamansoft.cookbook.html.HtmlCleaner;
import net.shamansoft.cookbook.html.strategy.Strategy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * Adaptive HTML cleaning transformer that implements a feedback loop between
 * the LLM and HTML cleaning strategies.
 *
 * <p>When the LLM returns {@code is_recipe=false} but with a high confidence that
 * the page might contain a recipe (i.e., {@code recipe_confidence >= threshold}),
 * this service retries with progressively less restrictive HTML cleaning strategies:
 * <pre>
 *   STRUCTURED_DATA (most restrictive)
 *     → SECTION_BASED
 *       → CONTENT_FILTER
 *         → FALLBACK (raw HTML, least restrictive)
 * </pre>
 *
 * <p>This solves the problem where over-aggressive cleaning removes the recipe content,
 * causing the LLM to incorrectly conclude the page has no recipe.
 *
 * <p>Before any Gemini call, {@link RecipePageScreen} (Jev) may pick the cleaning that still holds the whole
 * recipe, or rule out a recipe altogether. When it cannot decide, the cleaner's cascade picks as before.
 * Either way, the retry loop above still runs from the chosen strategy.
 *
 * <p>This service is {@link Primary} and owns the cleaning step.
 * It accepts <b>raw</b> (uncleaned) HTML and handles cleaning internally.
 * {@link ValidatingTransformerService} is used as the inner transformer for
 * validation + LLM retry logic on top of cleaned HTML.
 */
@Service
@Primary
@Slf4j
@RequiredArgsConstructor
public class AdaptiveCleaningTransformerService implements Transformer {

    private final ValidatingTransformerService innerTransformer;
    private final HtmlCleaner htmlCleaner;
    private final JsonLdFieldOverwriter jsonLdFields;
    private final CardSectionAssigner cardSections;
    private final RecipePageScreen pageScreen;

    @Value("${recipe.adaptive-cleaning.enabled:true}")
    private boolean enabled;

    @Value("${recipe.adaptive-cleaning.confidence-threshold:0.5}")
    private double confidenceThreshold;

    /**
     * Transforms raw HTML to Recipe objects using an adaptive cleaning strategy loop.
     *
     * <p>Accepts raw (uncleaned) HTML. Cleaning is performed internally by this service.
     *
     * @param rawHtml   raw HTML content (not pre-cleaned)
     * @param sourceUrl the source URL of the recipe
     * @return the transformed result; may contain multiple recipes. A "not a recipe" result is cacheable only if
     * every attempt's was
     */
    @Override
    public Response transform(String rawHtml, String sourceUrl) {
        HtmlCleaner.Results initial;
        switch (pageScreen.screen(rawHtml, sourceUrl)) {
            case RecipePageScreen.NotRecipe notRecipe -> {
                log.info("Jev found no recipe, skipping Gemini - URL: {}, {}", sourceUrl, notRecipe.judgement());
                return Response.notRecipeByScreen(notRecipe.recipeConfidence());
            }
            case RecipePageScreen.Use use -> {
                initial = use.cleaned();
                SaveEvent.current().cleaned(initial.strategyUsed(), "jev");
                log.info("HTML cleaning chosen by Jev - URL: {}, {}", sourceUrl, initial.metricsMessage());
            }
            case RecipePageScreen.Undecided undecided -> {
                // Initial clean using the full cascade (picks the best strategy)
                initial = htmlCleaner.process(rawHtml, sourceUrl);
                SaveEvent.current().cleaned(initial.strategyUsed(), "cascade");
                log.info("Initial HTML cleaning - URL: {}, {} ({})", sourceUrl, initial.metricsMessage(),
                        undecided.reason());
            }
        }

        Response result = extract(initial, sourceUrl);

        if (!enabled) {
            return result;
        }

        if (result.isRecipe()) {
            return result;
        }

        // If confidence is below threshold, LLM is sure it's not a recipe — no point retrying
        if (result.confidence() < confidenceThreshold) {
            log.debug("Confidence {:.2f} < threshold {:.2f} after {} strategy — not retrying",
                    result.confidence(), confidenceThreshold, initial.strategyUsed());
            return result;
        }

        // Adaptive retry: step through strategies in order, starting after the one already used
        List<Strategy> order = Strategy.ADAPTIVE_ORDER;
        int startIdx = order.indexOf(initial.strategyUsed()) + 1;

        for (int i = startIdx; i < order.size(); i++) {
            Strategy nextStrategy = order.get(i);

            log.info("Adaptive cleaning retry: confidence={:.2f} >= threshold={:.2f}, trying {} strategy for URL: {}",
                    result.confidence(), confidenceThreshold, nextStrategy, sourceUrl);

            boolean cacheable = result.cacheable();
            HtmlCleaner.Results retryClean = htmlCleaner.processWithStrategy(rawHtml, sourceUrl, nextStrategy);
            SaveEvent.current().adaptiveRetry(retryClean.strategyUsed());
            result = extract(retryClean, sourceUrl);

            if (result.isRecipe()) {
                log.info("Recipe found after {} strategy for URL: {}", nextStrategy, sourceUrl);
                return result;
            }
            if (!cacheable) {
                result = result.notCacheable();
            }

            if (result.confidence() < confidenceThreshold) {
                log.info("Confidence {:.2f} dropped below threshold after {} strategy — stopping",
                        result.confidence(), nextStrategy);
                return result;
            }
        }

        log.info("All {} cleaning strategies exhausted for URL: {}", Strategy.ADAPTIVE_ORDER.size(), sourceUrl);
        return result;
    }

    /** The model's answer for one cleaning, with what the JSON-LD and the recipe card fix in code applied. */
    private Response extract(HtmlCleaner.Results cleaned, String sourceUrl) {
        Response response = innerTransformer.transform(cleaned.cleanedHtml(), sourceUrl);
        return jsonLdFields.apply(cardSections.apply(response, cleaned, sourceUrl), cleaned, sourceUrl);
    }

    /**
     * Markdown has no HTML to clean (and the JSoup-based strategies would mangle it),
     * so it goes straight to the validating transformer.
     */
    @Override
    public Response transformMarkdown(String markdown, String sourceUrl) {
        SaveEvent.current().markdown();
        log.info("Skipping HTML cleaning for Markdown content - URL: {}, {} chars", sourceUrl, markdown.length());
        return innerTransformer.transformMarkdown(markdown, sourceUrl);
    }
}
