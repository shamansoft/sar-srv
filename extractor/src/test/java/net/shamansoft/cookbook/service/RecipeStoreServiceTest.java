package net.shamansoft.cookbook.service;

import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.ParameterizedTest;
import net.shamansoft.cookbook.usage.SaveEvent;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.system.CapturedOutput;
import net.shamansoft.cookbook.repository.RecipeRepository;
import net.shamansoft.cookbook.repository.firestore.model.StoredRecipe;
import net.shamansoft.recipe.model.Ingredient;
import net.shamansoft.recipe.model.Instruction;
import net.shamansoft.recipe.model.Recipe;
import net.shamansoft.recipe.model.RecipeMetadata;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RecipeStoreServiceTest {

    @Mock
    private RecipeRepository repository;

    private ObjectMapper objectMapper;
    private RecipeStoreService recipeStoreService;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        recipeStoreService = new RecipeStoreService(repository, objectMapper);

        // Leave enabled=false (default) unless individual test sets it
        ReflectionTestUtils.setField(recipeStoreService, "lookupTimeoutMs", 500);
        ReflectionTestUtils.setField(recipeStoreService, "saveTimeoutMs", 500);
        ReflectionTestUtils.setField(recipeStoreService, "countTimeoutMs", 500);
    }

    // ---- findCachedRecipes --------------------------------------------------

    @Test
    @DisplayName("findCachedRecipes: returns empty when disabled")
    void findCached_returnsEmptyWhenDisabled() {
        // enabled is false by default
        Optional<RecipeStoreService.CachedRecipes> result =
                recipeStoreService.findCachedRecipes("hash-123");

        assertThat(result).isEmpty();
        verify(repository, never()).findByUrlKey(any());
    }

    @Test
    @DisplayName("findCachedRecipes: returns empty for null hash")
    void findCached_returnsEmptyForNullHash() {
        enableStore();
        Optional<RecipeStoreService.CachedRecipes> result =
                recipeStoreService.findCachedRecipes(null);

        assertThat(result).isEmpty();
        verify(repository, never()).findByUrlKey(any());
    }

    @Test
    @DisplayName("findCachedRecipes: returns empty for blank hash")
    void findCached_returnsEmptyForBlankHash() {
        enableStore();
        Optional<RecipeStoreService.CachedRecipes> result =
                recipeStoreService.findCachedRecipes("   ");

        assertThat(result).isEmpty();
    }

    @Test
    @DisplayName("findCachedRecipes: returns empty when repository has no entry")
    void findCached_returnsEmptyOnCacheMiss() {
        enableStore();
        when(repository.findByUrlKey("hash-miss"))
                .thenReturn(CompletableFuture.completedFuture(Optional.empty()));

        Optional<RecipeStoreService.CachedRecipes> result =
                recipeStoreService.findCachedRecipes("hash-miss");

        assertThat(result).isEmpty();
    }

    @Test
    @DisplayName("findCachedRecipes: returns valid CachedRecipes for valid stored recipe")
    void findCached_returnsValidRecipesOnHit() throws Exception {
        enableStore();
        Recipe recipe = createTestRecipe("Pasta");
        String json = objectMapper.writeValueAsString(List.of(recipe));

        StoredRecipe stored = StoredRecipe.builder()
                .contentHash("hash-valid")
                .sourceUrl("https://example.com")
                .recipesJson(json)
                .isValid(true)
                .createdAt(Instant.now())
                .lastUpdatedAt(Instant.now())
                .version(0L)
                .build();

        when(repository.findByUrlKey("hash-valid"))
                .thenReturn(CompletableFuture.completedFuture(Optional.of(stored)));

        Optional<RecipeStoreService.CachedRecipes> result =
                recipeStoreService.findCachedRecipes("hash-valid");

        assertThat(result).isPresent();
        assertThat(result.get().valid()).isTrue();
        assertThat(result.get().recipes()).hasSize(1);
    }

    @Test
    @DisplayName("findCachedRecipes: returns invalid CachedRecipes for invalid stored recipe")
    void findCached_returnsInvalidMarkerOnInvalidHit() {
        enableStore();
        StoredRecipe stored = StoredRecipe.builder()
                .contentHash("hash-invalid")
                .sourceUrl("https://example.com")
                .recipesJson(null)
                .isValid(false)
                .createdAt(Instant.now())
                .lastUpdatedAt(Instant.now())
                .version(0L)
                .build();

        when(repository.findByUrlKey("hash-invalid"))
                .thenReturn(CompletableFuture.completedFuture(Optional.of(stored)));

        Optional<RecipeStoreService.CachedRecipes> result =
                recipeStoreService.findCachedRecipes("hash-invalid");

        assertThat(result).isPresent();
        assertThat(result.get().valid()).isFalse();
        assertThat(result.get().recipes()).isEmpty();
    }

    @Test
    @DisplayName("findCachedRecipes: returns empty when repository throws")
    void findCached_returnsEmptyOnRepositoryError() {
        enableStore();
        CompletableFuture<Optional<StoredRecipe>> failedFuture = new CompletableFuture<>();
        failedFuture.completeExceptionally(new RuntimeException("Firestore error"));
        when(repository.findByUrlKey("hash-err")).thenReturn(failedFuture);

        Optional<RecipeStoreService.CachedRecipes> result =
                recipeStoreService.findCachedRecipes("hash-err");

        assertThat(result).isEmpty();
    }

    // ---- storeValidRecipes --------------------------------------------------

    @Test
    @DisplayName("storeValidRecipes: skips when disabled")
    void storeValid_skipsWhenDisabled() {
        recipeStoreService.storeValidRecipes("hash", "url", List.of(createTestRecipe("R")), "fp", Instant.now());

        verify(repository, never()).save(any());
    }

    @Test
    @DisplayName("storeValidRecipes: saves serialized recipe JSON when enabled")
    void storeValid_savesWhenEnabled() {
        enableStore();
        when(repository.save(any(StoredRecipe.class)))
                .thenReturn(CompletableFuture.completedFuture(null));

        recipeStoreService.storeValidRecipes("hash-store", "https://example.com",
                List.of(createTestRecipe("Cake")), "fp", Instant.now());

        verify(repository).save(any(StoredRecipe.class));
    }

    // ---- storeInvalidRecipe -------------------------------------------------

    @Test
    @DisplayName("storeInvalidRecipe: skips when disabled")
    void storeInvalid_skipsWhenDisabled() {
        recipeStoreService.storeInvalidRecipe("hash", "url", "fp", Instant.now());

        verify(repository, never()).save(any());
    }

    @Test
    @DisplayName("storeInvalidRecipe: saves invalid marker when enabled")
    void storeInvalid_savesMarkerWhenEnabled() {
        enableStore();
        when(repository.save(any(StoredRecipe.class)))
                .thenReturn(CompletableFuture.completedFuture(null));

        recipeStoreService.storeInvalidRecipe("hash-inv", "https://example.com", "fp", Instant.now());

        verify(repository).save(any(StoredRecipe.class));
    }

    // ---- getCacheSize -------------------------------------------------------

    @Test
    @DisplayName("getCacheSize: returns 0 when disabled")
    void getCacheSize_returnsZeroWhenDisabled() {
        long size = recipeStoreService.getCacheSize();

        assertThat(size).isEqualTo(0L);
        verify(repository, never()).count();
    }

    @Test
    @DisplayName("getCacheSize: returns count from repository when enabled")
    void getCacheSize_returnsRepositoryCount() {
        enableStore();
        when(repository.count()).thenReturn(CompletableFuture.completedFuture(42L));

        long size = recipeStoreService.getCacheSize();

        assertThat(size).isEqualTo(42L);
    }

    @Test
    @DisplayName("getCacheSize: returns 0 when repository throws")
    void getCacheSize_returnsZeroOnError() {
        enableStore();
        CompletableFuture<Long> failed = new CompletableFuture<>();
        failed.completeExceptionally(new RuntimeException("Firestore error"));
        when(repository.count()).thenReturn(failed);

        long size = recipeStoreService.getCacheSize();

        assertThat(size).isEqualTo(0L);
    }

    @Test
    @DisplayName("findCachedRecipes: returns empty on timeout")
    void findCached_returnsEmptyOnTimeout() {
        enableStore();
        CompletableFuture<Optional<StoredRecipe>> neverCompletes = new CompletableFuture<>();
        when(repository.findByUrlKey("hash-timeout")).thenReturn(neverCompletes);

        Optional<RecipeStoreService.CachedRecipes> result =
                recipeStoreService.findCachedRecipes("hash-timeout");

        assertThat(result).isEmpty();
    }

    @Test
    @DisplayName("storeEntry: handles timeout gracefully")
    void storeRecipe_handlesTimeoutGracefully() {
        enableStore();
        CompletableFuture<Void> neverCompletes = new CompletableFuture<>();
        when(repository.save(any(StoredRecipe.class))).thenReturn(neverCompletes);

        recipeStoreService.storeValidRecipes("hash-timeout", "https://example.com",
                List.of(createTestRecipe("Recipe")), "fp", Instant.now());

        verify(repository).save(any(StoredRecipe.class));
    }

    @Test
    @DisplayName("getCacheSize: returns 0 on timeout")
    void getCacheSize_returnsZeroOnTimeout() {
        enableStore();
        CompletableFuture<Long> neverCompletes = new CompletableFuture<>();
        when(repository.count()).thenReturn(neverCompletes);

        long size = recipeStoreService.getCacheSize();

        assertThat(size).isEqualTo(0L);
    }

    // ---- CachedRecipes record -----------------------------------------------

    @Test
    @DisplayName("CachedRecipes.valid wraps recipe list")
    void cachedRecipes_validFactory() {
        List<Recipe> recipes = List.of(createTestRecipe("R"));
        RecipeStoreService.CachedRecipes cached = RecipeStoreService.CachedRecipes.valid(recipes, null, null);

        assertThat(cached.valid()).isTrue();
        assertThat(cached.recipes()).hasSize(1);
    }

    @Test
    @DisplayName("CachedRecipes.invalid returns empty list")
    void cachedRecipes_invalidFactory() {
        RecipeStoreService.CachedRecipes cached = RecipeStoreService.CachedRecipes.invalid(null, null);

        assertThat(cached.valid()).isFalse();
        assertThat(cached.recipes()).isEmpty();
    }

    // ---- page fingerprint and extractedAt -----------------------------------

    private static final Instant NOW = Instant.parse("2026-12-08T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    @Test
    @DisplayName("CachedRecipes.isFresh: less than three calendar months old (UTC)")
    void cachedRecipes_isFreshBoundary() {
        Instant threeMonthsAgo = Instant.parse("2026-09-08T12:00:00Z");

        assertThat(RecipeStoreService.CachedRecipes.invalid(null, threeMonthsAgo.plusMillis(1)).isFresh(CLOCK)).isTrue();
        assertThat(RecipeStoreService.CachedRecipes.invalid(null, threeMonthsAgo).isFresh(CLOCK)).isFalse();
        assertThat(RecipeStoreService.CachedRecipes.invalid(null, threeMonthsAgo.minusSeconds(1)).isFresh(CLOCK)).isFalse();
        assertThat(RecipeStoreService.CachedRecipes.invalid(null, null).isFresh(CLOCK)).isFalse();
    }

    @Test
    @DisplayName("CachedRecipes.isFresh: calendar months, not 90 days")
    void cachedRecipes_isFreshUsesCalendarMonths() {
        // 2026-03-31 minus three months is 2025-12-31 (92 days earlier)
        Clock endOfMarch = Clock.fixed(Instant.parse("2026-03-31T00:00:00Z"), ZoneOffset.UTC);

        assertThat(RecipeStoreService.CachedRecipes.invalid(null, Instant.parse("2025-12-31T00:00:01Z"))
                .isFresh(endOfMarch)).isTrue();
        assertThat(RecipeStoreService.CachedRecipes.invalid(null, Instant.parse("2025-12-31T00:00:00Z"))
                .isFresh(endOfMarch)).isFalse();
    }

    @Test
    @DisplayName("CachedRecipes.isFresh: expiry is extractedAt plus three months, clamped at month end")
    void cachedRecipes_isFreshMonthEnd() {
        // 2026-08-31 + 3 months = 2026-11-30 (clamped); now minus three months would give 2026-08-30 instead
        RecipeStoreService.CachedRecipes entry =
                RecipeStoreService.CachedRecipes.invalid(null, Instant.parse("2026-08-31T12:00:00Z"));

        assertThat(entry.isFresh(Clock.fixed(Instant.parse("2026-11-30T12:00:00Z"), ZoneOffset.UTC))).isFalse();
        assertThat(entry.isFresh(Clock.fixed(Instant.parse("2026-11-30T11:59:59Z"), ZoneOffset.UTC))).isTrue();
    }

    @Test
    @DisplayName("CachedRecipes.matches: only an equal, non-null fingerprint matches")
    void cachedRecipes_matches() {
        assertThat(RecipeStoreService.CachedRecipes.invalid("fp", null).matches("fp")).isTrue();
        assertThat(RecipeStoreService.CachedRecipes.invalid("fp", null).matches("other")).isFalse();
        assertThat(RecipeStoreService.CachedRecipes.invalid(null, null).matches(null)).isFalse();
    }

    @Test
    @DisplayName("findCachedRecipes: carries the entry's fingerprint and extractedAt")
    void findCached_carriesFingerprintAndExtractedAt() {
        enableStore();
        Instant extractedAt = Instant.parse("2026-11-01T00:00:00Z");
        StoredRecipe stored = StoredRecipe.builder()
                .contentHash("key").isValid(false)
                .pageFingerprint("fp-1").extractedAt(extractedAt)
                .createdAt(Instant.parse("2026-01-01T00:00:00Z"))
                .lastUpdatedAt(Instant.parse("2026-02-01T00:00:00Z"))
                .build();
        when(repository.findByUrlKey("key")).thenReturn(CompletableFuture.completedFuture(Optional.of(stored)));

        RecipeStoreService.CachedRecipes cached = recipeStoreService.findCachedRecipes("key").orElseThrow();

        assertThat(cached.pageFingerprint()).isEqualTo("fp-1");
        assertThat(cached.extractedAt()).isEqualTo(extractedAt);
    }

    @Test
    @DisplayName("findCachedRecipes: a legacy entry falls back to lastUpdatedAt, then createdAt")
    void findCached_legacyEntryFallsBack() {
        enableStore();
        Instant created = Instant.parse("2026-01-01T00:00:00Z");
        Instant updated = Instant.parse("2026-02-01T00:00:00Z");
        StoredRecipe withUpdate = StoredRecipe.builder().contentHash("a").isValid(false)
                .createdAt(created).lastUpdatedAt(updated).build();
        StoredRecipe createdOnly = StoredRecipe.builder().contentHash("b").isValid(true).recipesJson("[{}]")
                .createdAt(created).build();
        StoredRecipe noDates = StoredRecipe.builder().contentHash("c").isValid(false).build();
        when(repository.findByUrlKey("a")).thenReturn(CompletableFuture.completedFuture(Optional.of(withUpdate)));
        when(repository.findByUrlKey("b")).thenReturn(CompletableFuture.completedFuture(Optional.of(createdOnly)));
        when(repository.findByUrlKey("c")).thenReturn(CompletableFuture.completedFuture(Optional.of(noDates)));

        assertThat(recipeStoreService.findCachedRecipes("a").orElseThrow().extractedAt()).isEqualTo(updated);
        assertThat(recipeStoreService.findCachedRecipes("b").orElseThrow().extractedAt()).isEqualTo(created);
        RecipeStoreService.CachedRecipes unknown = recipeStoreService.findCachedRecipes("c").orElseThrow();
        assertThat(unknown.extractedAt()).isNull();
        assertThat(unknown.pageFingerprint()).isNull();
    }

    @Test
    @DisplayName("storeValidRecipes / storeInvalidRecipe: persist the fingerprint and extractedAt")
    void store_persistsFingerprintAndExtractedAt() {
        enableStore();
        when(repository.save(any(StoredRecipe.class))).thenReturn(CompletableFuture.completedFuture(null));
        ArgumentCaptor<StoredRecipe> saved = ArgumentCaptor.forClass(StoredRecipe.class);

        recipeStoreService.storeValidRecipes("k1", "https://example.com/1", List.of(createTestRecipe("R")),
                "fp-valid", NOW);
        recipeStoreService.storeInvalidRecipe("k2", "https://example.com/2", "fp-invalid", NOW.minusSeconds(5));

        verify(repository, org.mockito.Mockito.times(2)).save(saved.capture());
        assertThat(saved.getAllValues().get(0).getPageFingerprint()).isEqualTo("fp-valid");
        assertThat(saved.getAllValues().get(0).getExtractedAt()).isEqualTo(NOW);
        assertThat(saved.getAllValues().get(0).getContentHash()).isEqualTo("k1");
        assertThat(saved.getAllValues().get(1).getPageFingerprint()).isEqualTo("fp-invalid");
        assertThat(saved.getAllValues().get(1).getExtractedAt()).isEqualTo(NOW.minusSeconds(5));
        assertThat(saved.getAllValues().get(1).isValid()).isFalse();
    }

    @Test
    @DisplayName("StoredRecipe.withUpdatedVersion keeps the fingerprint and extractedAt")
    void storedRecipe_withUpdatedVersionKeepsNewFields() {
        StoredRecipe stored = StoredRecipe.builder().contentHash("k").pageFingerprint("fp").extractedAt(NOW)
                .version(1L).build();

        StoredRecipe updated = stored.withUpdatedVersion();

        assertThat(updated.getPageFingerprint()).isEqualTo("fp");
        assertThat(updated.getExtractedAt()).isEqualTo(NOW);
        assertThat(updated.effectiveExtractedAt()).isEqualTo(NOW);
        assertThat(updated.getVersion()).isEqualTo(2L);
    }

    // ---- helpers ------------------------------------------------------------

    private void enableStore() {
        ReflectionTestUtils.setField(recipeStoreService, "enabled", true);
    }

    private Recipe createTestRecipe(String title) {
        return new Recipe(
                true, "1.0.0", "1.0.0",
                new RecipeMetadata(title, "https://example.com", null, null, LocalDate.now(),
                        null, null, 4, null, null, null, null, null),
                "Description",
                List.of(new Ingredient("flour", "1", "cup", null, false, null, "main")),
                null,
                List.of(new Instruction(1, "Mix", null, null, null)),
                null, null, null);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "[]", "null", "[null]", "{not json", "[{\"metadata\": 5}]"})
    @DisplayName("findCachedRecipes: a valid entry without a readable recipe counts as a miss")
    void findCached_validEntryWithoutRecipesIsAMiss(String json) {
        enableStore();
        StoredRecipe stored = StoredRecipe.builder()
                .contentHash("hash-empty").recipesJson(json).isValid(true)
                .createdAt(Instant.now()).lastUpdatedAt(Instant.now()).version(0L).build();
        when(repository.findByUrlKey("hash-empty"))
                .thenReturn(CompletableFuture.completedFuture(Optional.of(stored)));

        assertThat(recipeStoreService.findCachedRecipes("hash-empty")).isEmpty();
    }

    @Test
    @DisplayName("storeValidRecipes: never caches an empty list")
    void storeValid_skipsEmptyList() {
        enableStore();

        recipeStoreService.storeValidRecipes("hash", "https://example.com", List.of(), "fp", Instant.now());

        verify(repository, never()).save(any());
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    @DisplayName("a lookup that times out and a write that fails show in the save event, not as a plain miss")
    void failuresReachTheSaveEvent(CapturedOutput output) {
        enableStore();
        ReflectionTestUtils.setField(recipeStoreService, "lookupTimeoutMs", 20);
        when(repository.findByUrlKey("k")).thenReturn(new CompletableFuture<>());
        when(repository.save(any())).thenReturn(CompletableFuture.failedFuture(new RuntimeException("down")));

        SaveEvent.record("page", () -> {
            recipeStoreService.findCachedRecipes("k");
            SaveEvent.current().cacheMiss();
            recipeStoreService.storeInvalidRecipe("k", "https://a.example", "fp", java.time.Instant.now());
            return null;
        });

        assertThat(output.getOut()).contains("\"cache\":\"lookup_failed\"", "\"cache_write_failed\":true");
    }
}
