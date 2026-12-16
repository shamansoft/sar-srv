package net.shamansoft.cookbook.service;

import net.shamansoft.cookbook.client.GoogleDrive;
import net.shamansoft.cookbook.dto.RecipeDto;
import net.shamansoft.cookbook.dto.RecipeUpdateRequest;
import net.shamansoft.cookbook.dto.StorageInfo;
import net.shamansoft.cookbook.dto.StorageType;
import net.shamansoft.cookbook.exception.InvalidRecipeFormatException;
import net.shamansoft.cookbook.exception.InvalidRecipeUpdateException;
import net.shamansoft.cookbook.exception.RecipeNotFoundException;
import net.shamansoft.cookbook.html.HtmlExtractor;
import net.shamansoft.cookbook.service.gemini.GeminiRestTransformer;
import net.shamansoft.recipe.model.Recipe;
import net.shamansoft.recipe.model.RecipeMetadata;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.http.HttpStatus;

import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Tests for {@link RecipeService#updateRecipe} (PATCH /v1/recipes/{id}) and for keeping user data when an
 * extraction overwrites an existing file. Uses the real YAML parser, serializer and mapper.
 */
class RecipeServiceUpdateTest {

    private static final String USER_ID = "user-1";
    private static final String TOKEN = "token";
    private static final String FILE_ID = "file-1";
    private static final String MODIFIED = "2026-11-15T10:00:00Z";

    private static final String STORED_YAML = """
            is_recipe: true
            schema_version: "1.0.0"
            recipe_version: "1.0.0"
            metadata:
              title: "Pancakes"
              source: "https://example.com/pancakes"
              tags:
              - "Breakfast"
            ingredients:
            - item: "flour"
            instructions:
            - description: "Mix and fry"
            custom_key: "kept as is"
            """;

    private StorageProvider provider;
    private StorageService storageService;
    private UrlKeyService urlKeyService;
    private RecipeStoreService recipeStoreService;
    private StorageProviderResolver resolver;
    private RecipeService service;
    private final RecipeParser parser = new RecipeParser();

    @BeforeEach
    void setUp() {
        provider = mock(StorageProvider.class);
        storageService = mock(StorageService.class);
        resolver = mock(StorageProviderResolver.class);
        when(resolver.resolve(any(StorageType.class))).thenReturn(provider);
        when(storageService.getStorageInfo(USER_ID)).thenReturn(StorageInfo.builder()
                .type(StorageType.GOOGLE_DRIVE)
                .connected(true)
                .accessToken(TOKEN)
                .connectedAt(Instant.now())
                .folderId("folder")
                .build());
        when(provider.getFileMetadata(TOKEN, FILE_ID))
                .thenReturn(new GoogleDrive.DriveFileMetadata(FILE_ID, "pancakes.yaml", "application/x-yaml", MODIFIED));

        urlKeyService = mock(UrlKeyService.class);
        recipeStoreService = mock(RecipeStoreService.class);
        service = newService(Clock.systemUTC());
    }

    private final HtmlExtractor htmlExtractor = mock(HtmlExtractor.class);
    private final PageFingerprintService pageFingerprintService = mock(PageFingerprintService.class);

    private RecipeService newService(Clock clock) {
        return new RecipeService(urlKeyService, resolver, storageService,
                recipeStoreService, parser, new RecipeMapper(), htmlExtractor,
                mock(Compressor.class), mock(Transformer.class), new RecipeValidationService(),
                mock(GeminiRestTransformer.class),
                new RecipePostProcessor("1.0.0", Clock.systemUTC(), new RecipeAdjustmentService()),
                pageFingerprintService, clock,
                TestBilling.allowAll(), saver(clock));
    }

    private RecipePageSaver saver(Clock clock) {
        return new RecipePageSaver(parser, new RecipeValidationService(), urlKeyService, clock);
    }

    private String writtenYaml() {
        ArgumentCaptor<String> content = ArgumentCaptor.forClass(String.class);
        verify(provider).updateFileContent(eq(TOKEN), eq(FILE_ID), content.capture());
        return content.getValue();
    }

    @Test
    void setsNormalizedTagsAndKeepsOtherFields() {
        when(provider.getFileContent(TOKEN, FILE_ID)).thenReturn(STORED_YAML);

        RecipeDto dto = service.updateRecipe(USER_ID, FILE_ID,
                RecipeUpdateRequest.withUserTags(List.of(" Weeknight ", "KIDS", "weeknight", "", "  ")));

        assertThat(dto.getUserTags()).containsExactly("weeknight", "kids");
        assertThat(dto.getTags()).containsExactly("Breakfast");
        assertThat(dto.getId()).isEqualTo(FILE_ID);
        assertThat(dto.getLastModified()).isEqualTo(MODIFIED);

        String yaml = writtenYaml();
        assertThat(yaml).contains("user_tags:").contains("custom_key: \"kept as is\"");
        Recipe stored = parser.parse(yaml);
        assertThat(stored.userTags()).containsExactly("weeknight", "kids");
        assertThat(stored.metadata().title()).isEqualTo("Pancakes");
        assertThat(stored.metadata().tags()).containsExactly("Breakfast");
        assertThat(stored.ingredients()).hasSize(1);
    }

    @Test
    void replacesExistingTags() {
        when(provider.getFileContent(TOKEN, FILE_ID))
                .thenReturn(STORED_YAML + "user_tags:\n- \"old\"\n- \"older\"\n");

        RecipeDto dto = service.updateRecipe(USER_ID, FILE_ID, RecipeUpdateRequest.withUserTags(List.of("new")));

        assertThat(dto.getUserTags()).containsExactly("new");
        assertThat(parser.parse(writtenYaml()).userTags()).containsExactly("new");
    }

    @Test
    void emptyListClearsTagsAndRemovesKey() {
        when(provider.getFileContent(TOKEN, FILE_ID)).thenReturn(STORED_YAML + "user_tags:\n- \"old\"\n");

        RecipeDto dto = service.updateRecipe(USER_ID, FILE_ID, RecipeUpdateRequest.withUserTags(List.of()));

        assertThat(dto.getUserTags()).isEmpty();
        assertThat(writtenYaml()).doesNotContain("user_tags").contains("custom_key");
    }

    @Test
    void nullTagsClearTags() {
        when(provider.getFileContent(TOKEN, FILE_ID)).thenReturn(STORED_YAML + "user_tags:\n- \"old\"\n");

        RecipeDto dto = service.updateRecipe(USER_ID, FILE_ID, RecipeUpdateRequest.withUserTags(null));

        assertThat(dto.getUserTags()).isEmpty();
        assertThat(writtenYaml()).doesNotContain("user_tags");
    }

    @Test
    void setsUserNotesAndKeepsTags() {
        when(provider.getFileContent(TOKEN, FILE_ID)).thenReturn(STORED_YAML + "user_tags:\n- \"kept\"\n");

        RecipeDto dto = service.updateRecipe(USER_ID, FILE_ID,
                RecipeUpdateRequest.withUserNotes("Less sugar.\n\nBake 5 min more.  \n"));

        assertThat(dto.getUserNotes()).isEqualTo("Less sugar.\n\nBake 5 min more.");
        assertThat(dto.getUserTags()).containsExactly("kept");
        assertThat(dto.getNotes()).isEqualTo("");
        Recipe stored = parser.parse(writtenYaml());
        assertThat(stored.userNotes()).isEqualTo("Less sugar.\n\nBake 5 min more.");
        assertThat(stored.userTags()).containsExactly("kept");
        assertThat(stored.notes()).isEmpty();
    }

    @Test
    void tagsOnlyUpdateLeavesUserNotesUnchanged() {
        when(provider.getFileContent(TOKEN, FILE_ID)).thenReturn(STORED_YAML + "user_notes: \"mine\"\n");

        service.updateRecipe(USER_ID, FILE_ID, RecipeUpdateRequest.withUserTags(List.of("a")));

        assertThat(parser.parse(writtenYaml()).userNotes()).isEqualTo("mine");
    }

    @Test
    void blankOrNullNotesClearNoteAndRemoveKey() {
        for (String cleared : new String[]{"", "  \n ", null}) {
            org.mockito.Mockito.clearInvocations(provider);
            when(provider.getFileContent(TOKEN, FILE_ID)).thenReturn(STORED_YAML + "user_notes: \"old\"\n");

            RecipeDto dto = service.updateRecipe(USER_ID, FILE_ID, RecipeUpdateRequest.withUserNotes(cleared));

            assertThat(dto.getUserNotes()).isNull();
            assertThat(writtenYaml()).doesNotContain("user_notes").contains("custom_key");
        }
    }

    @Test
    void tooLongNoteIsRejectedBeforeAnyIo() {
        assertThatThrownBy(() -> service.updateRecipe(USER_ID, FILE_ID,
                RecipeUpdateRequest.withUserNotes("x".repeat(5001))))
                .isInstanceOf(InvalidRecipeUpdateException.class);
        verify(provider, never()).getFileContent(anyString(), anyString());
    }

    @Test
    void emptyRequestIsRejectedBeforeAnyIo() {
        assertThatThrownBy(() -> service.updateRecipe(USER_ID, FILE_ID, new RecipeUpdateRequest()))
                .isInstanceOf(InvalidRecipeUpdateException.class);
        assertThatThrownBy(() -> service.updateRecipe(USER_ID, FILE_ID, null))
                .isInstanceOf(InvalidRecipeUpdateException.class);
        verifyNoInteractions(storageService, provider);
    }

    @Test
    void tooManyTagsIsRejectedBeforeAnyIo() {
        String[] tags = new String[UserTags.MAX_TAGS + 1];
        Arrays.setAll(tags, i -> "tag" + i);

        assertThatThrownBy(() -> service.updateRecipe(USER_ID, FILE_ID,
                RecipeUpdateRequest.withUserTags(List.of(tags))))
                .isInstanceOf(InvalidRecipeUpdateException.class);
        verifyNoInteractions(storageService, provider);
    }

    @Test
    void missingFileIsNotFound() {
        when(provider.getFileContent(TOKEN, FILE_ID))
                .thenThrow(HttpClientErrorException.create(HttpStatus.NOT_FOUND, "Not Found", null, null, null));

        assertThatThrownBy(() -> service.updateRecipe(USER_ID, FILE_ID,
                RecipeUpdateRequest.withUserTags(List.of("a"))))
                .isInstanceOf(RecipeNotFoundException.class);
        verify(provider, never()).updateFileContent(anyString(), anyString(), anyString());
    }

    @Test
    void invalidStoredFileIsNotOverwritten() {
        when(provider.getFileContent(TOKEN, FILE_ID)).thenReturn("- just\n- a list\n");

        assertThatThrownBy(() -> service.updateRecipe(USER_ID, FILE_ID,
                RecipeUpdateRequest.withUserTags(List.of("a"))))
                .isInstanceOf(InvalidRecipeFormatException.class);
        verify(provider, never()).updateFileContent(anyString(), anyString(), anyString());
    }

    // ---- re-extraction keeps user data ----------------------------------------

    private static Recipe extracted() {
        return new Recipe(true, "1.0.0", "1.0.0",
                new RecipeMetadata("Pancakes", "https://example.com/pancakes", null, null, null, null,
                        List.of("Breakfast"), null, null, null, null, null, null),
                null, List.of(), null, List.of(), null, null, null);
    }

    @Test
    void withExistingUserData_copiesTagsFromOverwrittenFile() {
        Recipe result = saver(Clock.systemUTC()).withExistingUserData(extracted(),
                Optional.of(STORED_YAML + "user_tags:\n- \"weeknight\"\n"));

        assertThat(result.userTags()).containsExactly("weeknight");
        assertThat(result.metadata().tags()).containsExactly("Breakfast");
    }

    @Test
    void withExistingUserData_noFileMeansNoTags() {
        Recipe fromLlm = extracted().withUserTags(List.of("should-not-be-stored"));

        assertThat(saver(Clock.systemUTC()).withExistingUserData(fromLlm, Optional.empty()).userTags()).isEmpty();
    }

    @Test
    void withExistingUserData_unreadableFileMeansNoTags() {
        assertThat(saver(Clock.systemUTC()).withExistingUserData(extracted(), Optional.of("not: [valid")).userTags()).isEmpty();
    }

    @Test
    void withExistingUserData_copiesNoteFromOverwrittenFile() {
        Recipe result = saver(Clock.systemUTC()).withExistingUserData(extracted(),
                Optional.of(STORED_YAML + "user_notes: \"Less sugar\"\n"));

        assertThat(result.userNotes()).isEqualTo("Less sugar");
    }

    @Test
    void withExistingUserData_noFileMeansNoNote() {
        Recipe fromLlm = extracted().withUserNotes("should-not-be-stored");

        assertThat(saver(Clock.systemUTC()).withExistingUserData(fromLlm, Optional.empty()).userNotes()).isEmpty();
    }

    @Test
    void createRecipe_overwritingFileKeepsItsUserNotes() throws Exception {
        when(urlKeyService.generateUrlKey(anyString())).thenReturn("hash");
        when(recipeStoreService.findCachedRecipes("hash"))
                .thenReturn(Optional.of(RecipeStoreService.CachedRecipes.valid(List.of(extracted()), null, java.time.Instant.now())));
        when(provider.resolveFileName(any(), any(), eq("Pancakes"), any())).thenReturn("pancakes.yaml");
        when(provider.findRecipeYaml(TOKEN, "folder", "pancakes.yaml"))
                .thenReturn(Optional.of(STORED_YAML + "user_notes: \"Less sugar\"\n"));
        when(provider.uploadRecipeYaml(eq(TOKEN), eq("folder"), eq("pancakes.yaml"), anyString(), any()))
                .thenReturn(new DriveService.UploadResult(FILE_ID, "https://drive/file"));

        service.createRecipe(USER_ID, "https://example.com/pancakes", null, null, null);

        ArgumentCaptor<String> content = ArgumentCaptor.forClass(String.class);
        verify(provider).uploadRecipeYaml(eq(TOKEN), eq("folder"), eq("pancakes.yaml"), content.capture(), any());
        assertThat(parser.parse(content.getValue()).userNotes()).isEqualTo("Less sugar");
    }

    @Test
    void createRecipe_overwritingFileKeepsItsUserTags() throws Exception {
        when(urlKeyService.generateUrlKey(anyString())).thenReturn("hash");
        when(recipeStoreService.findCachedRecipes("hash"))
                .thenReturn(Optional.of(RecipeStoreService.CachedRecipes.valid(List.of(extracted()), null, java.time.Instant.now())));
        when(provider.resolveFileName(any(), any(), eq("Pancakes"), any())).thenReturn("pancakes.yaml");
        when(provider.findRecipeYaml(TOKEN, "folder", "pancakes.yaml"))
                .thenReturn(Optional.of(STORED_YAML + "user_tags:\n- \"weeknight\"\n"));
        when(provider.uploadRecipeYaml(eq(TOKEN), eq("folder"), eq("pancakes.yaml"), anyString(), any()))
                .thenReturn(new DriveService.UploadResult(FILE_ID, "https://drive/file"));

        service.createRecipe(USER_ID, "https://example.com/pancakes", null, null, null);

        ArgumentCaptor<String> content = ArgumentCaptor.forClass(String.class);
        verify(provider).uploadRecipeYaml(eq(TOKEN), eq("folder"), eq("pancakes.yaml"), content.capture(), any());
        assertThat(parser.parse(content.getValue()).userTags()).containsExactly("weeknight");
    }

    @Test
    void createRecipe_failedLookupOfExistingFileStillSaves() throws Exception {
        when(urlKeyService.generateUrlKey(anyString())).thenReturn("hash");
        when(recipeStoreService.findCachedRecipes("hash"))
                .thenReturn(Optional.of(RecipeStoreService.CachedRecipes.valid(List.of(extracted()), null, java.time.Instant.now())));
        when(provider.resolveFileName(any(), any(), eq("Pancakes"), any())).thenReturn("pancakes.yaml");
        when(provider.findRecipeYaml(TOKEN, "folder", "pancakes.yaml"))
                .thenThrow(new IllegalStateException("drive 503"));
        when(provider.uploadRecipeYaml(eq(TOKEN), eq("folder"), eq("pancakes.yaml"), anyString(), any()))
                .thenReturn(new DriveService.UploadResult(FILE_ID, "https://drive/file"));

        service.createRecipe(USER_ID, "https://example.com/pancakes", null, null, null);

        ArgumentCaptor<String> content = ArgumentCaptor.forClass(String.class);
        verify(provider).uploadRecipeYaml(eq(TOKEN), eq("folder"), eq("pancakes.yaml"), content.capture(), any());
        assertThat(parser.parse(content.getValue()).userTags()).isEmpty();
    }

    private static final String PANCAKES_URL = "https://example.com/pancakes?utm_source=feed";

    private Recipe uploadedFor(StorageProvider.SourceTag tag) {
        ArgumentCaptor<String> content = ArgumentCaptor.forClass(String.class);
        verify(provider).uploadRecipeYaml(eq(TOKEN), eq("folder"), anyString(), content.capture(), eq(tag));
        return parser.parse(content.getValue());
    }

    private void stubPageSave(RecipeStoreService.CachedRecipes cached) throws Exception {
        when(urlKeyService.generateUrlKey(anyString())).thenReturn("hash");
        when(urlKeyService.normalizeUrl(anyString()))
                .thenAnswer(inv -> new UrlKeyService().normalizeUrl(inv.getArgument(0)));
        when(recipeStoreService.findCachedRecipes("hash")).thenReturn(Optional.of(cached));
        when(provider.resolveFileName(any(), any(), anyString(), any())).thenReturn("pancakes.yaml");
        when(provider.uploadRecipeYaml(eq(TOKEN), eq("folder"), anyString(), anyString(), any()))
                .thenReturn(new DriveService.UploadResult(FILE_ID, "https://drive/file"));
    }

    @Test
    void createRecipe_cacheHitWritesTheCacheEntryTimeAndSourceHash() throws Exception {
        Instant cachedAt = Instant.parse("2026-11-01T08:30:00.123Z");
        stubPageSave(new RecipeStoreService.CachedRecipes(true, List.of(extracted()), null, cachedAt));
        service = newService(Clock.fixed(Instant.parse("2026-12-08T00:00:00Z"), java.time.ZoneOffset.UTC));

        service.createRecipe(USER_ID, PANCAKES_URL, null, null, null);

        String pageKey = PageKey.forUrl(new UrlKeyService(), "https://example.com/pancakes");
        Recipe stored = uploadedFor(new StorageProvider.SourceTag(pageKey, 1));
        assertThat(stored.metadata().extractedAt()).isEqualTo(Instant.parse("2026-11-01T08:30:00Z"));
        assertThat(stored.metadata().sourceHash()).isEqualTo(RecipeSourceHash.of(extracted()));
    }

    @Test
    void createRecipe_withoutACacheTimeWritesNowAndKeepsTheExistingCreationDate() throws Exception {
        stubPageSave(RecipeStoreService.CachedRecipes.valid(List.of(extracted()), "fp", null));
        when(pageFingerprintService.fingerprint(any())).thenReturn("fp");
        when(provider.findRecipeYaml(TOKEN, "folder", "pancakes.yaml")).thenReturn(Optional.of(
                STORED_YAML.replace("  tags:", "  date_created: \"2025-03-04\"\n  tags:")
                        + "user_notes: \"Less sugar\"\n"));
        service = newService(Clock.fixed(Instant.parse("2026-12-08T09:10:11.999Z"), java.time.ZoneOffset.UTC));

        service.createRecipe(USER_ID, PANCAKES_URL, null, null, null);

        Recipe stored = uploadedFor(new StorageProvider.SourceTag(
                PageKey.forUrl(new UrlKeyService(), PANCAKES_URL), 1));
        assertThat(stored.metadata().extractedAt()).isEqualTo(Instant.parse("2026-12-08T09:10:11Z"));
        assertThat(stored.metadata().dateCreated()).isEqualTo(java.time.LocalDate.of(2025, 3, 4));
        assertThat(stored.userNotes()).isEqualTo("Less sugar");
        assertThat(stored.metadata().sourceHash()).isEqualTo(RecipeSourceHash.of(extracted()));
    }

    @Test
    void createRecipe_tagsEachOutputOfAMultiRecipePage() throws Exception {
        Recipe second = new Recipe(true, "1.0.0", "1.0.0",
                new RecipeMetadata("Syrup", "https://example.com/pancakes", null, null, null, null,
                        List.of(), null, null, null, null, null, null),
                null, List.of(), null, List.of(), null, null, null);
        stubPageSave(RecipeStoreService.CachedRecipes.valid(List.of(extracted(), second), null, Instant.now()));

        service.createRecipe(USER_ID, PANCAKES_URL, null, null, null);

        String pageKey = PageKey.forUrl(new UrlKeyService(), PANCAKES_URL);
        assertThat(uploadedFor(new StorageProvider.SourceTag(pageKey, 1)).metadata().title()).isEqualTo("Pancakes");
        assertThat(uploadedFor(new StorageProvider.SourceTag(pageKey, 2)).metadata().title()).isEqualTo("Syrup");
        verify(provider).resolveFileName(TOKEN, "folder", "Syrup", new StorageProvider.SourceTag(pageKey, 2));
    }
}
