package net.shamansoft.cookbook.service.gemini;

import net.shamansoft.cookbook.client.ClientException;
import net.shamansoft.cookbook.exception.ExtractionFailedException;
import net.shamansoft.cookbook.service.Transformer;
import net.shamansoft.cookbook.usage.SaveEvent;
import net.shamansoft.recipe.model.Ingredient;
import net.shamansoft.recipe.model.Instruction;
import net.shamansoft.recipe.model.Recipe;
import net.shamansoft.recipe.model.RecipeMetadata;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import tools.jackson.core.JacksonException;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class GeminiRestTransformerTest {

    @Mock
    private GeminiClient geminiClient;

    @Mock
    private RequestBuilder requestBuilder;

    private GeminiRestTransformer transformer;

    @BeforeEach
    void setUp() {
        transformer = new GeminiRestTransformer(geminiClient, requestBuilder);
    }

    private Recipe createTestRecipe(String title) {
        RecipeMetadata metadata = new RecipeMetadata(
                title,
                "https://example.com",
                "Test Author",
                "en",
                null,
                null,
                null,
                4,
                null,
                null,
                null,
                null,
                null
        );

        return new Recipe(
                null,  // is_recipe not set in recipes[] items (comes from wrapper)
                "1.0.0",
                "1.0.0",
                metadata,
                null,
                List.of(new Ingredient("Sugar", "1", "cup", null, null, null, null)),
                null,
                List.of(new Instruction(1, "Mix ingredients", null, null, null)),
                null,
                null,
                null
        );
    }

    private GeminiExtractionResult recipeResult(String title) {
        return new GeminiExtractionResult(true, 0.95, null, List.of(createTestRecipe(title)));
    }

    private GeminiExtractionResult nonRecipeResult(double confidence) {
        return new GeminiExtractionResult(false, confidence, "Not a recipe page.", List.of());
    }

    private GeminiRequest requestWithConfig() {
        return GeminiRequest.builder()
                .generationConfig(GeminiRequest.GenerationConfig.builder()
                        .temperature(0.0f)
                        .maxOutputTokens(8192)
                        .build())
                .build();
    }

    @Test
    void transformRetriesOnceWithSamplingAndLargerBudgetWhenGeminiReturnsNoContent() throws JacksonException {
        String html = "<html>recipe</html>";
        GeminiRequest request = requestWithConfig();
        when(requestBuilder.buildRequest(eq(html))).thenReturn(request);
        when(geminiClient.request(eq(request), eq(GeminiExtractionResult.class)))
                .thenReturn(GeminiResponse.failure(GeminiResponse.Code.NO_CONTENT, "finishReason: RECITATION"))
                .thenReturn(GeminiResponse.success(recipeResult("Retried"), "{}"));

        Transformer.Response response = transformer.transform(html, "https://example.com");

        assertThat(response.recipe().metadata().title()).isEqualTo("Retried");
        verify(geminiClient, times(2)).request(eq(request), eq(GeminiExtractionResult.class));
        assertThat(request.getGenerationConfig().getTemperature()).isEqualTo(0.3f);
        assertThat(request.getGenerationConfig().getMaxOutputTokens()).isEqualTo(16384);
    }

    @Test
    void transformThrowsExtractionFailedWhenRetryIsTruncatedToo() throws JacksonException {
        String html = "<html>recipe</html>";
        GeminiRequest request = requestWithConfig();
        when(requestBuilder.buildRequest(eq(html))).thenReturn(request);
        when(geminiClient.request(eq(request), eq(GeminiExtractionResult.class)))
                .thenReturn(GeminiResponse.failure(GeminiResponse.Code.TRUNCATED, "hit the token limit"));

        assertThatThrownBy(() -> transformer.transform(html, "https://example.com"))
                .isInstanceOf(ExtractionFailedException.class)
                .hasMessageContaining("hit the token limit");
        verify(geminiClient, times(2)).request(eq(request), eq(GeminiExtractionResult.class));
    }

    @Test
    void transformDoesNotRetryParseErrors() throws JacksonException {
        String html = "<html>recipe</html>";
        GeminiRequest request = requestWithConfig();
        when(requestBuilder.buildRequest(eq(html))).thenReturn(request);
        when(geminiClient.request(eq(request), eq(GeminiExtractionResult.class)))
                .thenReturn(GeminiResponse.failure(GeminiResponse.Code.PARSE_ERROR, "bad json"));

        assertThatThrownBy(() -> transformer.transform(html, "https://example.com"))
                .isInstanceOf(ClientException.class)
                .isNotInstanceOf(ExtractionFailedException.class);
        verify(geminiClient, times(1)).request(eq(request), eq(GeminiExtractionResult.class));
    }

    @Test
    void transformMapsBlockedPromptToExtractionFailedWithoutRetry() throws JacksonException {
        String html = "<html>recipe</html>";
        GeminiRequest request = requestWithConfig();
        when(requestBuilder.buildRequest(eq(html))).thenReturn(request);
        when(geminiClient.request(eq(request), eq(GeminiExtractionResult.class)))
                .thenReturn(GeminiResponse.failure(GeminiResponse.Code.BLOCKED, "SAFETY"));

        assertThatThrownBy(() -> transformer.transform(html, "https://example.com"))
                .isInstanceOf(ExtractionFailedException.class);
        verify(geminiClient, times(1)).request(eq(request), eq(GeminiExtractionResult.class));
    }

    @Test
    void transformWithFeedbackDoesNotRetry() throws JacksonException {
        String html = "<html>recipe</html>";
        Recipe previous = createTestRecipe("Prev");
        GeminiRequest request = requestWithConfig();
        when(requestBuilder.buildRequest(eq(html), eq(previous), eq("err"))).thenReturn(request);
        when(geminiClient.request(eq(request), eq(GeminiExtractionResult.class)))
                .thenReturn(GeminiResponse.failure(GeminiResponse.Code.TRUNCATED, "cut off"));

        assertThatThrownBy(() -> transformer.transformWithFeedback(html, previous, "err"))
                .isInstanceOf(ExtractionFailedException.class);
        verify(geminiClient, times(1)).request(eq(request), eq(GeminiExtractionResult.class));
    }

    @Test
    void transformSkipsRetryWhenFirstCallTookTooLong() throws JacksonException {
        org.springframework.test.util.ReflectionTestUtils.setField(transformer, "retryMaxFirstCallSeconds", 0L);
        String html = "<html>recipe</html>";
        GeminiRequest request = requestWithConfig();
        when(requestBuilder.buildRequest(eq(html))).thenReturn(request);
        when(geminiClient.request(eq(request), eq(GeminiExtractionResult.class)))
                .thenReturn(GeminiResponse.failure(GeminiResponse.Code.NO_CONTENT, "RECITATION"));

        assertThatThrownBy(() -> transformer.transform(html, "https://example.com"))
                .isInstanceOf(ExtractionFailedException.class);
        verify(geminiClient, times(1)).request(eq(request), eq(GeminiExtractionResult.class));
    }

    @Test
    void transformDescriptionRetriesOnNoContent() throws JacksonException {
        GeminiRequest request = requestWithConfig();
        when(requestBuilder.buildRequestFromDescription(eq("my recipe"))).thenReturn(request);
        when(geminiClient.request(eq(request), eq(GeminiExtractionResult.class)))
                .thenReturn(GeminiResponse.failure(GeminiResponse.Code.NO_CONTENT, "finishReason: OTHER"))
                .thenReturn(GeminiResponse.success(recipeResult("From text"), "{}"));

        Transformer.Response response = transformer.transformDescription("my recipe");

        assertThat(response.recipe().metadata().title()).isEqualTo("From text");
        verify(geminiClient, times(2)).request(eq(request), eq(GeminiExtractionResult.class));
    }

    @Test
    void transformSuccessfullyReturnsRecipe() throws JacksonException {
        // Given
        String htmlContent = "<html><body>Recipe content</body></html>";
        GeminiRequest mockRequest = mock(GeminiRequest.class);
        GeminiExtractionResult extraction = recipeResult("Test Recipe");

        when(requestBuilder.buildRequest(eq(htmlContent))).thenReturn(mockRequest);
        when(geminiClient.request(eq(mockRequest), eq(GeminiExtractionResult.class)))
                .thenReturn(GeminiResponse.success(extraction, "{\"is_recipe\": true}"));

        // When
        Transformer.Response response = transformer.transform(htmlContent, "https://example.com");

        // Then
        assertThat(response).isNotNull();
        assertThat(response.isRecipe()).isTrue();
        assertThat(response.confidence()).isEqualTo(0.95);
        assertThat(response.recipes()).hasSize(1);
        assertThat(response.recipe().metadata().title()).isEqualTo("Test Recipe");
        assertThat(response.recipe().isRecipe()).isTrue();  // injected by transformer

        verify(requestBuilder).buildRequest(eq(htmlContent));
        verify(geminiClient).request(eq(mockRequest), eq(GeminiExtractionResult.class));
    }

    @Test
    void transformReturnsNonRecipeWhenIsRecipeIsFalse() throws JacksonException {
        // Given
        String htmlContent = "<html><body>Not a recipe</body></html>";
        GeminiRequest mockRequest = mock(GeminiRequest.class);

        when(requestBuilder.buildRequest(eq(htmlContent))).thenReturn(mockRequest);
        when(geminiClient.request(eq(mockRequest), eq(GeminiExtractionResult.class)))
                .thenReturn(GeminiResponse.success(nonRecipeResult(0.1), "{\"is_recipe\": false}"));

        // When
        Transformer.Response response = transformer.transform(htmlContent, "https://example.com");

        // Then
        assertThat(response).isNotNull();
        assertThat(response.isRecipe()).isFalse();
        assertThat(response.confidence()).isEqualTo(0.1);
        assertThat(response.recipes()).isEmpty();
        assertThat(response.recipe()).isNull();
    }

    @Test
    void transformReturnsLowConfidenceWhenHTMLMightBeOverCleaned() throws JacksonException {
        // Given: LLM thinks it's not a recipe but with mid confidence (over-cleaned HTML)
        String htmlContent = "<html><body>Some stripped content</body></html>";
        GeminiRequest mockRequest = mock(GeminiRequest.class);

        when(requestBuilder.buildRequest(eq(htmlContent))).thenReturn(mockRequest);
        when(geminiClient.request(eq(mockRequest), eq(GeminiExtractionResult.class)))
                .thenReturn(GeminiResponse.success(nonRecipeResult(0.65), "{\"is_recipe\": false, \"recipe_confidence\": 0.65}"));

        // When
        Transformer.Response response = transformer.transform(htmlContent, "https://example.com");

        // Then
        assertThat(response.isRecipe()).isFalse();
        assertThat(response.confidence()).isEqualTo(0.65);  // adaptive loop can retry above 0.5
    }

    @Test
    void transformReturnsMultipleRecipes() throws JacksonException {
        // Given
        String htmlContent = "<html><body>Multi-recipe page</body></html>";
        GeminiRequest mockRequest = mock(GeminiRequest.class);
        GeminiExtractionResult extraction = new GeminiExtractionResult(
                true, 0.99, null,
                List.of(createTestRecipe("Pasta Sauce"), createTestRecipe("Pizza Dough"))
        );

        when(requestBuilder.buildRequest(eq(htmlContent))).thenReturn(mockRequest);
        when(geminiClient.request(eq(mockRequest), eq(GeminiExtractionResult.class)))
                .thenReturn(GeminiResponse.success(extraction, "{\"is_recipe\": true}"));

        // When
        Transformer.Response response = transformer.transform(htmlContent, "https://example.com");

        // Then
        assertThat(response.isRecipe()).isTrue();
        assertThat(response.recipes()).hasSize(2);
        assertThat(response.recipes().get(0).metadata().title()).isEqualTo("Pasta Sauce");
        assertThat(response.recipes().get(1).metadata().title()).isEqualTo("Pizza Dough");
        // Both should have isRecipe=true injected
        assertThat(response.recipes()).allMatch(Recipe::isRecipe);
    }

    @Test
    void transformWithFeedbackUsesCorrectRequestBuilder() throws JacksonException {
        // Given
        String htmlContent = "<html><body>Recipe content</body></html>";
        Recipe previousRecipe = createTestRecipe("Previous Recipe");
        String validationError = "Missing required field: instructions";

        GeminiRequest mockRequest = mock(GeminiRequest.class);
        GeminiExtractionResult correctedResult = recipeResult("Corrected Recipe");

        when(requestBuilder.buildRequest(eq(htmlContent), eq(previousRecipe), eq(validationError)))
                .thenReturn(mockRequest);
        when(geminiClient.request(eq(mockRequest), eq(GeminiExtractionResult.class)))
                .thenReturn(GeminiResponse.success(correctedResult, "{\"is_recipe\": true}"));

        // When
        Transformer.Response response = transformer.transformWithFeedback(htmlContent, previousRecipe, validationError);

        // Then
        assertThat(response).isNotNull();
        assertThat(response.isRecipe()).isTrue();
        assertThat(response.recipe().metadata().title()).isEqualTo("Corrected Recipe");

        verify(requestBuilder).buildRequest(eq(htmlContent), eq(previousRecipe), eq(validationError));
        verify(requestBuilder, never()).buildRequest(anyString());
        verify(geminiClient).request(eq(mockRequest), eq(GeminiExtractionResult.class));
    }

    @Test
    void transformThrowsExceptionWhenGeminiReturnsBlockedCode() throws JacksonException {
        // Given
        String htmlContent = "<html><body>Recipe content</body></html>";
        GeminiRequest mockRequest = mock(GeminiRequest.class);

        when(requestBuilder.buildRequest(eq(htmlContent))).thenReturn(mockRequest);
        when(geminiClient.request(eq(mockRequest), eq(GeminiExtractionResult.class)))
                .thenReturn(GeminiResponse.failure(GeminiResponse.Code.BLOCKED, "Content blocked by safety filter"));

        // When/Then
        assertThatThrownBy(() -> transformer.transform(htmlContent, "https://example.com"))
                .isInstanceOf(ExtractionFailedException.class)
                .hasMessageContaining("BLOCKED");

        verify(requestBuilder).buildRequest(eq(htmlContent));
        verify(geminiClient).request(eq(mockRequest), eq(GeminiExtractionResult.class));
    }

    @Test
    void transformThrowsExceptionWhenGeminiReturnsOtherErrorCode() throws JacksonException {
        // Given
        String htmlContent = "<html><body>Recipe content</body></html>";
        GeminiRequest mockRequest = mock(GeminiRequest.class);

        when(requestBuilder.buildRequest(eq(htmlContent))).thenReturn(mockRequest);
        when(geminiClient.request(eq(mockRequest), eq(GeminiExtractionResult.class)))
                .thenReturn(GeminiResponse.failure(GeminiResponse.Code.OTHER, "Network error"));

        // When/Then
        assertThatThrownBy(() -> transformer.transform(htmlContent, "https://example.com"))
                .isInstanceOf(ClientException.class)
                .hasMessageContaining("Gemini Client returned error code: OTHER");
    }

    @Test
    void transformThrowsExceptionWhenRequestBuilderFailsWithJacksonException() throws JacksonException {
        // Given
        String htmlContent = "<html><body>Recipe content</body></html>";

        when(requestBuilder.buildRequest(eq(htmlContent)))
                .thenThrow(new JacksonException("Failed to serialize request") {
                });

        // When/Then
        assertThatThrownBy(() -> transformer.transform(htmlContent, "https://example.com"))
                .isInstanceOf(ClientException.class)
                .hasMessageContaining("Failed to transform content via Gemini API")
                .hasCauseInstanceOf(JacksonException.class);

        verify(requestBuilder).buildRequest(eq(htmlContent));
        verify(geminiClient, never()).request(any(), any());
    }

    @Test
    void transformWithFeedbackThrowsExceptionWhenRequestBuilderFails() throws JacksonException {
        // Given
        String htmlContent = "<html><body>Recipe content</body></html>";
        Recipe previousRecipe = createTestRecipe("Test");
        String validationError = "Error";

        when(requestBuilder.buildRequest(eq(htmlContent), eq(previousRecipe), eq(validationError)))
                .thenThrow(new JacksonException("Failed to serialize") {
                });

        // When/Then
        assertThatThrownBy(() -> transformer.transformWithFeedback(htmlContent, previousRecipe, validationError))
                .isInstanceOf(ClientException.class)
                .hasMessageContaining("Failed to transform content via Gemini API");

        verify(geminiClient, never()).request(any(), any());
    }

    @Test
    void transformDescriptionReturnsRecipeAlwaysWithIsRecipeTrue() throws JacksonException {
        // Given
        String description = "Mix flour and eggs. Fry on medium heat until golden.";
        GeminiRequest mockRequest = mock(GeminiRequest.class);
        GeminiExtractionResult extraction = recipeResult("Crepes");

        when(requestBuilder.buildRequestFromDescription(eq(description))).thenReturn(mockRequest);
        when(geminiClient.request(eq(mockRequest), eq(GeminiExtractionResult.class)))
                .thenReturn(GeminiResponse.success(extraction, "{\"is_recipe\": true}"));

        // When
        Transformer.Response response = transformer.transformDescription(description);

        // Then
        assertThat(response.isRecipe()).isTrue();
        assertThat(response.confidence()).isEqualTo(1.0);
        assertThat(response.recipes()).hasSize(1);
        assertThat(response.recipe().metadata().title()).isEqualTo("Crepes");
        assertThat(response.recipe().isRecipe()).isTrue();

        verify(requestBuilder).buildRequestFromDescription(eq(description));
        verify(geminiClient).request(eq(mockRequest), eq(GeminiExtractionResult.class));
    }

    @Test
    void transformDescriptionThrowsClientExceptionOnGeminiError() throws JacksonException {
        // Given
        String description = "Some description";
        GeminiRequest mockRequest = mock(GeminiRequest.class);

        when(requestBuilder.buildRequestFromDescription(eq(description))).thenReturn(mockRequest);
        when(geminiClient.request(eq(mockRequest), eq(GeminiExtractionResult.class)))
                .thenReturn(GeminiResponse.failure(GeminiResponse.Code.BLOCKED, "Blocked"));

        // When/Then
        assertThatThrownBy(() -> transformer.transformDescription(description))
                .isInstanceOf(ExtractionFailedException.class)
                .hasMessageContaining("BLOCKED");
    }

    @Test
    void transformDescriptionThrowsClientExceptionOnJacksonError() throws JacksonException {
        // Given
        String description = "Some description";

        when(requestBuilder.buildRequestFromDescription(eq(description)))
                .thenThrow(new JacksonException("serialize error") {
                });

        // When/Then
        assertThatThrownBy(() -> transformer.transformDescription(description))
                .isInstanceOf(ClientException.class)
                .hasMessageContaining("Failed to transform description via Gemini API")
                .hasCauseInstanceOf(JacksonException.class);

        verify(geminiClient, never()).request(any(), any());
    }

    @Test
    void transformHandlesComplexRecipe() throws JacksonException {
        // Given
        String htmlContent = "<html><body>Complex recipe</body></html>";
        GeminiRequest mockRequest = mock(GeminiRequest.class);

        RecipeMetadata metadata = new RecipeMetadata(
                "Complex Recipe",
                "https://example.com",
                null,
                null,
                null,
                null,
                null,
                4,
                null,
                null,
                null,
                null,
                null
        );

        List<Ingredient> ingredients = List.of(
                new Ingredient("Flour", "2", "cups", null, null, null, null),
                new Ingredient("Sugar", "1", "cup", null, null, null, null),
                new Ingredient("Eggs", "3", null, null, null, null, null)
        );

        Recipe complexRecipe = new Recipe(null, "1.0.0", "1.0.0", metadata, null, ingredients, null,
                List.of(new Instruction(1, "Mix ingredients", null, null, null)), null, null, null);

        GeminiExtractionResult extraction = new GeminiExtractionResult(true, 0.98, null, List.of(complexRecipe));

        when(requestBuilder.buildRequest(eq(htmlContent))).thenReturn(mockRequest);
        when(geminiClient.request(eq(mockRequest), eq(GeminiExtractionResult.class)))
                .thenReturn(GeminiResponse.success(extraction, "{\"is_recipe\": true}"));

        // When
        Transformer.Response response = transformer.transform(htmlContent, "https://example.com");

        // Then
        assertThat(response).isNotNull();
        assertThat(response.isRecipe()).isTrue();
        assertThat(response.recipe().ingredients()).hasSize(3);
        assertThat(response.recipe().ingredients().get(0).item()).isEqualTo("Flour");
    }

    @Test
    void transformDescriptionWithMultipleRecipes() throws JacksonException {
        // Given: description returns multiple recipes
        String description = "Two recipes: pasta and sauce";
        GeminiRequest mockRequest = mock(GeminiRequest.class);
        GeminiExtractionResult extraction = new GeminiExtractionResult(
                true, 1.0, null,
                List.of(createTestRecipe("Pasta"), createTestRecipe("Tomato Sauce"))
        );

        when(requestBuilder.buildRequestFromDescription(eq(description))).thenReturn(mockRequest);
        when(geminiClient.request(eq(mockRequest), eq(GeminiExtractionResult.class)))
                .thenReturn(GeminiResponse.success(extraction, "{\"is_recipe\": true, \"recipes\": []}"));

        // When
        Transformer.Response response = transformer.transformDescription(description);

        // Then
        assertThat(response.isRecipe()).isTrue();
        assertThat(response.recipes()).hasSize(2);
        assertThat(response.recipes().get(0).metadata().title()).isEqualTo("Pasta");
        assertThat(response.recipes().get(1).metadata().title()).isEqualTo("Tomato Sauce");
        assertThat(response.recipes()).allMatch(Recipe::isRecipe);
    }

    @Test
    void transformDescriptionWithEmptyRecipesList() throws JacksonException {
        // Given: description returns no recipes (edge case)
        String description = "Not a recipe";
        GeminiRequest mockRequest = mock(GeminiRequest.class);
        GeminiExtractionResult extraction = new GeminiExtractionResult(true, 1.0, null, List.of());

        when(requestBuilder.buildRequestFromDescription(eq(description))).thenReturn(mockRequest);
        when(geminiClient.request(eq(mockRequest), eq(GeminiExtractionResult.class)))
                .thenReturn(GeminiResponse.success(extraction, "{\"is_recipe\": true, \"recipes\": []}"));

        // When
        Transformer.Response response = transformer.transformDescription(description);

        // Then
        assertThat(response.isRecipe()).isTrue();
        assertThat(response.confidence()).isEqualTo(1.0);
        assertThat(response.recipes()).isEmpty();
    }

    @Test
    void transformWithFeedbackOnNonRecipeReturnsNonRecipeResult() throws JacksonException {
        // Given: validation error feedback loop leads to determination it's not a recipe
        String htmlContent = "<html><body>Content</body></html>";
        Recipe previousRecipe = createTestRecipe("Previous");
        String validationError = "Invalid structure";
        GeminiRequest mockRequest = mock(GeminiRequest.class);

        when(requestBuilder.buildRequest(eq(htmlContent), eq(previousRecipe), eq(validationError)))
                .thenReturn(mockRequest);
        when(geminiClient.request(eq(mockRequest), eq(GeminiExtractionResult.class)))
                .thenReturn(GeminiResponse.success(nonRecipeResult(0.3), "{\"is_recipe\": false}"));

        // When
        Transformer.Response response = transformer.transformWithFeedback(htmlContent, previousRecipe, validationError);

        // Then
        assertThat(response.isRecipe()).isFalse();
        assertThat(response.confidence()).isEqualTo(0.3);
        assertThat(response.recipes()).isEmpty();
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aRecipePageAnsweredWithoutARecipeAlerts(CapturedOutput output) throws JacksonException {
        GeminiRequest request = new GeminiRequest();
        when(requestBuilder.buildRequest("html")).thenReturn(request);
        when(geminiClient.request(request, GeminiExtractionResult.class))
                .thenReturn(GeminiResponse.success(new GeminiExtractionResult(true, 0.9, null, List.of()), "raw"));

        SaveEvent.record("page", () -> {
            transformer.transform("html", "https://example.com");
            SaveEvent.current().outcome("not_recipe", 0);
            return null;
        });

        assertThat(output.getOut()).contains("\"outcome\":\"empty_result\"", "\"validation\":\"empty\"",
                "\"severity\":\"ERROR\"");
    }

    @Test
    void transformIsNotARecipeWhenGeminiReturnsNullRecipes() throws JacksonException {
        // Given: Gemini returns null recipes list (edge case)
        String htmlContent = "<html><body>Recipe content</body></html>";
        GeminiRequest mockRequest = mock(GeminiRequest.class);
        GeminiExtractionResult extraction = new GeminiExtractionResult(true, 0.9, null, null);

        when(requestBuilder.buildRequest(eq(htmlContent))).thenReturn(mockRequest);
        when(geminiClient.request(eq(mockRequest), eq(GeminiExtractionResult.class)))
                .thenReturn(GeminiResponse.success(extraction, "{\"is_recipe\": true}"));

        // When
        Transformer.Response response = transformer.transform(htmlContent, "https://example.com");

        // Then
        assertThat(response.isRecipe()).isFalse();
        assertThat(response.cacheable()).isFalse();
        assertThat(response.recipes()).isEmpty();
        assertThat(response.recipe()).isNull();
    }

    @Test
    void transformWithOverridesUsesOverridesRequestBuilderAndPassesModelToClient() throws JacksonException {
        // Given
        String htmlContent = "<html><body>Recipe content</body></html>";
        GenerationOverrides overrides = new GenerationOverrides(0.2f, 0.5, 2048, 50, "gemini-2.5-pro", null, null, null, null, null);
        GeminiRequest mockRequest = mock(GeminiRequest.class);
        GeminiExtractionResult extraction = recipeResult("Tuned Recipe");

        when(requestBuilder.buildRequest(eq(htmlContent), eq(overrides))).thenReturn(mockRequest);
        when(geminiClient.request(eq(mockRequest), eq(GeminiExtractionResult.class), eq("gemini-2.5-pro")))
                .thenReturn(GeminiResponse.success(extraction, "{\"is_recipe\": true}"));

        // When
        Transformer.Response response = transformer.transformWithOverrides(htmlContent, overrides);

        // Then
        assertThat(response.isRecipe()).isTrue();
        assertThat(response.recipe().metadata().title()).isEqualTo("Tuned Recipe");

        verify(requestBuilder).buildRequest(eq(htmlContent), eq(overrides));
        verify(geminiClient).request(eq(mockRequest), eq(GeminiExtractionResult.class), eq("gemini-2.5-pro"));
        verify(requestBuilder, never()).buildRequest(anyString());
    }

    @Test
    void transformMarkdownWithOverridesUsesMarkdownOverridesRequestBuilder() throws JacksonException {
        String markdown = "# Cookies\n\n- 1 cup flour";
        GenerationOverrides overrides = new GenerationOverrides(0.2f, null, null, null, "gemini-2.5-pro", null, null, null, null, null);
        GeminiRequest mockRequest = mock(GeminiRequest.class);

        when(requestBuilder.buildMarkdownRequest(eq(markdown), eq(overrides))).thenReturn(mockRequest);
        when(geminiClient.request(eq(mockRequest), eq(GeminiExtractionResult.class), eq("gemini-2.5-pro")))
                .thenReturn(GeminiResponse.success(recipeResult("Cookies"), "{\"is_recipe\": true}"));

        Transformer.Response response = transformer.transformMarkdownWithOverrides(markdown, overrides);

        assertThat(response.isRecipe()).isTrue();
        assertThat(response.recipe().metadata().title()).isEqualTo("Cookies");
        verify(requestBuilder, never()).buildRequest(anyString(), any(GenerationOverrides.class));
    }

    @Test
    void transformWithOverridesPassesNullModelWhenOverridesHasNoModel() throws JacksonException {
        // Given
        String htmlContent = "<html><body>Recipe content</body></html>";
        GenerationOverrides overrides = new GenerationOverrides(0.2f, null, null, null, null, null, null, null, null, null);
        GeminiRequest mockRequest = mock(GeminiRequest.class);
        GeminiExtractionResult extraction = recipeResult("Tuned Recipe");

        when(requestBuilder.buildRequest(eq(htmlContent), eq(overrides))).thenReturn(mockRequest);
        when(geminiClient.request(eq(mockRequest), eq(GeminiExtractionResult.class), eq((String) null)))
                .thenReturn(GeminiResponse.success(extraction, "{\"is_recipe\": true}"));

        // When
        transformer.transformWithOverrides(htmlContent, overrides);

        // Then
        verify(geminiClient).request(eq(mockRequest), eq(GeminiExtractionResult.class), eq((String) null));
    }

    @Test
    void transformWithOverridesReturnsNonRecipeWhenIsRecipeIsFalse() throws JacksonException {
        // Given
        String htmlContent = "<html><body>Not a recipe</body></html>";
        GenerationOverrides overrides = new GenerationOverrides(0.9f, null, null, null, null, null, null, null, null, null);
        GeminiRequest mockRequest = mock(GeminiRequest.class);

        when(requestBuilder.buildRequest(eq(htmlContent), eq(overrides))).thenReturn(mockRequest);
        when(geminiClient.request(eq(mockRequest), eq(GeminiExtractionResult.class), eq((String) null)))
                .thenReturn(GeminiResponse.success(nonRecipeResult(0.1), "{\"is_recipe\": false}"));

        // When
        Transformer.Response response = transformer.transformWithOverrides(htmlContent, overrides);

        // Then
        assertThat(response.isRecipe()).isFalse();
        assertThat(response.confidence()).isEqualTo(0.1);
        assertThat(response.recipes()).isEmpty();
    }

    @Test
    void transformWithOverridesThrowsClientExceptionOnGeminiError() throws JacksonException {
        // Given
        String htmlContent = "<html><body>Recipe content</body></html>";
        GenerationOverrides overrides = new GenerationOverrides(0.9f, null, null, null, null, null, null, null, null, null);
        GeminiRequest mockRequest = mock(GeminiRequest.class);

        when(requestBuilder.buildRequest(eq(htmlContent), eq(overrides))).thenReturn(mockRequest);
        when(geminiClient.request(eq(mockRequest), eq(GeminiExtractionResult.class), eq((String) null)))
                .thenReturn(GeminiResponse.failure(GeminiResponse.Code.BLOCKED, "Blocked"));

        // When/Then
        assertThatThrownBy(() -> transformer.transformWithOverrides(htmlContent, overrides))
                .isInstanceOf(ClientException.class)
                .hasMessageContaining("Gemini Client returned error code: BLOCKED");
    }

    @Test
    void transformDescriptionWithOverridesUsesOverridesRequestBuilderAndPassesModelToClient() throws JacksonException {
        // Given
        String description = "Mix flour and eggs. Fry until golden.";
        GenerationOverrides overrides = new GenerationOverrides(0.3f, null, null, null, "gemini-2.0-flash", null, null, null, null, null);
        GeminiRequest mockRequest = mock(GeminiRequest.class);
        GeminiExtractionResult extraction = recipeResult("Tuned Crepes");

        when(requestBuilder.buildRequestFromDescription(eq(description), eq(overrides))).thenReturn(mockRequest);
        when(geminiClient.request(eq(mockRequest), eq(GeminiExtractionResult.class), eq("gemini-2.0-flash")))
                .thenReturn(GeminiResponse.success(extraction, "{\"is_recipe\": true}"));

        // When
        Transformer.Response response = transformer.transformDescriptionWithOverrides(description, overrides);

        // Then
        assertThat(response.isRecipe()).isTrue();
        assertThat(response.confidence()).isEqualTo(1.0);
        assertThat(response.recipe().metadata().title()).isEqualTo("Tuned Crepes");

        verify(requestBuilder).buildRequestFromDescription(eq(description), eq(overrides));
        verify(geminiClient).request(eq(mockRequest), eq(GeminiExtractionResult.class), eq("gemini-2.0-flash"));
    }

    @Test
    void transformDescriptionWithOverridesThrowsClientExceptionOnGeminiError() throws JacksonException {
        // Given
        String description = "Some description";
        GenerationOverrides overrides = new GenerationOverrides(0.3f, null, null, null, null, null, null, null, null, null);
        GeminiRequest mockRequest = mock(GeminiRequest.class);

        when(requestBuilder.buildRequestFromDescription(eq(description), eq(overrides))).thenReturn(mockRequest);
        when(geminiClient.request(eq(mockRequest), eq(GeminiExtractionResult.class), eq((String) null)))
                .thenReturn(GeminiResponse.failure(GeminiResponse.Code.BLOCKED, "Blocked"));

        // When/Then
        assertThatThrownBy(() -> transformer.transformDescriptionWithOverrides(description, overrides))
                .isInstanceOf(ClientException.class)
                .hasMessageContaining("Gemini Client returned error code: BLOCKED");
    }

    @Test
    void transformFiltersOutNullRecipesFromList() throws JacksonException {
        // Given: recipes list contains null entries
        String htmlContent = "<html><body>Recipe content</body></html>";
        GeminiRequest mockRequest = mock(GeminiRequest.class);
        List<Recipe> rawRecipes = new java.util.ArrayList<>();
        rawRecipes.add(createTestRecipe("Valid Recipe"));
        rawRecipes.add(null);  // null entry
        rawRecipes.add(createTestRecipe("Another Valid"));

        GeminiExtractionResult extraction = new GeminiExtractionResult(true, 0.95, null, rawRecipes);

        when(requestBuilder.buildRequest(eq(htmlContent))).thenReturn(mockRequest);
        when(geminiClient.request(eq(mockRequest), eq(GeminiExtractionResult.class)))
                .thenReturn(GeminiResponse.success(extraction, "{\"is_recipe\": true}"));

        // When
        Transformer.Response response = transformer.transform(htmlContent, "https://example.com");

        // Then - null should be filtered out
        assertThat(response.recipes()).hasSize(2);
        assertThat(response.recipes()).allMatch(Recipe::isRecipe);
    }

    @Test
    void transformWithoutAnyRecipeIsAnUncacheableNonRecipe() throws JacksonException {
        String html = "<html>recipe</html>";
        GeminiRequest request = requestWithConfig();
        when(requestBuilder.buildRequest(eq(html))).thenReturn(request);
        when(geminiClient.request(eq(request), eq(GeminiExtractionResult.class))).thenReturn(
                GeminiResponse.success(new GeminiExtractionResult(true, 0.9, null, List.of()), "raw"));

        Transformer.Response response = transformer.transform(html, "https://example.com");

        assertThat(response.isRecipe()).isFalse();
        assertThat(response.cacheable()).isFalse();
        assertThat(response.confidence()).isEqualTo(0.9);  // still lets adaptive cleaning retry
    }
}
