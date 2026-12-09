package net.shamansoft.cookbook.debug;

import net.shamansoft.cookbook.html.HtmlCleaner;
import net.shamansoft.cookbook.html.HtmlExtractor;
import net.shamansoft.cookbook.html.strategy.Strategy;
import net.shamansoft.cookbook.security.CorrelationFilter;
import net.shamansoft.cookbook.service.UrlKeyService;
import net.shamansoft.cookbook.service.RecipeParser;
import net.shamansoft.cookbook.service.RecipeStoreService;
import net.shamansoft.cookbook.service.RecipeValidationService;
import net.shamansoft.cookbook.service.Transformer;
import net.shamansoft.cookbook.service.RecipeService;
import net.shamansoft.cookbook.service.gemini.GeminiRestTransformer;
import net.shamansoft.cookbook.service.gemini.GenerationOverrides;
import net.shamansoft.recipe.model.Ingredient;
import net.shamansoft.recipe.model.Instruction;
import net.shamansoft.recipe.model.Recipe;
import net.shamansoft.recipe.model.RecipeMetadata;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.ResponseEntity;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("DebugController tests")
class DebugControllerTest {

    @Mock private HtmlExtractor htmlExtractor;
    @Mock private HtmlCleaner htmlPreprocessor;
    @Mock private Transformer transformer;
    @Mock private RecipeValidationService validationService;
    @Mock private UrlKeyService urlKeyService;
    @Mock private RecipeStoreService recipeStoreService;
    @Mock private RecipeParser recipeParser;
    @Mock private GeminiRestTransformer geminiRestTransformer;
    @Mock private RecipeService recipeService;
    @Mock private net.shamansoft.cookbook.service.PageFingerprintService pageFingerprintService;

    private DebugController controller;

    @BeforeEach
    void setUp() {
        controller = new DebugController(
                htmlExtractor,
                htmlPreprocessor,
                transformer,
                validationService,
                urlKeyService,
                recipeStoreService,
                recipeParser,
                geminiRestTransformer,
                recipeService,
                pageFingerprintService,
                java.time.Clock.systemUTC()
        );

        lenient().when(urlKeyService.generateUrlKey(anyString())).thenReturn("hash-abc123");
        lenient().when(recipeStoreService.findCachedRecipes(anyString())).thenReturn(Optional.empty());
        CorrelationFilter.SESSION.set("test-session");
    }

    @AfterEach
    void tearDown() {
        CorrelationFilter.SESSION.remove();
    }

    private Recipe createTestRecipe(String title) {
        RecipeMetadata metadata = new RecipeMetadata(
                title, "https://example.com", "Test Author", "en",
                null, null, null, 4, null, null, null, null, null
        );
        return new Recipe(
                true, "1.0.0", "1.0.0", metadata, null,
                List.of(new Ingredient("Sugar", "1", "cup", null, null, null, null)),
                null,
                List.of(new Instruction(1, "Mix ingredients", null, null, null)),
                null, null, null
        );
    }

    @Test
    @DisplayName("testTransform with URL - happy path")
    void testTransformWithUrlHappyPath() throws IOException, Exception {
        RecipeRequest request = new RecipeRequest(
                "https://example.com/recipe", null, null, "yaml", "auto",
                null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null
        );
        String htmlContent = "<html><body>Recipe content</body></html>";
        Recipe recipe = createTestRecipe("Test Recipe");
        HtmlCleaner.Results cleanResults = new HtmlCleaner.Results(
                htmlContent, htmlContent.length(), htmlContent.length(), 0.0, Strategy.DISABLED, "Strategy: DISABLED"
        );
        Transformer.Response transformResponse = Transformer.Response.recipe(recipe);

        when(htmlExtractor.extractHtml("https://example.com/recipe", null)).thenReturn(htmlContent);
        when(htmlPreprocessor.process(htmlContent, "https://example.com/recipe")).thenReturn(cleanResults);
        when(transformer.transform(htmlContent, "https://example.com/recipe")).thenReturn(transformResponse);
        when(validationService.toYaml(recipe)).thenReturn("recipe: yaml content");

        ResponseEntity<?> response = controller.testTransform(request);

        assertThat(response.getStatusCode()).isEqualTo(org.springframework.http.HttpStatus.OK);
        assertThat(response.getHeaders().getFirst("X-Is-Recipe")).isEqualTo("true");
        verify(htmlExtractor).extractHtml("https://example.com/recipe", null);
        verify(transformer).transform(htmlContent, "https://example.com/recipe");
    }

    @Test
    @DisplayName("testTransform with text input - happy path")
    void testTransformWithTextHappyPath() throws IOException, Exception {
        String htmlText = "<html><body>Recipe content</body></html>";
        RecipeRequest request = new RecipeRequest(
                null, htmlText, null, "yaml", "auto",
                null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null
        );
        Recipe recipe = createTestRecipe("Test Recipe");
        HtmlCleaner.Results cleanResults = new HtmlCleaner.Results(
                htmlText, htmlText.length(), htmlText.length(), 0.0, Strategy.DISABLED, "test"
        );
        Transformer.Response transformResponse = Transformer.Response.recipe(recipe);

        when(htmlPreprocessor.process(htmlText, "text-input")).thenReturn(cleanResults);
        when(transformer.transform(htmlText, "text-input")).thenReturn(transformResponse);
        when(validationService.toYaml(recipe)).thenReturn("recipe: yaml");

        ResponseEntity<?> response = controller.testTransform(request);

        assertThat(response.getStatusCode()).isEqualTo(org.springframework.http.HttpStatus.OK);
        assertThat(response.getHeaders().getFirst("X-Is-Recipe")).isEqualTo("true");
        verify(transformer).transform(htmlText, "text-input");
    }

    @Test
    @DisplayName("testTransform passes the raw page to the production transformer, not the pre-cleaned one")
    void testTransformPassesRawHtmlToProductionTransformer() throws IOException, Exception {
        String htmlText = "<html><head><script type=\"application/ld+json\">{}</script></head><body>Recipe</body></html>";
        RecipeRequest request = new RecipeRequest(
                null, htmlText, null, "yaml", "auto",
                null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null
        );
        Recipe recipe = createTestRecipe("Test Recipe");
        HtmlCleaner.Results cleanResults = new HtmlCleaner.Results(
                "{}", htmlText.length(), 2, 0.9, Strategy.STRUCTURED_DATA, "test"
        );

        when(htmlPreprocessor.process(htmlText, "text-input")).thenReturn(cleanResults);
        when(transformer.transform(htmlText, "text-input")).thenReturn(Transformer.Response.recipe(recipe));
        when(validationService.toYaml(recipe)).thenReturn("recipe: yaml");

        controller.testTransform(request);

        verify(transformer).transform(htmlText, "text-input");
        verify(transformer, never()).transform(eq("{}"), anyString());
    }

    @Test
    @DisplayName("testTransform without URL or text - bad request")
    void testTransformWithoutUrlOrText() throws IOException, Exception {
        RecipeRequest request = new RecipeRequest(
                null, null, null, "yaml", "auto",
                null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null
        );

        ResponseEntity<?> response = controller.testTransform(request);

        assertThat(response.getStatusCode()).isEqualTo(org.springframework.http.HttpStatus.BAD_REQUEST);
        assertThat(response.getBody()).isInstanceOf(String.class);
        assertThat((String) response.getBody()).contains("error");
    }

    @Test
    @DisplayName("testTransform with not-a-recipe response - yaml format")
    void testTransformNotRecipeYamlFormat() throws IOException, Exception {
        RecipeRequest request = new RecipeRequest(
                "https://example.com/notrecipe", null, null, "yaml", "auto",
                null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null
        );
        String htmlContent = "<html><body>Not a recipe</body></html>";
        HtmlCleaner.Results cleanResults = new HtmlCleaner.Results(
                htmlContent, htmlContent.length(), htmlContent.length(), 0.0, Strategy.DISABLED, "Strategy: DISABLED"
        );
        Transformer.Response transformResponse = Transformer.Response.notRecipe();

        when(htmlExtractor.extractHtml("https://example.com/notrecipe", null)).thenReturn(htmlContent);
        when(htmlPreprocessor.process(htmlContent, "https://example.com/notrecipe")).thenReturn(cleanResults);
        when(transformer.transform(htmlContent, "https://example.com/notrecipe")).thenReturn(transformResponse);

        ResponseEntity<?> response = controller.testTransform(request);

        assertThat(response.getStatusCode()).isEqualTo(org.springframework.http.HttpStatus.OK);
        assertThat(response.getHeaders().getFirst("X-Is-Recipe")).isEqualTo("false");
        assertThat(response.getBody()).isInstanceOf(String.class);
        assertThat((String) response.getBody()).contains("is_recipe: false");
    }

    @Test
    @DisplayName("testTransform with JSON format output")
    void testTransformJsonFormat() throws IOException, Exception {
        RecipeRequest request = new RecipeRequest(
                "https://example.com/recipe", null, null, "json", "auto",
                null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null
        );
        String htmlContent = "<html><body>Recipe</body></html>";
        Recipe recipe = createTestRecipe("Test Recipe");
        HtmlCleaner.Results cleanResults = new HtmlCleaner.Results(
                htmlContent, htmlContent.length(), htmlContent.length(), 0.0, Strategy.DISABLED, "Strategy: DISABLED"
        );
        Transformer.Response transformResponse = Transformer.Response.recipe(recipe);

        when(htmlExtractor.extractHtml("https://example.com/recipe", null)).thenReturn(htmlContent);
        when(htmlPreprocessor.process(htmlContent, "https://example.com/recipe")).thenReturn(cleanResults);
        when(transformer.transform(htmlContent, "https://example.com/recipe")).thenReturn(transformResponse);

        ResponseEntity<?> response = controller.testTransform(request);

        assertThat(response.getStatusCode()).isEqualTo(org.springframework.http.HttpStatus.OK);
        assertThat(response.getHeaders().getFirst("X-Is-Recipe")).isEqualTo("true");
        assertThat(response.getBody()).isInstanceOf(RecipeResponse.class);
    }

    @Test
    @DisplayName("testTransform with verbose mode enabled")
    void testTransformVerboseMode() throws IOException, Exception {
        RecipeRequest request = new RecipeRequest(
                "https://example.com/recipe", null, null, "yaml", "auto",
                null, true, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null
        );
        String htmlContent = "<html><body>Recipe</body></html>";
        Recipe recipe = createTestRecipe("Test Recipe");
        HtmlCleaner.Results cleanResults = new HtmlCleaner.Results(
                htmlContent, htmlContent.length(), htmlContent.length() - 10, 0.1, Strategy.DISABLED, "Strategy: DISABLED (10 byte reduction)"
        );
        Transformer.Response transformResponse = Transformer.Response.recipe(recipe);

        when(htmlExtractor.extractHtml("https://example.com/recipe", null)).thenReturn(htmlContent);
        when(htmlPreprocessor.process(htmlContent, "https://example.com/recipe")).thenReturn(cleanResults);
        when(transformer.transform(htmlContent, "https://example.com/recipe")).thenReturn(transformResponse);
        when(validationService.toYaml(recipe)).thenReturn("recipe: yaml");

        ResponseEntity<?> response = controller.testTransform(request);

        assertThat(response.getStatusCode()).isEqualTo(org.springframework.http.HttpStatus.OK);
        assertThat(response.getBody()).isInstanceOf(RecipeResponse.class);
        RecipeResponse recipeResponse = (RecipeResponse) response.getBody();
        assertThat(recipeResponse.getMetadata()).isNotNull();
        assertThat(recipeResponse.getMetadata().getSessionId()).isNotNull();
    }

    @Test
    @DisplayName("testTransform with model override reports the overridden model in verbose metadata")
    void testTransformVerboseModeReportsOverriddenModel() throws IOException, Exception {
        RecipeRequest request = new RecipeRequest(
                "https://example.com/recipe", null, null, "json", "auto",
                null, true, null, null, null, null, null, null,
                null, null, null, null, "gemini-3.5-flash-lite", null, null, null, null, null, null
        );
        String htmlContent = "<html><body>Recipe</body></html>";
        Recipe recipe = createTestRecipe("Test Recipe");
        HtmlCleaner.Results cleanResults = new HtmlCleaner.Results(
                htmlContent, htmlContent.length(), htmlContent.length(), 0.0, Strategy.DISABLED, "Strategy: DISABLED"
        );
        Transformer.Response transformResponse = Transformer.Response.recipe(recipe);

        when(htmlExtractor.extractHtml("https://example.com/recipe", null)).thenReturn(htmlContent);
        when(htmlPreprocessor.process(htmlContent, "https://example.com/recipe")).thenReturn(cleanResults);
        when(geminiRestTransformer.transformWithOverrides(eq(htmlContent), any(net.shamansoft.cookbook.service.gemini.GenerationOverrides.class)))
                .thenReturn(transformResponse);

        ResponseEntity<?> response = controller.testTransform(request);

        RecipeResponse recipeResponse = (RecipeResponse) response.getBody();
        assertThat(recipeResponse.getMetadata().getGeminiModel()).isEqualTo("gemini-3.5-flash-lite");
    }

    @Test
    @DisplayName("testTransform with skipCache option")
    void testTransformSkipCache() throws IOException, Exception {
        RecipeRequest request = new RecipeRequest(
                "https://example.com/recipe", null, null, "yaml", "auto",
                true, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null
        );
        String htmlContent = "<html><body>Recipe</body></html>";
        Recipe recipe = createTestRecipe("Test Recipe");
        HtmlCleaner.Results cleanResults = new HtmlCleaner.Results(
                htmlContent, htmlContent.length(), htmlContent.length(), 0.0, Strategy.DISABLED, "Strategy: DISABLED"
        );
        Transformer.Response transformResponse = Transformer.Response.recipe(recipe);

        when(htmlExtractor.extractHtml("https://example.com/recipe", null)).thenReturn(htmlContent);
        when(htmlPreprocessor.process(htmlContent, "https://example.com/recipe")).thenReturn(cleanResults);
        when(transformer.transform(htmlContent, "https://example.com/recipe")).thenReturn(transformResponse);
        when(validationService.toYaml(recipe)).thenReturn("recipe: yaml");

        ResponseEntity<?> response = controller.testTransform(request);

        assertThat(response.getStatusCode()).isEqualTo(org.springframework.http.HttpStatus.OK);
        verify(recipeStoreService, never()).storeValidRecipes(anyString(), anyString(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("testTransform with custom sessionId header")
    void testTransformCustomSessionHeader() throws IOException, Exception {
        RecipeRequest request = new RecipeRequest(
                "https://example.com/recipe", null, null, "yaml", "auto",
                null, true, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null
        );
        String htmlContent = "<html><body>Recipe</body></html>";
        Recipe recipe = createTestRecipe("Test Recipe");
        HtmlCleaner.Results cleanResults = new HtmlCleaner.Results(
                htmlContent, htmlContent.length(), htmlContent.length(), 0.0, Strategy.DISABLED, "Strategy: DISABLED"
        );
        Transformer.Response transformResponse = Transformer.Response.recipe(recipe);

        when(htmlExtractor.extractHtml("https://example.com/recipe", null)).thenReturn(htmlContent);
        when(htmlPreprocessor.process(htmlContent, "https://example.com/recipe")).thenReturn(cleanResults);
        when(transformer.transform(htmlContent, "https://example.com/recipe")).thenReturn(transformResponse);
        when(validationService.toYaml(recipe)).thenReturn("recipe: yaml");

        CorrelationFilter.SESSION.set("custom-session");
        ResponseEntity<?> response = controller.testTransform(request);

        assertThat(response.getStatusCode()).isEqualTo(org.springframework.http.HttpStatus.OK);
        RecipeResponse recipeResponse = (RecipeResponse) response.getBody();
        assertThat(recipeResponse.getMetadata().getSessionId()).isEqualTo("custom-session");
    }

    @Test
    @DisplayName("testTransform with cache hit - valid recipe")
    void testTransformCacheHitValidRecipe() throws IOException, Exception {
        RecipeRequest request = new RecipeRequest(
                "https://example.com/recipe", null, null, "yaml", "auto",
                null, true, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null
        );
        Recipe recipe = createTestRecipe("Cached Recipe");
        HtmlCleaner.Results cleanResults = new HtmlCleaner.Results(
                "cached", 6, 6, 0.0, Strategy.DISABLED, "Strategy: DISABLED"
        );
        RecipeStoreService.CachedRecipes cached = new RecipeStoreService.CachedRecipes(true, List.of(recipe), null, java.time.Instant.now());

        when(recipeStoreService.findCachedRecipes("hash-abc123")).thenReturn(Optional.of(cached));
        when(validationService.toYaml(recipe)).thenReturn("cached: recipe yaml");

        ResponseEntity<?> response = controller.testTransform(request);

        assertThat(response.getStatusCode()).isEqualTo(org.springframework.http.HttpStatus.OK);
        RecipeResponse recipeResponse = (RecipeResponse) response.getBody();
        assertThat(recipeResponse.getMetadata().getCacheHit()).isTrue();
        verify(transformer, never()).transform(anyString(), anyString());
    }

    @Test
    @DisplayName("testTransform with cache hit - invalid recipe")
    void testTransformCacheHitInvalidRecipe() throws IOException, Exception {
        RecipeRequest request = new RecipeRequest(
                "https://example.com/notrecipe", null, null, "yaml", "auto",
                null, true, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null
        );
        RecipeStoreService.CachedRecipes cached = new RecipeStoreService.CachedRecipes(false, List.of(), null, java.time.Instant.now());

        when(recipeStoreService.findCachedRecipes("hash-abc123")).thenReturn(Optional.of(cached));

        ResponseEntity<?> response = controller.testTransform(request);

        assertThat(response.getStatusCode()).isEqualTo(org.springframework.http.HttpStatus.OK);
        RecipeResponse recipeResponse = (RecipeResponse) response.getBody();
        assertThat(recipeResponse.getMetadata().getCacheHit()).isTrue();
        assertThat(recipeResponse.isRecipe()).isFalse();
    }

    @Test
    @DisplayName("testTransform with multiple recipes")
    void testTransformMultipleRecipes() throws IOException, Exception {
        RecipeRequest request = new RecipeRequest(
                "https://example.com/recipes", null, null, "json", "auto",
                null, false, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null
        );
        String htmlContent = "<html><body>Multiple recipes</body></html>";
        Recipe recipe1 = createTestRecipe("Recipe 1");
        Recipe recipe2 = createTestRecipe("Recipe 2");
        HtmlCleaner.Results cleanResults = new HtmlCleaner.Results(
                htmlContent, htmlContent.length(), htmlContent.length(), 0.0, Strategy.DISABLED, "Strategy: DISABLED"
        );
        Transformer.Response transformResponse = Transformer.Response.recipes(List.of(recipe1, recipe2));

        when(htmlExtractor.extractHtml("https://example.com/recipes", null)).thenReturn(htmlContent);
        when(htmlPreprocessor.process(htmlContent, "https://example.com/recipes")).thenReturn(cleanResults);
        when(transformer.transform(htmlContent, "https://example.com/recipes")).thenReturn(transformResponse);

        ResponseEntity<?> response = controller.testTransform(request);

        assertThat(response.getStatusCode()).isEqualTo(org.springframework.http.HttpStatus.OK);
        assertThat(response.getBody()).isInstanceOf(RecipeResponse.class);
        verify(recipeStoreService).storeValidRecipes(anyString(), anyString(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("testTransform: an old cache entry whose page changed is re-extracted and replaced")
    void testTransformStaleEntryReExtracts() throws Exception {
        String url = "https://example.com/recipes";
        RecipeRequest request = new RecipeRequest(
                url, null, null, "json", "auto",
                null, false, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null
        );
        String htmlContent = "<html><body>Changed recipe</body></html>";
        Recipe recipe = createTestRecipe("Changed");
        RecipeStoreService.CachedRecipes cached = RecipeStoreService.CachedRecipes.valid(
                List.of(createTestRecipe("Old")), "fp-old", java.time.Instant.parse("2020-01-01T00:00:00Z"));

        when(recipeStoreService.findCachedRecipes("hash-abc123")).thenReturn(Optional.of(cached));
        when(htmlExtractor.extractHtml(url, null)).thenReturn(htmlContent);
        when(pageFingerprintService.fingerprint(net.shamansoft.cookbook.html.PageContent.html(htmlContent)))
                .thenReturn("fp-new");
        when(htmlPreprocessor.process(htmlContent, url)).thenReturn(new HtmlCleaner.Results(
                htmlContent, htmlContent.length(), htmlContent.length(), 0.0, Strategy.DISABLED, "Strategy: DISABLED"));
        when(transformer.transform(htmlContent, url)).thenReturn(Transformer.Response.recipe(recipe));

        ResponseEntity<?> response = controller.testTransform(request);

        assertThat(response.getStatusCode()).isEqualTo(org.springframework.http.HttpStatus.OK);
        verify(htmlExtractor).extractHtml(url, null);
        verify(recipeStoreService).storeValidRecipes(org.mockito.ArgumentMatchers.eq("hash-abc123"),
                org.mockito.ArgumentMatchers.eq(url), org.mockito.ArgumentMatchers.eq(List.of(recipe)),
                org.mockito.ArgumentMatchers.eq("fp-new"), org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("testTransform: provided text with the entry's fingerprint reuses the entry")
    void testTransformProvidedTextMatchReuses() throws Exception {
        String url = "https://example.com/recipes";
        String text = "<html><body>Same recipe</body></html>";
        RecipeRequest request = new RecipeRequest(
                url, text, null, "json", "auto",
                null, true, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null
        );
        RecipeStoreService.CachedRecipes cached = RecipeStoreService.CachedRecipes.invalid("fp-same", null);

        when(recipeStoreService.findCachedRecipes("hash-abc123")).thenReturn(Optional.of(cached));
        when(pageFingerprintService.fingerprint(net.shamansoft.cookbook.html.PageContent.html(text)))
                .thenReturn("fp-same");

        ResponseEntity<?> response = controller.testTransform(request);

        RecipeResponse body = (RecipeResponse) response.getBody();
        assertThat(body.getMetadata().getCacheHit()).isTrue();
        assertThat(body.isRecipe()).isFalse();
        verify(transformer, never()).transform(anyString(), anyString());
    }

    @Test
    @DisplayName("testTransform with transformer exception")
    void testTransformTransformerException() throws IOException, Exception {
        RecipeRequest request = new RecipeRequest(
                "https://example.com/recipe", null, null, "yaml", "auto",
                null, true, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null
        );
        String htmlContent = "<html><body>Recipe</body></html>";
        HtmlCleaner.Results cleanResults = new HtmlCleaner.Results(
                htmlContent, htmlContent.length(), htmlContent.length(), 0.0, Strategy.DISABLED, "Strategy: DISABLED"
        );

        when(htmlExtractor.extractHtml("https://example.com/recipe", null)).thenReturn(htmlContent);
        when(htmlPreprocessor.process(htmlContent, "https://example.com/recipe")).thenReturn(cleanResults);
        when(transformer.transform(htmlContent, "https://example.com/recipe"))
                .thenThrow(new RuntimeException("Transformer error"));

        ResponseEntity<?> response = controller.testTransform(request);

        assertThat(response.getStatusCode()).isEqualTo(org.springframework.http.HttpStatus.INTERNAL_SERVER_ERROR);
        RecipeResponse recipeResponse = (RecipeResponse) response.getBody();
        assertThat(recipeResponse.getMetadata().getValidationPassed()).isFalse();
    }

    @Test
    @DisplayName("testTransform with raw HTML strategy")
    void testTransformRawHtmlStrategy() throws IOException, Exception {
        RecipeRequest request = new RecipeRequest(
                "https://example.com/recipe", null, null, "yaml", "raw",
                null, false, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null
        );
        String htmlContent = "<html><body>Recipe</body></html>";
        Recipe recipe = createTestRecipe("Test Recipe");
        Transformer.Response transformResponse = Transformer.Response.recipe(recipe);

        when(htmlExtractor.extractHtml("https://example.com/recipe", null)).thenReturn(htmlContent);
        when(transformer.transform(htmlContent, "https://example.com/recipe")).thenReturn(transformResponse);
        when(validationService.toYaml(recipe)).thenReturn("recipe: yaml");

        ResponseEntity<?> response = controller.testTransform(request);

        assertThat(response.getStatusCode()).isEqualTo(org.springframework.http.HttpStatus.OK);
        verify(htmlPreprocessor, never()).process(anyString(), anyString());
    }


    @Test
    @DisplayName("testTransform with disabled HTML cleaning")
    void testTransformDisabledCleaning() throws IOException, Exception {
        RecipeRequest request = new RecipeRequest(
                "https://example.com/recipe", null, null, "yaml", "disabled",
                null, false, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null
        );
        String htmlContent = "<html><body>Recipe</body></html>";
        Recipe recipe = createTestRecipe("Test Recipe");
        Transformer.Response transformResponse = Transformer.Response.recipe(recipe);

        when(htmlExtractor.extractHtml("https://example.com/recipe", null)).thenReturn(htmlContent);
        when(transformer.transform(htmlContent, "https://example.com/recipe")).thenReturn(transformResponse);
        when(validationService.toYaml(recipe)).thenReturn("recipe: yaml");

        ResponseEntity<?> response = controller.testTransform(request);

        assertThat(response.getStatusCode()).isEqualTo(org.springframework.http.HttpStatus.OK);
        verify(htmlPreprocessor, never()).process(anyString(), anyString());
    }

    @Test
    @DisplayName("testTransform with generation overrides routes to GeminiRestTransformer directly")
    void testTransformWithOverridesRoutesToGeminiRestTransformer() throws IOException, Exception {
        RecipeRequest request = new RecipeRequest(
                "https://example.com/recipe", null, null, "json", "auto",
                null, false, null, null, null, null, null, null,
                0.2f, null, null, null, "gemini-2.5-pro", null, null, null, null, null, null
        );
        String htmlContent = "<html><body>Recipe</body></html>";
        Recipe recipe = createTestRecipe("Tuned Recipe");
        HtmlCleaner.Results cleanResults = new HtmlCleaner.Results(
                htmlContent, htmlContent.length(), htmlContent.length(), 0.0, Strategy.DISABLED, "Strategy: DISABLED"
        );
        Transformer.Response transformResponse = Transformer.Response.recipe(recipe);

        when(htmlExtractor.extractHtml("https://example.com/recipe", null)).thenReturn(htmlContent);
        when(htmlPreprocessor.process(htmlContent, "https://example.com/recipe")).thenReturn(cleanResults);
        when(geminiRestTransformer.transformWithOverrides(eq(htmlContent), any(GenerationOverrides.class)))
                .thenReturn(transformResponse);

        ResponseEntity<?> response = controller.testTransform(request);

        assertThat(response.getStatusCode()).isEqualTo(org.springframework.http.HttpStatus.OK);
        verify(geminiRestTransformer).transformWithOverrides(eq(htmlContent), any(GenerationOverrides.class));
        verify(transformer, never()).transform(anyString(), anyString());
    }

    @Test
    @DisplayName("testTransform without overrides never calls GeminiRestTransformer")
    void testTransformWithoutOverridesNeverCallsGeminiRestTransformer() throws IOException, Exception {
        RecipeRequest request = new RecipeRequest(
                "https://example.com/recipe", null, null, "yaml", "auto",
                null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null
        );
        String htmlContent = "<html><body>Recipe content</body></html>";
        Recipe recipe = createTestRecipe("Test Recipe");
        HtmlCleaner.Results cleanResults = new HtmlCleaner.Results(
                htmlContent, htmlContent.length(), htmlContent.length(), 0.0, Strategy.DISABLED, "Strategy: DISABLED"
        );
        Transformer.Response transformResponse = Transformer.Response.recipe(recipe);

        when(htmlExtractor.extractHtml("https://example.com/recipe", null)).thenReturn(htmlContent);
        when(htmlPreprocessor.process(htmlContent, "https://example.com/recipe")).thenReturn(cleanResults);
        when(transformer.transform(htmlContent, "https://example.com/recipe")).thenReturn(transformResponse);
        when(validationService.toYaml(recipe)).thenReturn("recipe: yaml content");

        controller.testTransform(request);

        verify(geminiRestTransformer, never()).transformWithOverrides(anyString(), any());
    }

    @Test
    @DisplayName("testTransform with invalid override returns bad request and touches nothing else")
    void testTransformWithInvalidOverrideReturnsBadRequest() throws IOException, Exception {
        RecipeRequest request = new RecipeRequest(
                "https://example.com/recipe", null, null, "json", "auto",
                null, null, null, null, null, null, null, null,
                3.0f, null, null, null, null, null, null, null, null, null, null
        );

        ResponseEntity<?> response = controller.testTransform(request);

        assertThat(response.getStatusCode()).isEqualTo(org.springframework.http.HttpStatus.BAD_REQUEST);
        assertThat((String) response.getBody()).containsIgnoringCase("temperature");
        verify(htmlExtractor, never()).extractHtml(anyString(), any());
        verify(transformer, never()).transform(anyString(), anyString());
        verify(geminiRestTransformer, never()).transformWithOverrides(anyString(), any());
        verify(recipeStoreService, never()).findCachedRecipes(anyString());
    }

    @Test
    @DisplayName("testTransform with overrides forces skipCache on read even when skipCache not set")
    void testTransformWithOverridesForcesSkipCacheOnRead() throws IOException, Exception {
        RecipeRequest request = new RecipeRequest(
                "https://example.com/recipe", null, null, "json", "auto",
                null, null, null, null, null, null, null, null,
                0.2f, null, null, null, null, null, null, null, null, null, null
        );
        String htmlContent = "<html><body>Recipe</body></html>";
        Recipe recipe = createTestRecipe("Tuned Recipe");
        HtmlCleaner.Results cleanResults = new HtmlCleaner.Results(
                htmlContent, htmlContent.length(), htmlContent.length(), 0.0, Strategy.DISABLED, "Strategy: DISABLED"
        );
        Transformer.Response transformResponse = Transformer.Response.recipe(recipe);

        when(htmlExtractor.extractHtml("https://example.com/recipe", null)).thenReturn(htmlContent);
        when(htmlPreprocessor.process(htmlContent, "https://example.com/recipe")).thenReturn(cleanResults);
        when(geminiRestTransformer.transformWithOverrides(eq(htmlContent), any(GenerationOverrides.class)))
                .thenReturn(transformResponse);

        controller.testTransform(request);

        verify(recipeStoreService, never()).findCachedRecipes(anyString());
    }

    @Test
    @DisplayName("testTransform with overrides forces skipCache on write even when skipCache not set")
    void testTransformWithOverridesForcesSkipCacheOnWrite() throws IOException, Exception {
        RecipeRequest request = new RecipeRequest(
                "https://example.com/recipe", null, null, "json", "auto",
                null, null, null, null, null, null, null, null,
                0.2f, null, null, null, null, null, null, null, null, null, null
        );
        String htmlContent = "<html><body>Recipe</body></html>";
        Recipe recipe = createTestRecipe("Tuned Recipe");
        HtmlCleaner.Results cleanResults = new HtmlCleaner.Results(
                htmlContent, htmlContent.length(), htmlContent.length(), 0.0, Strategy.DISABLED, "Strategy: DISABLED"
        );
        Transformer.Response transformResponse = Transformer.Response.recipe(recipe);

        when(htmlExtractor.extractHtml("https://example.com/recipe", null)).thenReturn(htmlContent);
        when(htmlPreprocessor.process(htmlContent, "https://example.com/recipe")).thenReturn(cleanResults);
        when(geminiRestTransformer.transformWithOverrides(eq(htmlContent), any(GenerationOverrides.class)))
                .thenReturn(transformResponse);

        controller.testTransform(request);

        verify(recipeStoreService, never()).storeValidRecipes(anyString(), anyString(), any(), any(), any());
        verify(recipeStoreService, never()).storeInvalidRecipe(anyString(), anyString(), any(), any());
    }

    @Test
    @DisplayName("testTransform with Markdown input neither reads nor writes the URL-keyed cache")
    void testTransformMarkdownSkipsCache() throws IOException, Exception {
        RecipeRequest request = new RecipeRequest(
                "https://example.com/recipe", "# Recipe", null, "json", "auto",
                null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, "markdown");
        when(transformer.transformMarkdown("# Recipe", "https://example.com/recipe"))
                .thenReturn(Transformer.Response.recipe(createTestRecipe("Md Recipe")));

        controller.testTransform(request);

        verify(recipeStoreService, never()).findCachedRecipes(anyString());
        verify(recipeStoreService, never()).storeValidRecipes(anyString(), anyString(), any(), any(), any());
    }

    @Test
    @DisplayName("testTransform with text and no URL neither reads nor writes the cache")
    void testTransformTextWithoutUrlSkipsCache() throws IOException, Exception {
        RecipeRequest request = new RecipeRequest(
                null, "<html>Recipe</html>", null, "json", "auto",
                null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null);
        lenient().when(htmlPreprocessor.process(anyString(), anyString())).thenReturn(new HtmlCleaner.Results(
                "<html>Recipe</html>", 19, 19, 0.0, Strategy.DISABLED, "Strategy: DISABLED"));
        when(transformer.transform("<html>Recipe</html>", "text-input"))
                .thenReturn(Transformer.Response.recipe(createTestRecipe("Text Recipe")));

        controller.testTransform(request);

        verify(recipeStoreService, never()).findCachedRecipes(anyString());
        verify(recipeStoreService, never()).storeValidRecipes(anyString(), anyString(), any(), any(), any());
    }

    private static RecipeRequest markdownRequest(String url, String text, Float temperature, String contentFormat) {
        return new RecipeRequest(
                url, text, null, "json", "auto",
                true, null, null, null, null, null, null, null,
                temperature, null, null, null, null, null, null, null, null, null, contentFormat
        );
    }

    @Test
    @DisplayName("testTransform with contentFormat=markdown skips HTML cleaning and uses transformMarkdown")
    void testTransformMarkdownRoutesToTransformMarkdown() throws IOException, Exception {
        String markdown = "# Cookies\n\n- 1 cup flour";
        Recipe recipe = createTestRecipe("Cookies");
        when(transformer.transformMarkdown(markdown, "text-input")).thenReturn(Transformer.Response.recipe(recipe));

        ResponseEntity<?> response = controller.testTransform(markdownRequest(null, markdown, null, "Markdown"));

        assertThat(response.getStatusCode()).isEqualTo(org.springframework.http.HttpStatus.OK);
        verify(transformer).transformMarkdown(markdown, "text-input");
        verify(transformer, never()).transform(anyString(), anyString());
        verify(htmlPreprocessor, never()).process(anyString(), anyString());
    }

    @Test
    @DisplayName("testTransform with contentFormat=markdown and overrides uses transformMarkdownWithOverrides")
    void testTransformMarkdownWithOverridesRoutesToGeminiRestTransformer() throws IOException, Exception {
        String markdown = "# Cookies\n\n- 1 cup flour";
        Recipe recipe = createTestRecipe("Cookies");
        when(geminiRestTransformer.transformMarkdownWithOverrides(eq(markdown), any(GenerationOverrides.class)))
                .thenReturn(Transformer.Response.recipe(recipe));

        controller.testTransform(markdownRequest(null, markdown, 0.2f, "markdown"));

        verify(geminiRestTransformer).transformMarkdownWithOverrides(eq(markdown), any(GenerationOverrides.class));
        verify(geminiRestTransformer, never()).transformWithOverrides(anyString(), any());
        verify(transformer, never()).transformMarkdown(anyString(), anyString());
    }

    @Test
    @DisplayName("testTransform with contentFormat=markdown and no text is a bad request")
    void testTransformMarkdownWithoutTextReturnsBadRequest() throws IOException, Exception {
        ResponseEntity<?> response = controller.testTransform(
                markdownRequest("https://example.com/recipe", null, null, "markdown"));

        assertThat(response.getStatusCode()).isEqualTo(org.springframework.http.HttpStatus.BAD_REQUEST);
        assertThat((String) response.getBody()).contains("text");
        verify(htmlExtractor, never()).extractHtml(anyString(), any());
    }

    @Test
    @DisplayName("testTransform with an unknown contentFormat is a bad request")
    void testTransformUnknownContentFormatReturnsBadRequest() throws IOException, Exception {
        ResponseEntity<?> response = controller.testTransform(markdownRequest(null, "text", null, "pdf"));

        assertThat(response.getStatusCode()).isEqualTo(org.springframework.http.HttpStatus.BAD_REQUEST);
        assertThat((String) response.getBody()).contains("contentFormat");
        verify(transformer, never()).transform(anyString(), anyString());
        verify(transformer, never()).transformMarkdown(anyString(), anyString());
    }

    @Test
    @DisplayName("custom: structures a description through RecipeService")
    void customStructuresDescription() {
        Recipe recipe = mock(Recipe.class);
        when(recipeService.structureDescription("pancakes: 1 cup flour", null)).thenReturn(List.of(recipe));

        ResponseEntity<Map<String, Object>> response =
                controller.structureDescription(Map.of("text", "pancakes: 1 cup flour"));

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getBody()).containsEntry("recipe", true).containsEntry("recipeJson", recipe);
    }

    @Test
    @DisplayName("custom: blank text is a 400 and never reaches the model")
    void customRejectsBlankText() {
        ResponseEntity<Map<String, Object>> response = controller.structureDescription(Map.of("text", " "));

        assertThat(response.getStatusCode().value()).isEqualTo(400);
        verify(recipeService, never()).structureDescription(anyString(), any());
    }
}
