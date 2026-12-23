package net.shamansoft.cookbook.service;

import java.util.concurrent.atomic.AtomicBoolean;
import net.shamansoft.cookbook.usage.SaveEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.shamansoft.cookbook.repository.RecipeRepository;
import net.shamansoft.cookbook.repository.firestore.model.StoredRecipe;
import net.shamansoft.recipe.model.Recipe;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.Period;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

@Service
@RequiredArgsConstructor
@Slf4j
public class RecipeStoreService {

    private final RecipeRepository repository;
    private final ObjectMapper objectMapper;

    @Value("${recipe.store.enabled:false}")
    private boolean enabled = false;
    @Value("${recipe.store.timeout.lookup-ms:200}")
    private int lookupTimeoutMs;
    @Value("${recipe.store.timeout.save-ms:5000}")
    private int saveTimeoutMs;
    @Value("${recipe.store.timeout.count-ms:1000}")
    private int countTimeoutMs;

    /** How long an entry is reused without checking the page: three calendar months, in UTC. */
    static final Period MAX_UNCHECKED_AGE = Period.ofMonths(3);

    /**
     * Result of a cache lookup. Either a valid list of recipes or an invalid (non-recipe) marker, with the
     * fingerprint of the page the entry was extracted from (null for older entries) and when that extraction ran
     * (null when unknown; see {@link StoredRecipe#effectiveExtractedAt()}).
     */
    public record CachedRecipes(boolean valid, List<Recipe> recipes, String pageFingerprint, Instant extractedAt) {
        public static CachedRecipes valid(List<Recipe> recipes, String pageFingerprint, Instant extractedAt) {
            return new CachedRecipes(true, recipes, pageFingerprint, extractedAt);
        }

        public static CachedRecipes invalid(String pageFingerprint, Instant extractedAt) {
            return new CachedRecipes(false, List.of(), pageFingerprint, extractedAt);
        }

        /** True when this entry was extracted from a page with the given fingerprint. */
        public boolean matches(String fingerprint) {
            return pageFingerprint != null && pageFingerprint.equals(fingerprint);
        }

        /**
         * True while now is before the entry's expiry: {@code extractedAt} plus {@link #MAX_UNCHECKED_AGE}, in UTC
         * calendar months (2026-08-31 expires on 2026-11-30, the clamped anniversary). An unknown extraction time is
         * never fresh.
         */
        public boolean isFresh(Clock clock) {
            if (extractedAt == null) {
                return false;
            }
            Instant expiry = extractedAt.atZone(ZoneOffset.UTC).plus(MAX_UNCHECKED_AGE).toInstant();
            return clock.instant().isBefore(expiry);
        }
    }

    /**
     * Looks up cached recipes by URL key.
     *
     * @return present with {@link CachedRecipes} if the URL was previously processed,
     *         empty if not cached or if a valid entry holds no readable recipe (triggers fresh extraction)
     */
    public Optional<CachedRecipes> findCachedRecipes(String urlKey) {
        if (urlKey == null || urlKey.isEmpty()) {
            log.debug("URL key is null or empty, skipping cache lookup");
            return Optional.empty();
        }

        if (!enabled) {
            SaveEvent.current().cache("disabled");
            log.debug("Recipe store is disabled, skipping cache lookup for URL key: {}", urlKey);
            return Optional.empty();
        }

        log.debug("Looking up stored recipe for URL key: {}", urlKey);

        // Set on the lookup's own threads, reported on this one: SaveEvent belongs to the request thread
        AtomicBoolean failed = new AtomicBoolean();
        try {
            return repository.findByUrlKey(urlKey)
                    .handle((result, throwable) -> {
                        if (throwable != null) {
                            failed.set(true);
                            log.error("Error retrieving stored recipe for URL key {}: {}", urlKey, throwable.getMessage(), throwable);
                            return Optional.<CachedRecipes>empty();
                        }

                        if (result.isEmpty()) {
                            log.debug("No stored recipe found for URL key: {}", urlKey);
                            return Optional.<CachedRecipes>empty();
                        }

                        StoredRecipe stored = result.get();
                        log.debug("Found stored recipe for URL key: {}", urlKey);
                        return toCachedRecipes(stored);
                    })
                    .orTimeout(lookupTimeoutMs, TimeUnit.MILLISECONDS)
                    .exceptionally(throwable -> {
                        failed.set(true);
                        log.warn("Cache lookup timed out or failed for URL key {}: {}", urlKey, throwable.getMessage());
                        return Optional.empty();
                    })
                    .join();
        } catch (Exception e) {
            failed.set(true);
            log.warn("Cache lookup failed for URL key {}: {}", urlKey, e.getMessage());
            return Optional.empty();
        } finally {
            if (failed.get()) {
                SaveEvent.current().cache("lookup_failed");
            }
        }
    }

    /**
     * Caches a not-a-recipe verdict, replacing any entry for the URL key.
     *
     * @param pageFingerprint fingerprint of the page the verdict came from ({@link PageFingerprintService})
     * @param extractedAt     when the extraction ran
     */
    public void storeInvalidRecipe(String urlKey, String url, String pageFingerprint, Instant extractedAt) {
        storeEntry(urlKey, url, null, false, pageFingerprint, extractedAt);
    }

    /**
     * Serializes and caches a list of recipes as JSON, replacing any entry for the URL key.
     *
     * @param pageFingerprint fingerprint of the page the recipes came from ({@link PageFingerprintService})
     * @param extractedAt     when the extraction ran
     */
    public void storeValidRecipes(String urlKey, String url, List<Recipe> recipes, String pageFingerprint,
                                  Instant extractedAt) {
        if (recipes.isEmpty()) {
            log.warn("No recipes to cache for URL key: {}", urlKey);
            return;
        }
        String json = serializeRecipes(recipes);
        if (json != null) {
            storeEntry(urlKey, url, json, true, pageFingerprint, extractedAt);
        } else if (enabled) {
            SaveEvent.current().cacheWriteFailed();
        }
    }

    void storeEntry(String urlKey, String url, String recipesJson, boolean isValid,
                             String pageFingerprint, Instant extractedAt) {
        if (!enabled) {
            log.debug("Recipe store is disabled, skipping cache store for URL key: {}", urlKey);
            return;
        }

        log.debug("Caching recipe for URL key: {}", urlKey);

        StoredRecipe recipe = StoredRecipe.builder()
                .contentHash(urlKey)
                .sourceUrl(url)
                .recipesJson(recipesJson)
                .isValid(isValid)
                .createdAt(Instant.now())
                .lastUpdatedAt(Instant.now())
                .pageFingerprint(pageFingerprint)
                .extractedAt(extractedAt)
                .version(0L)
                .build();

        AtomicBoolean failed = new AtomicBoolean();
        try {
            repository.save(recipe)
                    .handle((result, throwable) -> {
                        if (throwable != null) {
                            failed.set(true);
                            log.error("Error storing recipe for URL key {}: {}", urlKey, throwable.getMessage(), throwable);
                        } else {
                            log.debug("Successfully stored recipe for URL key: {}", urlKey);
                        }
                        return (Void) null;
                    })
                    .orTimeout(saveTimeoutMs, TimeUnit.MILLISECONDS)
                    .handle((result, throwable) -> {
                        if (throwable != null) {
                            failed.set(true);
                            log.warn("Cache save timed out or failed for URL key {}: {}", urlKey, throwable.getMessage());
                        }
                        return (Void) null;
                    })
                    .join();
        } catch (Exception e) {
            failed.set(true);
            log.warn("Cache save failed for URL key {}: {}", urlKey, e.getMessage(), e);
        } finally {
            if (failed.get()) {
                SaveEvent.current().cacheWriteFailed();
            }
        }
    }

    public long getCacheSize() {
        if (!enabled) {
            log.debug("Recipe store is disabled, returning size 0");
            return 0L;
        }

        try {
            return repository.count()
                    .handle((result, throwable) -> {
                        if (throwable != null) {
                            log.error("Error getting store size: {}", throwable.getMessage(), throwable);
                            return 0L;
                        }
                        return result;
                    })
                    .orTimeout(countTimeoutMs, TimeUnit.MILLISECONDS)
                    .exceptionally(throwable -> {
                        log.warn("Cache size check timed out or failed: {}", throwable.getMessage());
                        return 0L;
                    })
                    .join();
        } catch (Exception e) {
            log.warn("Cache size check failed: {}", e.getMessage());
            return 0L;
        }
    }

    private Optional<CachedRecipes> toCachedRecipes(StoredRecipe stored) {
        if (!stored.isValid()) {
            return Optional.of(CachedRecipes.invalid(stored.getPageFingerprint(), stored.effectiveExtractedAt()));
        }
        List<Recipe> recipes = deserializeRecipes(stored.getRecipesJson());
        if (recipes.isEmpty()) {
            log.warn("Cached entry holds no readable recipe, treating it as a miss. URL key: {}", stored.getContentHash());
            return Optional.empty();
        }
        return Optional.of(CachedRecipes.valid(recipes, stored.getPageFingerprint(), stored.effectiveExtractedAt()));
    }

    private String serializeRecipes(List<Recipe> recipes) {
        try {
            return objectMapper.writeValueAsString(recipes);
        } catch (Exception e) {
            log.error("Failed to serialize recipes to JSON: {}", e.getMessage(), e);
            return null;
        }
    }

    private List<Recipe> deserializeRecipes(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return List.of(objectMapper.readValue(json, Recipe[].class));
        } catch (Exception e) {
            log.error("Failed to deserialize recipes from JSON: {}", e.getMessage(), e);
            return List.of();
        }
    }
}
