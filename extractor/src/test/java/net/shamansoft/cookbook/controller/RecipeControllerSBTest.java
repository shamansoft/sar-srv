package net.shamansoft.cookbook.controller;

import net.shamansoft.cookbook.client.ClientException;
import net.shamansoft.cookbook.client.GoogleDrive;
import net.shamansoft.cookbook.config.TestFirebaseConfig;
import net.shamansoft.cookbook.dto.RecipeResponse;
import net.shamansoft.cookbook.dto.Request;
import net.shamansoft.cookbook.exception.UrlFetchException;
import net.shamansoft.cookbook.dto.StorageInfo;
import net.shamansoft.cookbook.dto.StorageType;
import net.shamansoft.cookbook.dto.UrlRecipeRequest;
import net.shamansoft.cookbook.entitlement.EntitlementService;
import net.shamansoft.cookbook.entitlement.PageSaveBilling;
import net.shamansoft.cookbook.html.HtmlCleaner;
import net.shamansoft.cookbook.html.HtmlExtractor;
import net.shamansoft.cookbook.html.PageContent;
import net.shamansoft.cookbook.html.strategy.Strategy;
import net.shamansoft.cookbook.service.Compressor;
import net.shamansoft.cookbook.service.UrlKeyService;
import net.shamansoft.cookbook.service.DriveService;
import net.shamansoft.cookbook.service.RecipeStoreService;
import net.shamansoft.cookbook.service.RecipeValidationService;
import net.shamansoft.cookbook.service.StorageService;
import net.shamansoft.cookbook.service.TokenService;
import net.shamansoft.cookbook.service.Transformer;
import net.shamansoft.cookbook.service.UserProfileService;
import net.shamansoft.recipe.model.Ingredient;
import net.shamansoft.recipe.model.Instruction;
import net.shamansoft.recipe.model.Recipe;
import net.shamansoft.recipe.model.RecipeMetadata;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.client.HttpClientErrorException;

import javax.naming.AuthenticationException;
import java.io.IOException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureTestRestTemplate
@Import(TestFirebaseConfig.class)
class RecipeControllerSBTest {

    public static final String RECIPE_PATH = "/v1/recipes";
    @Autowired
    private TestRestTemplate restTemplate;

    @MockitoBean
    private HtmlExtractor htmlExtractor;

    @MockitoBean
    private HtmlCleaner htmlPreprocessor;

    @MockitoBean
    private Transformer transformer;

    @MockitoBean
    private DriveService googleDriveService;

    @MockitoBean
    private TokenService tokenService;

    @MockitoBean
    private RecipeStoreService recipeStoreService;

    @MockitoBean
    private UrlKeyService urlKeyService;

    @MockitoBean
    private UserProfileService userProfileService;

    @MockitoBean
    private StorageService storageService;

    @MockitoBean
    private Compressor compressor;

    @MockitoBean
    private RecipeValidationService validationService;

    @MockitoBean
    private EntitlementService entitlementService;

    @MockitoBean
    private PageSaveBilling pageSaveBilling;

    @BeforeEach
    void setUp() throws Exception {
        // Set up storage service mock - default to having storage configured
        StorageInfo mockStorageInfo = StorageInfo.builder()
                .type(StorageType.GOOGLE_DRIVE)
                .connected(true)
                .accessToken("mock-access-token")
                .refreshToken("mock-refresh-token")
                .expiresAt(Instant.now().plusSeconds(3600))
                .connectedAt(Instant.now())
                .folderId("mock-folder-id")
                .build();

        when(storageService.getStorageInfo(anyString()))
                .thenReturn(mockStorageInfo);
        when(storageService.isStorageConnected(anyString()))
                .thenReturn(true);

        // Set up default mock behavior for store services
        when(recipeStoreService.findCachedRecipes(anyString()))
                .thenReturn(Optional.empty());

        // Set up content hash service mock
        when(urlKeyService.generateUrlKey(anyString()))
                .thenReturn("mock-hash");

        // Set up UserProfileService to fall back to header tokens
        when(userProfileService.getValidOAuthToken(anyString()))
                .thenThrow(new Exception("No OAuth token in profile"));

        // Set up validation service mock
        when(validationService.toYaml(any(Recipe.class)))
                .thenReturn("transformed content");

        // Billing is not under test here: every page save goes through uncharged
        when(pageSaveBilling.begin(anyString(), anyString()))
                .thenReturn(org.mockito.Mockito.mock(PageSaveBilling.PageSave.class));

        // Set up HtmlCleaner mock to return cleaned HTML
        when(htmlPreprocessor.process(anyString(), anyString()))
                .thenAnswer(invocation -> {
                    String html = invocation.getArgument(0);
                    int size = html.length();
                    return new HtmlCleaner.Results(html, size, size, 1.0, Strategy.DISABLED,
                            "Test metrics");
                });
    }

    private HttpHeaders createHeadersWithOAuthToken() {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Google-Token", "test-oauth-token");
        headers.setBearerAuth("test-firebase-token");
        return headers;
    }

    @Test
    void healthEndpointReturnsOk() {
        ResponseEntity<String> response = restTemplate.getForEntity("/", String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isEqualTo("OK");
    }

    @Test
    void helloEndpointReturnsGreetingWithName() {
        ResponseEntity<String> response = restTemplate.getForEntity("/hello/John", String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isEqualTo("Hello, Cookbook user John!");
    }

    @Test
    void createRecipeFromCompressedHtml() throws IOException, AuthenticationException {
        Request request = new Request("compressed html", "Title", "http://example.com");
        Recipe testRecipe = createTestRecipe();
        when(compressor.decompress("compressed html")).thenReturn("raw html");
        when(htmlExtractor.extractHtml("http://example.com", "raw html")).thenReturn("raw html");
        when(transformer.transform(eq("raw html"), anyString()))
                .thenReturn(Transformer.Response.recipe(testRecipe));
        when(googleDriveService.generateFileName("Title")).thenReturn("Title.yaml");
        when(googleDriveService.uploadRecipeYaml(any(), any(), any(), any(), any(), any()))
                .thenReturn(new DriveService.UploadResult("file-id", "http://example.com/file-id"));

        HttpEntity<Request> requestEntity = new HttpEntity<>(request, createHeadersWithOAuthToken());
        ResponseEntity<RecipeResponse> response = restTemplate.postForEntity(
                RECIPE_PATH + "?compression=gzip",
                requestEntity,
                RecipeResponse.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody())
                .extracting(RecipeResponse::title, RecipeResponse::url, RecipeResponse::isRecipe)
                .containsExactly("Test Recipe", "http://example.com", true);
    }

    @Test
    void createRecipeFromUrl() throws IOException, AuthenticationException {
        Request request = new Request(null, "Title", "http://example.com");
        Recipe testRecipe = createTestRecipe();
        when(htmlExtractor.extractHtml(eq("http://example.com"), isNull())).thenReturn("raw html");
        when(transformer.transform(eq("raw html"), anyString()))
                .thenReturn(Transformer.Response.recipe(testRecipe));
        when(googleDriveService.generateFileName("Title")).thenReturn("Title.yaml");
        when(googleDriveService.uploadRecipeYaml(any(), any(), any(), any(), any(), any()))
                .thenReturn(new DriveService.UploadResult("file-id", "http://example.com/file-id"));

        HttpEntity<Request> requestEntity = new HttpEntity<>(request, createHeadersWithOAuthToken());
        ResponseEntity<RecipeResponse> response = restTemplate.postForEntity(
                RECIPE_PATH,
                requestEntity,
                RecipeResponse.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody())
                .extracting(RecipeResponse::title, RecipeResponse::url, RecipeResponse::isRecipe)
                .containsExactly("Test Recipe", "http://example.com", true);
    }

    @Test
    void urlEndpoint_extractsMarkdownFallbackContent() throws IOException {
        UrlRecipeRequest request = new UrlRecipeRequest("http://example.com", "Title");
        when(htmlExtractor.fetchWithFallback("http://example.com")).thenReturn(PageContent.markdown("# md"));
        when(transformer.transformMarkdown("# md", "http://example.com"))
                .thenReturn(Transformer.Response.recipe(createTestRecipe()));
        when(googleDriveService.generateFileName(anyString())).thenReturn("Title.yaml");
        when(googleDriveService.uploadRecipeYaml(any(), any(), any(), any(), any(), any()))
                .thenReturn(new DriveService.UploadResult("file-id", "http://example.com/file-id"));

        ResponseEntity<RecipeResponse> response = restTemplate.postForEntity(
                RECIPE_PATH + "/url",
                new HttpEntity<>(request, createHeadersWithOAuthToken()),
                RecipeResponse.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody())
                .extracting(RecipeResponse::title, RecipeResponse::url, RecipeResponse::isRecipe)
                .containsExactly("Test Recipe", "http://example.com", true);
    }

    @Test
    void urlEndpoint_returns422_whenPageCannotBeFetched() throws IOException {
        UrlRecipeRequest request = new UrlRecipeRequest("http://example.com", null);
        when(htmlExtractor.fetchWithFallback("http://example.com"))
                .thenThrow(new UrlFetchException("http://example.com", 403));

        ResponseEntity<Map> response = restTemplate.postForEntity(
                RECIPE_PATH + "/url",
                new HttpEntity<>(request, createHeadersWithOAuthToken()),
                Map.class);

        assertThat(response.getStatusCode().value()).isEqualTo(422);
    }

    @Test
    void urlEndpoint_returns400_whenUrlIsNotAbsoluteHttp() {
        for (String url : new String[]{"preppykitchen.com/cookies", "hello", "ftp://example.com/x", "file:///tmp/x"}) {
            ResponseEntity<Map> response = restTemplate.postForEntity(
                    RECIPE_PATH + "/url",
                    new HttpEntity<>(new UrlRecipeRequest(url, null), createHeadersWithOAuthToken()),
                    Map.class);

            assertThat(response.getStatusCode()).as(url).isEqualTo(HttpStatus.BAD_REQUEST);
        }
    }

    @Test
    void urlEndpoint_returns400_whenUrlMissing() {
        ResponseEntity<Map> response = restTemplate.postForEntity(
                RECIPE_PATH + "/url",
                new HttpEntity<>(new UrlRecipeRequest(" ", "Title"), createHeadersWithOAuthToken()),
                Map.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody().get("error")).isEqualTo("Validation Error");
    }

    @Test
    void createRecipe_returns_500_when_transform_throws_ClientException() throws IOException {
        Request request = new Request("raw html", "Title", "http://example.com");
        when(htmlExtractor.extractHtml("http://example.com", "raw html")).thenReturn("raw html");
        when(transformer.transform(eq("raw html"), anyString()))
                .thenThrow(new ClientException("Transformation error"));

        HttpEntity<Request> requestEntity = new HttpEntity<>(request, createHeadersWithOAuthToken());
        ResponseEntity<Map> response = restTemplate.postForEntity(
                RECIPE_PATH,
                requestEntity,
                Map.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().get("error")).isEqualTo("Internal Server Error");
    }

    @Test
    void invalidRequestReturnsBadRequest() {
        Request request = new Request(null, null, null);

        HttpEntity<Request> requestEntity = new HttpEntity<>(request, createHeadersWithOAuthToken());
        ResponseEntity<Map> response = restTemplate.postForEntity(
                RECIPE_PATH,
                requestEntity,
                Map.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().get("error")).isEqualTo("Validation Error");
        assertThat(response.getBody().get("validationErrors")).isNotNull();
    }

    @Test
    void createRecipe_withDecompressionFailure_shouldThrowException() throws IOException, AuthenticationException {
        // Given: ?compression=gzip triggers decompression; decompression fails → fallback to URL fetch → also fails → 400
        Request request = new Request("compressed html", "Title", "http://example.com");
        when(compressor.decompress("compressed html")).thenThrow(new IOException("Decompression failed"));
        when(htmlExtractor.extractHtml(eq("http://example.com"), isNull()))
                .thenThrow(new IOException("URL fetch also failed"));

        // When/Then
        HttpEntity<Request> requestEntity = new HttpEntity<>(request, createHeadersWithOAuthToken());
        ResponseEntity<Map> response = restTemplate.postForEntity(
                RECIPE_PATH + "?compression=gzip",
                requestEntity,
                Map.class);

        // Assert
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody().get("error")).isEqualTo("IO Error");
    }

    @Test
    void createRecipe_withNoneCompression_shouldSkipDecompression() throws IOException, AuthenticationException {
        // Given
        Request request = new Request("raw html", "Title", "http://example.com");
        Recipe testRecipe = createTestRecipe();
        when(htmlExtractor.extractHtml("http://example.com", "raw html")).thenReturn("raw html");
        when(transformer.transform(eq("raw html"), anyString()))
                .thenReturn(Transformer.Response.recipe(testRecipe));
        when(googleDriveService.generateFileName("Title")).thenReturn("Title.yaml");
        when(googleDriveService.uploadRecipeYaml(any(), any(), any(), any(), any(), any()))
                .thenReturn(new DriveService.UploadResult("file-id", "http://example.com/file-id"));

        // When
        HttpEntity<Request> requestEntity = new HttpEntity<>(request, createHeadersWithOAuthToken());
        ResponseEntity<RecipeResponse> response = restTemplate.postForEntity(
                RECIPE_PATH + "?compression=none",
                requestEntity,
                RecipeResponse.class);

        // Then
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody().isRecipe()).isTrue();
    }

    @Test
    void createRecipe_whenContentIsNotRecipe_shouldNotStoreToDrive() throws IOException, AuthenticationException {
        // Given
        Request request = new Request(null, "Title", "http://example.com");
        when(htmlExtractor.extractHtml(eq("http://example.com"), isNull())).thenReturn("raw html");
        when(transformer.transform(eq("raw html"), anyString())).thenReturn(Transformer.Response.notRecipe());

        // When
        HttpEntity<Request> requestEntity = new HttpEntity<>(request, createHeadersWithOAuthToken());
        ResponseEntity<RecipeResponse> response = restTemplate.postForEntity(
                RECIPE_PATH,
                requestEntity,
                RecipeResponse.class);

        // Then
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody().isRecipe()).isFalse();
        assertThat(response.getBody().driveFileId()).isNull();
        assertThat(response.getBody().driveFileUrl()).isNull();
    }

    @Test
    void createRecipe_whenStorageServiceFailsWithGenericException_shouldReturnInternalServerError()
            throws Exception {
        // Given
        Request request = new Request(null, "Title", "http://example.com");
        when(storageService.getStorageInfo(anyString()))
                .thenThrow(new RuntimeException("Storage service error"));

        // When
        HttpEntity<Request> requestEntity = new HttpEntity<>(request, createHeadersWithOAuthToken());
        ResponseEntity<Map> response = restTemplate.postForEntity(
                RECIPE_PATH,
                requestEntity,
                Map.class);

        // Then
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(response.getBody().get("error")).isEqualTo("Internal Server Error");
    }

    @Test
    void createRecipe_whenUrlFetchFails_shouldReturnBadRequest() throws IOException {
        // Given
        Request request = new Request(null, "Title", "http://example.com");
        when(htmlExtractor.extractHtml(eq("http://example.com"), isNull()))
                .thenThrow(new IOException("Failed to fetch URL"));

        // When
        HttpEntity<Request> requestEntity = new HttpEntity<>(request, createHeadersWithOAuthToken());
        ResponseEntity<Map> response = restTemplate.postForEntity(
                RECIPE_PATH,
                requestEntity,
                Map.class);

        // Then
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody().get("error")).isEqualTo("IO Error");
    }

    @Test
    @SuppressWarnings("unchecked")
    void listRecipes_returnsCategoryTagsAndLanguage_includingForOldFilesWithoutThem() {
        // Given: one stored file with category/tags/language and one older file without those keys
        String newYaml = """
                schema_version: "1.0.0"
                recipe_version: "1.0.0"
                metadata:
                  title: "Zupa ogórkowa"
                  source: "https://example.com/zupa"
                  language: "pl"
                  category: ["zupy", "Lunch"]
                  tags: ["vegetarian"]
                ingredients:
                  - item: "ogórki"
                instructions:
                  - step: 1
                    description: "Gotuj"
                """;
        String oldYaml = """
                schema_version: "1.0.0"
                recipe_version: "1.0.0"
                metadata:
                  title: "Old Recipe"
                  source: "https://example.com/old"
                ingredients:
                  - item: "flour"
                instructions:
                  - step: 1
                    description: "Mix"
                """;
        when(googleDriveService.listRecipeFiles(anyString(), eq("mock-folder-id"), eq(20), isNull()))
                .thenReturn(new GoogleDrive.DriveFileListResult(List.of(
                        new GoogleDrive.DriveFileInfo("file-new", "zupa.yaml", "2026-10-01T10:00:00Z"),
                        new GoogleDrive.DriveFileInfo("file-old", "old.yaml", "2025-01-01T10:00:00Z")),
                        null));
        when(googleDriveService.getFileContent(anyString(), eq("file-new"))).thenReturn(newYaml);
        when(googleDriveService.getFileContent(anyString(), eq("file-old"))).thenReturn(oldYaml);

        // When
        ResponseEntity<Map> response = restTemplate.exchange(
                RECIPE_PATH, HttpMethod.GET, new HttpEntity<>(createHeadersWithOAuthToken()), Map.class);

        // Then
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        List<Map<String, Object>> recipes = (List<Map<String, Object>>) response.getBody().get("recipes");
        assertThat(recipes).hasSize(2);

        Map<String, Object> newRecipe = recipes.get(0);
        assertThat(newRecipe)
                .containsEntry("category", List.of("zupy", "Lunch"))
                .containsEntry("tags", List.of("vegetarian"))
                .containsEntry("userTags", List.of())
                .containsEntry("language", "pl");

        // Old files still map: lists come back as [] (never null), language takes the SDK default
        Map<String, Object> oldRecipe = recipes.get(1);
        assertThat(oldRecipe)
                .containsEntry("category", List.of())
                .containsEntry("tags", List.of())
                .containsEntry("userTags", List.of())
                .containsEntry("language", "en");
    }

    private static final String STORED_YAML = """
            schema_version: "1.0.0"
            recipe_version: "1.0.0"
            metadata:
              title: "Pancakes"
              source: "https://example.com/pancakes"
              tags: ["Breakfast"]
            ingredients:
              - item: "flour"
            instructions:
              - step: 1
                description: "Mix"
            """;

    private ResponseEntity<Map> patch(String id, String jsonBody) {
        HttpHeaders headers = createHeadersWithOAuthToken();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return restTemplate.exchange(RECIPE_PATH + "/" + id, HttpMethod.PATCH,
                new HttpEntity<>(jsonBody, headers), Map.class);
    }

    @Test
    void patchRecipe_setsNormalizedUserTagsAndReturnsRecipe() {
        when(googleDriveService.getFileContent(anyString(), eq("file-1"))).thenReturn(STORED_YAML);
        when(googleDriveService.getFileMetadata(anyString(), eq("file-1"))).thenReturn(
                new GoogleDrive.DriveFileMetadata("file-1", "pancakes.yaml", "application/x-yaml", "2026-11-15T10:00:00Z"));

        ResponseEntity<Map> response = patch("file-1", "{\"userTags\": [\" Weeknight \", \"KIDS\", \"weeknight\", \"\"]}");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody())
                .containsEntry("id", "file-1")
                .containsEntry("title", "Pancakes")
                .containsEntry("tags", List.of("Breakfast"))
                .containsEntry("userTags", List.of("weeknight", "kids"));
        verify(googleDriveService).updateFileContent(anyString(), eq("file-1"),
                org.mockito.ArgumentMatchers.contains("user_tags"));
    }

    @Test
    void patchRecipe_returns400_forBodyWithoutKnownField() {
        for (String body : new String[]{"{}", "{\"foo\": 1}", "", "not json", "[]"}) {
            ResponseEntity<Map> response = patch("file-1", body);

            assertThat(response.getStatusCode()).as(body).isEqualTo(HttpStatus.BAD_REQUEST);
        }
        verify(googleDriveService, never()).updateFileContent(anyString(), anyString(), anyString());
    }

    @Test
    void patchRecipe_returns400_whenTagTooLong() {
        ResponseEntity<Map> response = patch("file-1", "{\"userTags\": [\"" + "x".repeat(41) + "\"]}");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody().get("error")).isEqualTo("Validation Error");
        verify(googleDriveService, never()).getFileContent(anyString(), anyString());
    }

    @Test
    void patchRecipe_setsUserNotesOnly() {
        when(googleDriveService.getFileContent(anyString(), eq("file-1"))).thenReturn(STORED_YAML);
        when(googleDriveService.getFileMetadata(anyString(), eq("file-1"))).thenReturn(
                new GoogleDrive.DriveFileMetadata("file-1", "pancakes.yaml", "application/x-yaml", "2026-11-15T10:00:00Z"));

        ResponseEntity<Map> response = patch("file-1", "{\"userNotes\": \"Less sugar.\\n\\nBake longer.  \"}");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody())
                .containsEntry("title", "Pancakes")
                .containsEntry("userNotes", "Less sugar.\n\nBake longer.")
                .containsEntry("userTags", List.of());
        verify(googleDriveService).updateFileContent(anyString(), eq("file-1"),
                org.mockito.ArgumentMatchers.contains("user_notes"));
    }

    @Test
    void patchRecipe_returns400_whenNoteTooLong() {
        ResponseEntity<Map> response = patch("file-1", "{\"userNotes\": \"" + "x".repeat(5001) + "\"}");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        verify(googleDriveService, never()).getFileContent(anyString(), anyString());
    }

    @Test
    void patchRecipe_returns404_whenFileMissing() {
        when(googleDriveService.getFileContent(anyString(), eq("missing")))
                .thenThrow(HttpClientErrorException.create(HttpStatus.NOT_FOUND, "Not Found", null, null, null));

        ResponseEntity<Map> response = patch("missing", "{\"userTags\": [\"a\"]}");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void testRestTemplate_isConfigured_withAutoConfigureTestRestTemplate() {
        // Verify that TestRestTemplate is properly autowired with Spring Boot 4
        // using @AutoConfigureTestRestTemplate annotation
        assertThat(restTemplate).isNotNull();
        assertThat(restTemplate.getRestTemplate()).isNotNull();
    }

    private Recipe createTestRecipe() {
        return new Recipe(
                true,
                "1.0.0",
                "1.0.0",
                new RecipeMetadata(
                        "Test Recipe",
                        null,
                        "Test Author",
                        null,
                        LocalDate.now(),
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null),
                "Test description",
                List.of(new Ingredient("flour", "100g", null, null, null, null, null)),
                List.of("bowl"),
                List.of(new Instruction(null, "Mix ingredients", null, null, null)),
                null,
                "Test notes",
                null);
    }

}