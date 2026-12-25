package net.shamansoft.cookbook.service;

import net.shamansoft.cookbook.dto.StorageInfo;
import net.shamansoft.cookbook.html.HtmlExtractor;
import net.shamansoft.cookbook.service.gemini.GeminiRestTransformer;
import net.shamansoft.recipe.model.Recipe;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RecipeServiceTest {

    @Test
    void createRecipe_storesYaml_whenRecipeDetected() throws Exception {
        // Arrange: minimal happy path with many dependencies mocked
        UrlKeyService urlKeyService = mock(UrlKeyService.class);
        StorageProvider driveService = mock(StorageProvider.class);
        when(driveService.lookUpPage(any(), any(), any())).thenReturn(mock(StorageProvider.PageLookup.class));
        StorageProviderResolver storageProviderResolver = mock(StorageProviderResolver.class);
        when(storageProviderResolver.resolve(any(net.shamansoft.cookbook.dto.StorageType.class))).thenReturn(driveService);
        StorageService storageService = mock(StorageService.class);
        RecipeStoreService recipeStoreService = mock(RecipeStoreService.class);
        RecipeParser recipeParser = mock(RecipeParser.class);
        RecipeMapper recipeMapper = mock(RecipeMapper.class);
        HtmlExtractor htmlExtractor = mock(HtmlExtractor.class);
        Transformer transformer = mock(Transformer.class);
        RecipeValidationService validationService = mock(RecipeValidationService.class);

        when(urlKeyService.generateUrlKey(anyString())).thenReturn("hash1");

        // storage info - configured (use canonical record constructor)
        StorageInfo storage = new StorageInfo(
                net.shamansoft.cookbook.dto.StorageType.GOOGLE_DRIVE,
                true,
                "token",
                null,
                null,
                Instant.now(),
                "folder1",
                null
        );

        when(storageService.getStorageInfo(anyString())).thenReturn(storage);

        when(htmlExtractor.extractHtml(anyString(), any())).thenReturn("<html><body>content</body></html>");

        Recipe recipe = mock(Recipe.class);
        when(recipe.withUserTags(any())).thenReturn(recipe);
        when(recipe.withUserNotes(any())).thenReturn(recipe);
        when(transformer.transform(anyString(), anyString())).thenReturn(Transformer.Response.recipe(recipe));

        // validation service serializes object to YAML
        when(validationService.toYaml(any(Recipe.class))).thenReturn("title: x\ningredients: []\n");

        when(driveService.resolveFileName(any(), any(), anyString(), any())).thenReturn("file.yaml");
        DriveService.UploadResult uploadResult = new DriveService.UploadResult("id1", "https://drive/file");
        when(driveService.uploadRecipeYaml(anyString(), anyString(), anyString(), anyString(), any(), any())).thenReturn(uploadResult);

        // Build service (AdaptiveCleaningTransformerService now owns cleaning; no HtmlCleaner in RecipeService)
        Compressor compressor = mock(Compressor.class);
        GeminiRestTransformer geminiRestTransformer = mock(GeminiRestTransformer.class);
        RecipeService svc = new RecipeService(urlKeyService, storageProviderResolver, storageService, recipeStoreService,
                recipeParser, recipeMapper, htmlExtractor, compressor, transformer, geminiRestTransformer,
                new RecipePostProcessor("1.0.0", java.time.Clock.systemUTC(), new RecipeAdjustmentService()),
                org.mockito.Mockito.mock(PageFingerprintService.class), java.time.Clock.systemUTC(),
                TestBilling.allowAll(), new RecipePageSaver(recipeParser, validationService, urlKeyService, java.time.Clock.systemUTC()));

        // Act
        var resp = svc.createRecipe("user1", "http://u", "rawHtml", null, "My Title");

        // Assert
        assertThat(resp.isRecipe()).isTrue();
        assertThat(resp.driveFileId()).isEqualTo("id1");
        assertThat(resp.driveFileUrl()).isEqualTo("https://drive/file");
    }

    @Test
    void createRecipe_throwsWhenNoFolder() throws IOException {
        UrlKeyService urlKeyService = mock(UrlKeyService.class);
        StorageProvider driveService = mock(StorageProvider.class);
        StorageProviderResolver storageProviderResolver = mock(StorageProviderResolver.class);
        when(storageProviderResolver.resolve(any(net.shamansoft.cookbook.dto.StorageType.class))).thenReturn(driveService);
        StorageService storageService = mock(StorageService.class);
        RecipeStoreService recipeStoreService = mock(RecipeStoreService.class);
        RecipeParser recipeParser = mock(RecipeParser.class);
        RecipeMapper recipeMapper = mock(RecipeMapper.class);
        HtmlExtractor htmlExtractor = mock(HtmlExtractor.class);
        Transformer transformer = mock(Transformer.class);
        RecipeValidationService validationService = mock(RecipeValidationService.class);

        StorageInfo storage = new StorageInfo(net.shamansoft.cookbook.dto.StorageType.GOOGLE_DRIVE,
                true, "t", null, null, Instant.now(), null, null);

        when(storageService.getStorageInfo(anyString())).thenReturn(storage);

        Compressor compressor = mock(Compressor.class);
        GeminiRestTransformer geminiRestTransformer = mock(GeminiRestTransformer.class);
        RecipeService svc = new RecipeService(urlKeyService, storageProviderResolver, storageService, recipeStoreService,
                recipeParser, recipeMapper, htmlExtractor, compressor, transformer, geminiRestTransformer,
                new RecipePostProcessor("1.0.0", java.time.Clock.systemUTC(), new RecipeAdjustmentService()),
                org.mockito.Mockito.mock(PageFingerprintService.class), java.time.Clock.systemUTC(),
                TestBilling.allowAll(), new RecipePageSaver(recipeParser, validationService, urlKeyService, java.time.Clock.systemUTC()));

        try {
            svc.createRecipe("user1", "http://u", "rawHtml", null, "title");
            throw new AssertionError("Expected StorageNotConnectedException");
        } catch (Exception e) {
            assertThat(e).isInstanceOf(net.shamansoft.cookbook.exception.StorageNotConnectedException.class);
        }
    }
}
