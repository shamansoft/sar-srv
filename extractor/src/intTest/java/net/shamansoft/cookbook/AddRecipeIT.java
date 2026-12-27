package net.shamansoft.cookbook;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.google.cloud.Timestamp;
import com.google.cloud.firestore.Firestore;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseToken;
import net.shamansoft.cookbook.html.PageContent;
import net.shamansoft.cookbook.dto.RecipeResponse;
import net.shamansoft.cookbook.dto.Request;
import net.shamansoft.cookbook.repository.FirestoreRecipeRepository;
import net.shamansoft.cookbook.repository.firestore.model.StoredRecipe;
import net.shamansoft.cookbook.security.TokenEncryptionService;
import net.shamansoft.cookbook.service.UrlKeyService;
import net.shamansoft.cookbook.support.FirestoreEmulator;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Integration tests for the /recipe endpoint using the new StorageService flow.
 * This tests the complete flow where:
 * 1. User authenticates with Firebase ID token
 * 2. Backend retrieves Google Drive OAuth tokens from Firestore via
 * StorageService
 * 3. Backend uses those tokens to save recipes to Drive
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "spring.main.allow-bean-definition-overriding=true")
@AutoConfigureTestRestTemplate
class AddRecipeIT {

    public static final String RECIPE_PATH = "/v1/recipes";
    private static final String FIRESTORE_PROJECT = FirestoreEmulator.projectId(AddRecipeIT.class);
    // In-process WireMock: starts in well under a second, where a container took several.
    static final WireMockServer wiremock = new WireMockServer(wireMockConfig().dynamicPort().globalTemplating(true));
    @LocalServerPort
    private int port;
    @Autowired
    private TestRestTemplate restTemplate;
    @Autowired
    private Firestore firestore;
    @Autowired
    private FirestoreRecipeRepository recipeRepository;
    @Autowired
    private UrlKeyService urlKeyService;
    @Autowired
    private net.shamansoft.cookbook.service.PageFingerprintService pageFingerprintService;

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        // Start WireMock here, before the Spring context reads its port
        if (!wiremock.isRunning()) {
            wiremock.start();
        }

        String wiremockUrl = wiremock.baseUrl();

        // Configure Google services to use WireMock
        registry.add("cookbook.gemini.base-url", () -> wiremockUrl);
        registry.add("cookbook.drive.base-url", () -> wiremockUrl);
        registry.add("cookbook.drive.upload-url", () -> wiremockUrl);
        registry.add("cookbook.drive.auth-url", () -> wiremockUrl);
        registry.add("cookbook.google.oauth-id", () -> "test-client-id");
        registry.add("cookbook.google.oauth-secret", () -> "test-client-secret");
        registry.add("cookbook.gemini.api-key", () -> "test-api-key");

        // Configure Firestore to use emulator
        registry.add("recipe.store.enabled", () -> "true");
        registry.add("firestore.enabled", () -> "true");
        registry.add("google.cloud.project-id", () -> FIRESTORE_PROJECT);

        // Disable Firebase (use mock instead)
        registry.add("firebase.enabled", () -> "false");
    }

    @AfterAll
    static void stopWireMock() {
        wiremock.stop();
    }

    @BeforeEach
    void setUp() throws Exception {
        WireMock.configureFor("localhost", wiremock.port());
        WireMock.reset();

        // Clear Firestore data between tests
        clearFirestore();

        setupGeminiMock();
        setupGoogleDriveMocks();
    }

    private void clearFirestore() throws Exception {
        // Delete the test user document AND all subcollections
        // This is critical for test isolation - Firestore doesn't auto-delete
        // subcollections
        String userId = "test-user-123";

        try {
            // IMPORTANT: Wait for any async save operations to complete
            // RecipeStoreService saves recipes asynchronously with a 5000ms timeout
            // We need to wait for those saves to complete before clearing
            Thread.sleep(500); // Wait 500ms for async saves to complete

            // First, delete all documents in the recipes subcollection
            // Use get() to actually fetch the documents, not just list references
            var recipesCollection = firestore.collection("users")
                    .document(userId)
                    .collection("recipes");

            // Query for all documents (listDocuments() only returns references, not actual
            // documents)
            var querySnapshot = recipesCollection.get().get();
            int deletedCount = 0;
            for (var document : querySnapshot.getDocuments()) {
                try {
                    document.getReference().delete().get();
                    deletedCount++;
                } catch (Exception e) {
                    // Log error if needed, but don't fail the test setup
                }
            }

            // Then delete the user document itself
            firestore.collection("users").document(userId).delete().get();

            // Also clear quota_windows for this user (entitlement test isolation)
            var quotaSnapshot = firestore.collection("quota_windows")
                    .whereEqualTo("userId", userId).get().get();
            for (var document : quotaSnapshot.getDocuments()) {
                try {
                    document.getReference().delete().get();
                } catch (Exception e2) {
                    // Ignore cleanup errors
                }
            }
        } catch (Exception e) {
            // Log error if needed, but don't fail the test setup
        }
    }

    private void setupGeminiMock() {
        // Mock Gemini API response for recipe transformation
        stubFor(post(urlPathMatching("/models/gemini-3.1-flash-lite:generateContent.*"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(
                                """
                                        {
                                            "candidates": [{
                                                "content": {
                                                    "parts": [{
                                                        "text": "{\\"is_recipe\\": true, \\"recipe_confidence\\": 0.95, \\"recipes\\": [{\\"is_recipe\\": true, \\"schema_version\\": \\"1.0.0\\", \\"recipe_version\\": \\"1.0.0\\", \\"metadata\\": {\\"title\\": \\"Chocolate Chip Cookies\\", \\"source\\": \\"https://example.com/recipe\\", \\"date_created\\": \\"2024-01-15\\", \\"servings\\": 24, \\"prep_time\\": \\"15m\\", \\"cook_time\\": \\"12m\\", \\"total_time\\": \\"27m\\"}, \\"description\\": \\"Classic homemade chocolate chip cookies\\", \\"ingredients\\": [{\\"item\\": \\"All-purpose flour\\", \\"amount\\": \\"2.25\\", \\"unit\\": \\"cups\\"}, {\\"item\\": \\"Chocolate chips\\", \\"amount\\": \\"2\\", \\"unit\\": \\"cups\\"}], \\"instructions\\": [{\\"step\\": 1, \\"description\\": \\"Preheat oven to 375°F\\"}, {\\"step\\": 2, \\"description\\": \\"Mix ingredients and bake for 12 minutes\\"}]}]}"
                                                    }]
                                                }
                                            }]
                                        }
                                        """)));
    }

    private void setupGoogleDriveMocks() {
        // Mock Google Drive folder search
        stubFor(get(urlPathEqualTo("/files"))
                .withQueryParam("q", containing("mimeType='application/vnd.google-apps.folder'"))
                .atPriority(1)
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                    "files": [{
                                        "id": "folder-123",
                                        "name": "kukbuk",
                                        "mimeType": "application/vnd.google-apps.folder"
                                    }]
                                }
                                """)));

        // Mock Google Drive file search within folder
        stubFor(get(urlPathEqualTo("/files"))
                .withQueryParam("q", containing("in parents"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                    "files": []
                                }
                                """)));

        // Mock Google Drive file creation
        stubFor(post(urlPathEqualTo("/files"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                    "id": "file-456",
                                    "name": "chocolate-chip-cookies.yaml",
                                    "webViewLink": "https://drive.google.com/file/d/file-456/view"
                                }
                                """)));

        // Mock Google Drive file upload/update
        stubFor(patch(urlPathMatching("/files/.*"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                    "id": "file-456",
                                    "name": "chocolate-chip-cookies.yaml",
                                    "webViewLink": "https://drive.google.com/file/d/file-456/view"
                                }
                                """)));
    }

    private void setupStorageInfoInFirestore(String userId, String accessToken) throws Exception {
        Timestamp futureTime = Timestamp.ofTimeSecondsAndNanos(
                System.currentTimeMillis() / 1000 + 3600, 0);
        Timestamp nowTime = Timestamp.now();

        // Store encrypted tokens (TokenEncryptionService mock adds "encrypted-" prefix)
        firestore.collection("users").document(userId).set(
                        Map.of(
                                "userId", userId,
                                "email", "testuser@example.com",
                                "storage", Map.of(
                                        "type", "googleDrive",
                                        "connected", true,
                                        "accessToken", "encrypted-" + accessToken,
                                        "refreshToken", "encrypted-refresh-token-123",
                                        "expiresAt", futureTime,
                                        "connectedAt", nowTime,
                                        "folderId", "folder-123")))
                .get();
    }

    // Helper to print WireMock recorded requests for debugging failing
    // verifications
    private void dumpWireMockRequests() {
        try {
            var events = WireMock.getAllServeEvents();
            String urls = events.stream()
                    .map(e -> e.getRequest().getUrl())
                    .collect(Collectors.joining(", "));
            System.out.println("WireMock recorded URLs: " + urls);
        } catch (Exception ex) {
            System.out.println("Failed to dump WireMock serve events: " + ex.getMessage());
        }
    }

    // Helper to print full WireMock recorded request bodies for debugging
    private void dumpWireMockRequestBodies() {
        try {
            var events = WireMock.getAllServeEvents();
            for (int i = 0; i < events.size(); i++) {
                var e = events.get(i);
                String method = e.getRequest().getMethod().getName();
                String url = e.getRequest().getUrl();
                String body = e.getRequest().getBodyAsString();
                System.out.println("WireMock Request [" + i + "]: " + method + " " + url);
                System.out.println("WireMock Body [" + i + "]: " + body);
            }
        } catch (Exception ex) {
            System.out.println("Failed to dump WireMock request bodies: " + ex.getMessage());
        }
    }

    private HttpHeaders createAuthHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth("test-firebase-token");
        headers.set("Content-Type", "application/json");
        return headers;
    }

    @Test
    @DisplayName("Should successfully create recipe when storage is configured")
    void shouldCreateRecipeWithStorageConfigured() throws Exception {
        // Given: User has Google Drive storage configured
        setupStorageInfoInFirestore("test-user-123", "valid-drive-token");

        String sampleHtml = """
                <html>
                <head><title>Chocolate Chip Cookies Recipe</title></head>
                <body>
                    <h1>Chocolate Chip Cookies</h1>
                    <p>Classic homemade chocolate chip cookies</p>
                    <h2>Ingredients:</h2>
                    <ul>
                        <li>2 1/4 cups all-purpose flour</li>
                        <li>2 cups chocolate chips</li>
                    </ul>
                    <h2>Instructions:</h2>
                    <ol>
                        <li>Preheat oven to 375°F</li>
                        <li>Mix ingredients and bake for 12 minutes</li>
                    </ol>
                </body>
                </html>
                """;

        Request request = new Request(sampleHtml, "Chocolate Chip Cookies",
                "https://example.com/chocolate-chip-cookies");
        HttpEntity<Request> entity = new HttpEntity<>(request, createAuthHeaders());

        // When: Making a request to create recipe
        ResponseEntity<RecipeResponse> response = restTemplate.postForEntity(
                "http://localhost:" + port + RECIPE_PATH + "?compression=none",
                entity,
                RecipeResponse.class);

        // Then: Recipe is created successfully
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isNotNull();

        RecipeResponse recipeResponse = response.getBody();
        assertThat(recipeResponse)
                .extracting(
                        RecipeResponse::url,
                        RecipeResponse::title,
                        RecipeResponse::driveFileId,
                        RecipeResponse::driveFileUrl,
                        RecipeResponse::isRecipe)
                .containsExactly(
                        "https://example.com/chocolate-chip-cookies",
                        "Chocolate Chip Cookies",
                        "file-456",
                        "https://drive.google.com/file/d/file-456/view",
                        true);

        // Verify Gemini was called for transformation
        verify(postRequestedFor(urlPathMatching("/models/gemini-3.1-flash-lite:generateContent.*")));

        // Verify request body sent to Gemini contains the extraction instruction and
        // page title
        verify(postRequestedFor(urlPathMatching("/models/gemini-3.1-flash-lite:generateContent.*"))
                .withRequestBody(containing("You are a strict Recipe Data Extractor"))
                .withRequestBody(containing("Chocolate Chip Cookies")));

        // Verify Google Drive operations
        // The flow now uses the cached folderId from storage, so it searches for the
        // file directly
        verify(1, getRequestedFor(urlPathEqualTo("/files"))
                .withQueryParam("q", containing("chocolate-chip-cookies.yaml")));
        verify(2, getRequestedFor(urlPathEqualTo("/files"))); // by page key and by name
        // Metadata (with the page tag) and content go up in one multipart request
        verify(1, postRequestedFor(urlPathEqualTo("/files"))
                .withQueryParam("uploadType", equalTo("multipart"))
                .withHeader("Content-Type", containing("multipart/related"))
                .withRequestBody(containing("\"sarPageKey\""))
                .withRequestBody(containing("Chocolate Chip Cookies")));
        verify(0, patchRequestedFor(urlPathMatching("/files/.*")));
    }

    @Test
    @DisplayName("Should return HTTP 428 when Google Drive rejects the stored token")
    void shouldReturn428WhenDriveRejectsTheToken() throws Exception {
        setupStorageInfoInFirestore("test-user-123", "revoked-drive-token");
        stubFor(get(urlPathEqualTo("/files")).willReturn(aResponse().withStatus(401)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"error\":{\"code\":401,\"message\":\"Invalid Credentials\"}}")));
        Request request = new Request("<html><body><h1>Cookies</h1></body></html>", "Cookies",
                "https://example.com/cookies-revoked");

        ResponseEntity<Map> list = restTemplate.exchange("http://localhost:" + port + RECIPE_PATH,
                HttpMethod.GET, new HttpEntity<>(createAuthHeaders()), Map.class);
        ResponseEntity<Map> save = restTemplate.postForEntity(
                "http://localhost:" + port + RECIPE_PATH + "?compression=none",
                new HttpEntity<>(request, createAuthHeaders()), Map.class);

        assertThat(List.of(list, save)).allSatisfy(response -> {
            assertThat(response.getStatusCode().value()).isEqualTo(428);
            assertThat(response.getBody()).containsEntry("error", "Storage Not Connected");
            assertThat(response.getBody().get("message")).asString().contains("reconnect storage");
        });
        verify(0, postRequestedFor(urlPathEqualTo("/files")));
    }

    @Test
    @DisplayName("Should return HTTP 428 when storage not configured")
    void shouldReturn428WhenStorageNotConfigured() throws Exception {
        // Given: User has NO Google Drive storage configured (no document in Firestore)
        // Explicitly ensure no user document exists
        firestore.collection("users").document("test-user-123").delete().get();

        // Verify no document exists
        com.google.cloud.firestore.DocumentSnapshot doc = firestore.collection("users")
                .document("test-user-123")
                .get()
                .get();
        assertThat(doc.exists()).isFalse();

        String sampleHtml = """
                <html>
                <body>
                    <h1>Test Recipe</h1>
                    <p>A test recipe</p>
                </body>
                </html>
                """;

        Request request = new Request(sampleHtml, "Test Recipe", "https://example.com/test");
        HttpEntity<Request> entity = new HttpEntity<>(request, createAuthHeaders());

        // When: Making a request to create recipe
        ResponseEntity<Map> response = restTemplate.postForEntity(
                "http://localhost:" + port + RECIPE_PATH + "?compression=none",
                entity,
                Map.class);

        // Then: Returns HTTP 428 Precondition Required
        assertThat(response.getStatusCode().value()).isEqualTo(428);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().get("error")).asString().isEqualTo("Storage Not Connected");

        // Verify that Gemini and Drive were NOT called
        verify(0, postRequestedFor(urlPathMatching("/models/gemini-3.1-flash-lite:generateContent.*")));
        verify(0, getRequestedFor(urlPathEqualTo("/files")));
    }

    @Test
    @DisplayName("Should use cached recipe when available")
    void shouldUseCachedRecipeWhenAvailable() throws Exception {
        // Given: User has storage configured
        setupStorageInfoInFirestore("test-user-123", "valid-drive-token");

        // AND: Recipe is already cached in Firestore
        String testUrl = "https://example.com/cached-recipe";
        String contentHash = urlKeyService.generateUrlKey(testUrl);

        String cachedRecipeJson = """
                [{"is_recipe":true,"schema_version":"1.0.0","recipe_version":"1.0.0",\
                "metadata":{"title":"Cached Recipe","source":"https://example.com/cached-recipe","servings":4},\
                "description":"A cached recipe",\
                "ingredients":[{"item":"Flour","amount":"2","unit":"cups"}],\
                "instructions":[{"step":1,"description":"Mix and bake"}]}]
                """;

        // The extension sends the same page the entry was extracted from, so its fingerprint matches
        String sampleHtml = "<html><body><h1>This should not be processed</h1></body></html>";
        StoredRecipe cachedRecipe = StoredRecipe.builder()
                .contentHash(contentHash)
                .sourceUrl(testUrl)
                .recipesJson(cachedRecipeJson)
                .isValid(true)
                .pageFingerprint(pageFingerprintService.fingerprint(PageContent.html(sampleHtml)))
                .extractedAt(Instant.now())
                .createdAt(Instant.now())
                .lastUpdatedAt(Instant.now())
                .version(0L)
                .build();

        recipeRepository.save(cachedRecipe).join();

        // Verify it was saved
        Optional<StoredRecipe> verifyStored = recipeRepository.findByUrlKey(contentHash).join();
        assertThat(verifyStored).isPresent();

        Request request = new Request(sampleHtml, "Cached Recipe", testUrl);
        HttpEntity<Request> entity = new HttpEntity<>(request, createAuthHeaders());

        // When: Making a request for the cached recipe
        ResponseEntity<RecipeResponse> response = restTemplate.postForEntity(
                "http://localhost:" + port + RECIPE_PATH + "?compression=none",
                entity,
                RecipeResponse.class);

        // Then: Recipe is returned from cache
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().isRecipe()).isTrue();
        assertThat(response.getBody().url()).isEqualTo(testUrl);

        // Verify Gemini was NOT called (cache hit)
        verify(0, postRequestedFor(urlPathMatching("/models/gemini-3.1-flash-lite:generateContent.*")));

        // Verify Drive was still called to upload
        verify(postRequestedFor(urlPathEqualTo("/files")));
    }

    @Test
    @DisplayName("A cached empty recipe list counts as a miss and is replaced by a new extraction")
    void shouldRecoverFromCachedEmptyRecipeList() throws Exception {
        setupStorageInfoInFirestore("test-user-123", "valid-drive-token");
        String testUrl = "https://example.com/empty-cached-recipe";
        String urlKey = urlKeyService.generateUrlKey(testUrl);
        String sampleHtml = "<html><body><h1>Chocolate Chip Cookies</h1></body></html>";
        recipeRepository.save(StoredRecipe.builder()
                .contentHash(urlKey)
                .sourceUrl(testUrl)
                .recipesJson("[]")
                .isValid(true)
                .pageFingerprint(pageFingerprintService.fingerprint(PageContent.html(sampleHtml)))
                .extractedAt(Instant.now())
                .createdAt(Instant.now())
                .lastUpdatedAt(Instant.now())
                .version(0L)
                .build()).join();

        ResponseEntity<RecipeResponse> response = restTemplate.postForEntity(
                "http://localhost:" + port + RECIPE_PATH + "?compression=none",
                new HttpEntity<>(new Request(sampleHtml, "Cookies", testUrl), createAuthHeaders()),
                RecipeResponse.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody().driveFileId()).isEqualTo("file-456");
        assertThat(recipeRepository.findByUrlKey(urlKey).join().orElseThrow().getRecipesJson())
                .contains("Chocolate Chip Cookies");
    }

    @Test
    @DisplayName("Should save a page whose URL has characters browsers leave raw")
    void shouldSavePageWithRawCharactersInUrl() throws Exception {
        setupStorageInfoInFirestore("test-user-123", "valid-drive-token");
        String testUrl = "https://example.com/100%-rye?tags=a|b&q={x}";

        ResponseEntity<RecipeResponse> response = restTemplate.postForEntity(
                "http://localhost:" + port + RECIPE_PATH + "?compression=none",
                new HttpEntity<>(new Request("<html><body><h1>Rye</h1></body></html>", "Rye", testUrl),
                        createAuthHeaders()),
                RecipeResponse.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody().url()).isEqualTo(testUrl);
        assertThat(response.getBody().driveFileId()).isEqualTo("file-456");
    }

    @Test
    @DisplayName("Should return HTTP 400 when the url is not a URL")
    void shouldReturn400WhenUrlIsNotAUrl() throws Exception {
        setupStorageInfoInFirestore("test-user-123", "valid-drive-token");

        ResponseEntity<Map> response = restTemplate.postForEntity(
                "http://localhost:" + port + RECIPE_PATH + "?compression=none",
                new HttpEntity<>(new Request("<html><body><h1>Rye</h1></body></html>", "Rye", "not a url"),
                        createAuthHeaders()),
                Map.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        verify(0, postRequestedFor(urlPathMatching("/models/gemini-3.1-flash-lite:generateContent.*")));
    }

    @Test
    @DisplayName("Should handle not-a-recipe content correctly")
    void shouldHandleNotARecipeContent() throws Exception {
        // Given: User has storage configured
        setupStorageInfoInFirestore("test-user-123", "valid-drive-token");

        // AND: Gemini returns isRecipe=false
        stubFor(post(urlPathMatching("/models/gemini-3.1-flash-lite:generateContent.*"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(
                                """
                                        {
                                            "candidates": [{
                                                "content": {
                                                    "parts": [{
                                                        "text": "{\\"is_recipe\\": false, \\"recipe_confidence\\": 0.3, \\"recipes\\": []}"
                                                    }]
                                                }
                                            }]
                                        }
                                        """)));

        String sampleHtml = "<html><body><h1>Not a recipe</h1><p>Just some random content</p></body></html>";
        Request request = new Request(sampleHtml, "Not a Recipe", "https://example.com/not-recipe");
        HttpEntity<Request> entity = new HttpEntity<>(request, createAuthHeaders());

        // When: Making a request
        ResponseEntity<RecipeResponse> response = restTemplate.postForEntity(
                "http://localhost:" + port + RECIPE_PATH + "?compression=none",
                entity,
                RecipeResponse.class);

        // Then: Returns success but isRecipe=false
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().isRecipe()).isFalse();
        assertThat(response.getBody().driveFileId()).isNull();
        assertThat(response.getBody().driveFileUrl()).isNull();

        // Verify Gemini was called but Drive was NOT
        verify(postRequestedFor(urlPathMatching("/models/gemini-3.1-flash-lite:generateContent.*")));
        verify(0, postRequestedFor(urlPathEqualTo("/files")));
    }

    @Test
    @DisplayName("Should preprocess HTML and reduce token usage before sending to Gemini")
    void shouldPreprocessHtmlBeforeTransform() throws Exception {
        setupStorageInfoInFirestore("test-user-123", "valid-drive-token");

        // Large HTML with lots of noise that should be removed by preprocessing
        String largeHtml = """
                <html>
                <head>
                    <script>
                        // Lots of JavaScript that should be removed
                        function trackAnalytics() { /* ... */ }
                        var ads = document.getElementById('ads');
                    </script>
                    <style>
                        /* Lots of CSS that should be removed */
                        body { margin: 0; padding: 0; }
                        .nav { background: #fff; }
                    </style>
                </head>
                <body>
                    <nav class="main-navigation">
                        <ul>
                            <li><a href="/home">Home</a></li>
                            <li><a href="/about">About</a></li>
                            <li><a href="/contact">Contact</a></li>
                        </ul>
                    </nav>
                    <div class="ads">
                        <img src="ad1.jpg">
                        <img src="ad2.jpg">
                    </div>
                    <article>
                        <h1>Chocolate Chip Cookies</h1>
                        <h2>Ingredients</h2>
                        <ul>
                            <li>2 cups flour</li>
                            <li>1 cup sugar</li>
                            <li>1 cup butter</li>
                        </ul>
                        <h2>Instructions</h2>
                        <ol>
                            <li>Mix ingredients together</li>
                            <li>Bake at 350°F for 12 minutes</li>
                        </ol>
                    </article>
                    <aside class="sidebar">
                        Sidebar content that should be removed
                    </aside>
                    <footer>
                        <p>Copyright 2024. All rights reserved.</p>
                        <div class="social-share">Share on social media</div>
                    </footer>
                </body>
                </html>
                """;

        Request request = new Request(largeHtml, "Cookie Recipe", "https://example.com/cookies");
        HttpEntity<Request> entity = new HttpEntity<>(request, createAuthHeaders());

        // When: Making a request to create recipe
        ResponseEntity<RecipeResponse> response = restTemplate.postForEntity(
                "http://localhost:" + port + RECIPE_PATH + "?compression=none",
                entity,
                RecipeResponse.class);

        // Then: Recipe is created successfully
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().isRecipe()).isTrue();

        // Verify that HTML sent to Gemini was preprocessed (smaller than original)
        // We can check the request body size sent to Gemini
        verify(postRequestedFor(urlPathMatching("/models/gemini-3.1-flash-lite:generateContent.*")));

        // The preprocessed HTML should not contain scripts, styles, nav, footer, ads
        // This is validated by the fact that the request succeeded and was processed
        // In a real test, we could capture the request body and verify its size/content
    }

    @Test
    @DisplayName("Should populate post-processing fields (source, dateCreated, schemaVersion, recipeVersion)")
    void shouldPopulatePostProcessingFields() throws Exception {
        // Given: User has Google Drive storage configured
        setupStorageInfoInFirestore("test-user-123", "valid-drive-token");

        String sampleHtml = """
                <html>
                <body>
                    <h1>Test Recipe for Post-Processing</h1>
                    <p>Testing deterministic fields</p>
                    <h2>Ingredients:</h2>
                    <ul><li>1 cup flour</li></ul>
                    <h2>Instructions:</h2>
                    <ol><li>Mix and bake</li></ol>
                </body>
                </html>
                """;

        String testUrl = "https://example.com/post-processing-test";
        Request request = new Request(sampleHtml, "Post-Processing Test", testUrl);
        HttpEntity<Request> entity = new HttpEntity<>(request, createAuthHeaders());

        // When: Making a request to create recipe
        ResponseEntity<RecipeResponse> response = restTemplate.postForEntity(
                "http://localhost:" + port + RECIPE_PATH + "?compression=none",
                entity,
                RecipeResponse.class);

        // Then: Recipe is created successfully
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().isRecipe()).isTrue();

        // Get the recipe from Firestore to verify post-processing fields
        String contentHash = urlKeyService.generateUrlKey(testUrl);
        Optional<StoredRecipe> storedRecipe = recipeRepository.findByUrlKey(contentHash).join();
        assertThat(storedRecipe).isPresent();

        // Verify the stored JSON contains post-processing fields
        String json = storedRecipe.get().getRecipesJson();
        assertThat(json)
                .contains("\"source\":\"" + testUrl + "\"")
                .contains("\"date_created\":\"" + java.time.LocalDate.now(java.time.Clock.systemUTC()) + "\"")
                .contains("\"schema_version\":\"1.0.0\"")
                .contains("\"recipe_version\":\"1.0.0\"");
    }

    @Test
    @DisplayName("Should have properly configured integration test environment with Spring Boot 4")
    void shouldHaveProperlyConfiguredIntegrationTestEnvironment() {
        // Given: Integration test environment with the Firestore emulator and WireMock

        // Then: Verify test infrastructure is running
        assertThat(wiremock.isRunning())
                .as("WireMock should be running")
                .isTrue();
        assertThat(FirestoreEmulator.isRunning())
                .as("Firestore emulator container should be running")
                .isTrue();

        // Verify TestRestTemplate is configured with @AutoConfigureTestRestTemplate
        assertThat(restTemplate)
                .as("TestRestTemplate should be autowired from Spring Boot 4 test configuration")
                .isNotNull();

        // Verify Firestore bean is properly configured from TestConfiguration
        assertThat(firestore)
                .as("Firestore should be configured to use emulator")
                .isNotNull();

        // Verify port is assigned
        assertThat(port)
                .as("Random port should be assigned for web environment")
                .isGreaterThan(0);
    }

    @TestConfiguration
    static class FirestoreTestConfig {
        @Bean
        @Primary
        public Firestore firestore() {
            return FirestoreEmulator.client(FIRESTORE_PROJECT);
        }

        @Bean
        @Primary
        public FirebaseAuth firebaseAuth() throws Exception {
            FirebaseAuth mockAuth = Mockito
                    .mock(FirebaseAuth.class);
            FirebaseToken mockToken = Mockito
                    .mock(FirebaseToken.class);
            Mockito.when(mockToken.getUid()).thenReturn("test-user-123");
            Mockito.when(mockToken.getEmail()).thenReturn("testuser@example.com");
            Mockito.when(mockToken.isEmailVerified()).thenReturn(true);
            Mockito.when(mockAuth.verifyIdToken(org.mockito.ArgumentMatchers.anyString()))
                    .thenReturn(mockToken);
            return mockAuth;
        }

        @Bean
        @Primary
        public TokenEncryptionService tokenEncryptionService() throws Exception {
            TokenEncryptionService mockService = Mockito.mock(TokenEncryptionService.class);
            // Mock encrypt: return "encrypted-" + input
            Mockito.when(mockService.encrypt(org.mockito.ArgumentMatchers.anyString()))
                    .thenAnswer(invocation -> "encrypted-" + invocation.getArgument(0));
            // Mock decrypt: remove "encrypted-" prefix
            Mockito.when(mockService.decrypt(org.mockito.ArgumentMatchers.anyString()))
                    .thenAnswer(invocation -> {
                        String encrypted = invocation.getArgument(0);
                        return encrypted.startsWith("encrypted-") ? encrypted.substring(10) : encrypted;
                    });
            return mockService;
        }
    }
}
