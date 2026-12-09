package net.shamansoft.cookbook.service;

import net.shamansoft.cookbook.html.HtmlExtractor;
import net.shamansoft.cookbook.html.PageContent;
import net.shamansoft.cookbook.service.gemini.GeminiRestTransformer;
import net.shamansoft.recipe.model.Ingredient;
import net.shamansoft.recipe.model.Instruction;
import net.shamansoft.recipe.model.Recipe;
import net.shamansoft.recipe.model.RecipeMetadata;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The extraction cache rules in {@link RecipeService#createOrGetCached}: page fingerprint match/mismatch when the
 * page is available, three-month freshness when it is not, for cached recipes and not-a-recipe verdicts alike.
 */
@ExtendWith(MockitoExtension.class)
class RecipeServiceExtractionCacheTest {

    private static final String URL = "https://example.com/pancakes";
    private static final String KEY = "url-key";
    private static final String HTML = "<html><body>pancakes</body></html>";
    private static final Instant NOW = Instant.parse("2026-12-08T12:00:00Z");
    /** Three calendar months before {@link #NOW}. */
    private static final Instant THREE_MONTHS_AGO = Instant.parse("2026-09-08T12:00:00Z");
    private static final Instant OLD_EXTRACTION = Instant.parse("2026-01-02T03:04:05Z");

    @Mock
    private UrlKeyService urlKeyService;
    @Mock
    private RecipeStoreService recipeStoreService;
    @Mock
    private Transformer transformer;
    @Mock
    private PageFingerprintService pageFingerprintService;
    @Mock
    private StorageProviderResolver storageProviderResolver;
    @Mock
    private StorageService storageService;
    @Mock
    private RecipeParser recipeParser;
    @Mock
    private RecipeMapper recipeMapper;
    @Mock
    private HtmlExtractor htmlExtractor;
    @Mock
    private Compressor compressor;
    @Mock
    private RecipeValidationService validationService;
    @Mock
    private GeminiRestTransformer geminiRestTransformer;
    @Mock
    private RecipePostProcessor postProcessor;

    private RecipeService service;
    private final AtomicInteger loads = new AtomicInteger();
    private final Recipe cachedRecipe = recipe("Cached pancakes");
    private final Recipe freshRecipe = recipe("Fresh pancakes");

    @BeforeEach
    void setUp() {
        service = new RecipeService(urlKeyService, storageProviderResolver, storageService, recipeStoreService,
                recipeParser, recipeMapper, htmlExtractor, compressor, transformer, validationService,
                geminiRestTransformer, postProcessor, pageFingerprintService, Clock.fixed(NOW, ZoneOffset.UTC));
        lenient().when(urlKeyService.generateUrlKey(URL)).thenReturn(KEY);
    }

    /** A request that carried the page (HTML from the extension). */
    private RecipeService.PageSource providedPage() {
        return new RecipeService.PageSource(true, () -> {
            loads.incrementAndGet();
            return PageContent.html(HTML);
        });
    }

    /** A URL-only request: the page is loaded only when needed. */
    private RecipeService.PageSource lazyPage() {
        return new RecipeService.PageSource(false, () -> {
            loads.incrementAndGet();
            return PageContent.html(HTML);
        });
    }

    private void cached(RecipeStoreService.CachedRecipes entry) {
        when(recipeStoreService.findCachedRecipes(KEY)).thenReturn(Optional.of(entry));
    }

    private void pageFingerprint(String fingerprint) {
        when(pageFingerprintService.fingerprint(PageContent.html(HTML))).thenReturn(fingerprint);
    }

    private void extractionReturns(Transformer.Response response) {
        when(transformer.transform(HTML, URL)).thenReturn(response);
    }

    @Nested
    @DisplayName("page content provided")
    class PageProvided {

        @Test
        @DisplayName("matching fingerprint reuses the entry without Gemini and keeps its extractedAt")
        void matchReuses() throws IOException {
            cached(RecipeStoreService.CachedRecipes.valid(List.of(cachedRecipe), "fp-same", OLD_EXTRACTION));
            pageFingerprint("fp-same");

            var result = service.createOrGetCached(URL, providedPage());

            assertThat(result.fromCache()).isTrue();
            assertThat(result.response().recipes()).containsExactly(cachedRecipe);
            assertThat(result.extractedAt()).isEqualTo(OLD_EXTRACTION);
            verify(transformer, never()).transform(anyString(), anyString());
            verify(recipeStoreService, never()).storeValidRecipes(any(), any(), any(), any(), any());
        }

        @Test
        @DisplayName("different fingerprint re-extracts and replaces the entry with the new fingerprint and now")
        void mismatchReExtracts() throws IOException {
            cached(RecipeStoreService.CachedRecipes.valid(List.of(cachedRecipe), "fp-old", NOW.minusSeconds(60)));
            pageFingerprint("fp-new");
            extractionReturns(Transformer.Response.recipe(freshRecipe));

            var result = service.createOrGetCached(URL, providedPage());

            assertThat(result.fromCache()).isFalse();
            assertThat(result.response().recipes()).containsExactly(freshRecipe);
            assertThat(result.extractedAt()).isEqualTo(NOW);
            verify(recipeStoreService).storeValidRecipes(KEY, URL, List.of(freshRecipe), "fp-new", NOW);
        }

        @Test
        @DisplayName("an entry without a fingerprint is re-extracted even when it is recent")
        void missingFingerprintReExtracts() throws IOException {
            cached(RecipeStoreService.CachedRecipes.valid(List.of(cachedRecipe), null, NOW.minusSeconds(60)));
            pageFingerprint("fp-new");
            extractionReturns(Transformer.Response.recipe(freshRecipe));

            var result = service.createOrGetCached(URL, providedPage());

            assertThat(result.fromCache()).isFalse();
            verify(recipeStoreService).storeValidRecipes(KEY, URL, List.of(freshRecipe), "fp-new", NOW);
        }

        @Test
        @DisplayName("cache miss extracts and stores the fingerprint and extractedAt")
        void missStoresFingerprint() throws IOException {
            when(recipeStoreService.findCachedRecipes(KEY)).thenReturn(Optional.empty());
            pageFingerprint("fp-1");
            extractionReturns(Transformer.Response.recipe(freshRecipe));

            var result = service.createOrGetCached(URL, providedPage());

            assertThat(result.fromCache()).isFalse();
            assertThat(result.extractedAt()).isEqualTo(NOW);
            assertThat(loads).hasValue(1);
            verify(recipeStoreService).storeValidRecipes(KEY, URL, List.of(freshRecipe), "fp-1", NOW);
        }
    }

    @Nested
    @DisplayName("no page content provided")
    class NoPageProvided {

        @Test
        @DisplayName("an entry younger than three months is reused without loading the page")
        void freshEntryReusedWithoutLoading() throws IOException {
            Instant extractedAt = THREE_MONTHS_AGO.plusSeconds(1);
            cached(RecipeStoreService.CachedRecipes.valid(List.of(cachedRecipe), "fp-old", extractedAt));

            var result = service.createOrGetCached(URL, lazyPage());

            assertThat(result.fromCache()).isTrue();
            assertThat(result.extractedAt()).isEqualTo(extractedAt);
            assertThat(loads).hasValue(0);
            verify(pageFingerprintService, never()).fingerprint(any());
            verify(transformer, never()).transform(anyString(), anyString());
        }

        @Test
        @DisplayName("an entry exactly three months old loads the page; a matching fingerprint reuses it unchanged")
        void threeMonthsOldLoadsAndReusesOnMatch() throws IOException {
            cached(RecipeStoreService.CachedRecipes.valid(List.of(cachedRecipe), "fp-same", THREE_MONTHS_AGO));
            pageFingerprint("fp-same");

            var result = service.createOrGetCached(URL, lazyPage());

            assertThat(result.fromCache()).isTrue();
            assertThat(result.extractedAt()).isEqualTo(THREE_MONTHS_AGO);
            assertThat(loads).hasValue(1);
            verify(transformer, never()).transform(anyString(), anyString());
            verify(recipeStoreService, never()).storeValidRecipes(any(), any(), any(), any(), any());
        }

        @Test
        @DisplayName("an old entry whose page changed is re-extracted and replaced")
        void oldEntryChangedPageReExtracts() throws IOException {
            cached(RecipeStoreService.CachedRecipes.valid(List.of(cachedRecipe), "fp-old", OLD_EXTRACTION));
            pageFingerprint("fp-new");
            extractionReturns(Transformer.Response.recipe(freshRecipe));

            var result = service.createOrGetCached(URL, lazyPage());

            assertThat(result.fromCache()).isFalse();
            assertThat(result.extractedAt()).isEqualTo(NOW);
            assertThat(loads).hasValue(1);
            verify(recipeStoreService).storeValidRecipes(KEY, URL, List.of(freshRecipe), "fp-new", NOW);
        }

        @Test
        @DisplayName("an entry of unknown age loads the page")
        void unknownAgeLoadsPage() throws IOException {
            cached(RecipeStoreService.CachedRecipes.valid(List.of(cachedRecipe), "fp-same", null));
            pageFingerprint("fp-same");

            var result = service.createOrGetCached(URL, lazyPage());

            assertThat(result.fromCache()).isTrue();
            assertThat(result.extractedAt()).isNull();
            assertThat(loads).hasValue(1);
        }

        @Test
        @DisplayName("Markdown from markdown.new is fingerprinted and compared the same way")
        void markdownPageCompared() throws IOException {
            String markdown = "# Pancakes";
            cached(RecipeStoreService.CachedRecipes.valid(List.of(cachedRecipe), "fp-old", OLD_EXTRACTION));
            when(pageFingerprintService.fingerprint(PageContent.markdown(markdown))).thenReturn("fp-md");
            when(transformer.transformMarkdown(markdown, URL)).thenReturn(Transformer.Response.recipe(freshRecipe));

            var result = service.createOrGetCached(URL,
                    new RecipeService.PageSource(false, () -> PageContent.markdown(markdown)));

            assertThat(result.fromCache()).isFalse();
            verify(recipeStoreService).storeValidRecipes(KEY, URL, List.of(freshRecipe), "fp-md", NOW);
        }
    }

    @Nested
    @DisplayName("not-a-recipe entries")
    class InvalidEntries {

        @Test
        @DisplayName("matching fingerprint reuses the verdict without Gemini")
        void matchReusesVerdict() throws IOException {
            cached(RecipeStoreService.CachedRecipes.invalid("fp-same", OLD_EXTRACTION));
            pageFingerprint("fp-same");

            var result = service.createOrGetCached(URL, providedPage());

            assertThat(result.fromCache()).isTrue();
            assertThat(result.response().isRecipe()).isFalse();
            assertThat(result.extractedAt()).isEqualTo(OLD_EXTRACTION);
            verify(transformer, never()).transform(anyString(), anyString());
        }

        @Test
        @DisplayName("a changed page is re-extracted; a recipe now replaces the verdict")
        void mismatchReExtracts() throws IOException {
            cached(RecipeStoreService.CachedRecipes.invalid("fp-old", OLD_EXTRACTION));
            pageFingerprint("fp-new");
            extractionReturns(Transformer.Response.recipe(freshRecipe));

            var result = service.createOrGetCached(URL, providedPage());

            assertThat(result.response().isRecipe()).isTrue();
            verify(recipeStoreService).storeValidRecipes(KEY, URL, List.of(freshRecipe), "fp-new", NOW);
        }

        @Test
        @DisplayName("a verdict without a fingerprint is re-checked and stored again with one")
        void missingFingerprintReExtracts() throws IOException {
            cached(RecipeStoreService.CachedRecipes.invalid(null, OLD_EXTRACTION));
            pageFingerprint("fp-new");
            extractionReturns(Transformer.Response.notRecipe());

            var result = service.createOrGetCached(URL, providedPage());

            assertThat(result.fromCache()).isFalse();
            assertThat(result.response().isRecipe()).isFalse();
            verify(recipeStoreService).storeInvalidRecipe(KEY, URL, "fp-new", NOW);
        }

        @Test
        @DisplayName("a recent verdict is reused for a URL-only request without loading the page")
        void freshVerdictReused() throws IOException {
            cached(RecipeStoreService.CachedRecipes.invalid(null, NOW.minusSeconds(3600)));

            var result = service.createOrGetCached(URL, lazyPage());

            assertThat(result.fromCache()).isTrue();
            assertThat(result.response().isRecipe()).isFalse();
            assertThat(loads).hasValue(0);
        }

        @Test
        @DisplayName("an old verdict is re-checked for a URL-only request")
        void oldVerdictReChecked() throws IOException {
            cached(RecipeStoreService.CachedRecipes.invalid("fp-old", THREE_MONTHS_AGO.minusSeconds(1)));
            pageFingerprint("fp-new");
            extractionReturns(Transformer.Response.notRecipe());

            var result = service.createOrGetCached(URL, lazyPage());

            assertThat(result.fromCache()).isFalse();
            assertThat(loads).hasValue(1);
            verify(recipeStoreService).storeInvalidRecipe(eq(KEY), eq(URL), eq("fp-new"), eq(NOW));
        }
    }

    @Test
    @DisplayName("PageSource loads the page at most once")
    void pageSourceLoadsOnce() throws IOException {
        RecipeService.PageSource source = lazyPage();

        source.load();
        source.load();

        assertThat(loads).hasValue(1);
        assertThat(source.provided()).isFalse();
    }

    private static Recipe recipe(String title) {
        return new Recipe(true, "1.0.0", "1.0.0",
                new RecipeMetadata(title, null, null, null, LocalDate.of(2026, 1, 1),
                        null, null, null, null, null, null, null, null),
                "desc",
                List.of(new Ingredient("flour", "100g", null, null, null, null, null)),
                List.of(),
                List.of(new Instruction(null, "Mix", null, null, null)),
                null, null, null);
    }
}
