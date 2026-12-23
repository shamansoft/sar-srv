package net.shamansoft.cookbook.controller;

import net.shamansoft.cookbook.usage.SaveEvent;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.shamansoft.cookbook.dto.Compression;
import net.shamansoft.cookbook.dto.CustomRecipeRequest;
import net.shamansoft.cookbook.dto.RecipeDto;
import net.shamansoft.cookbook.dto.RecipeListResponse;
import net.shamansoft.cookbook.dto.RecipeResponse;
import net.shamansoft.cookbook.dto.RecipeUpdateRequest;
import net.shamansoft.cookbook.dto.Request;
import net.shamansoft.cookbook.dto.UrlRecipeRequest;
import net.shamansoft.cookbook.service.RecipeService;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.concurrent.TimeUnit;

/**
 * REST controller for mobile recipe endpoints.
 * Provides list and detail views for recipes stored in Google Drive.
 * <p>
 * All endpoints require Firebase authentication - userId is injected by FirebaseAuthFilter.
 */
@RestController
@RequestMapping("/v1/recipes")
@RequiredArgsConstructor
@Slf4j
@CrossOrigin(
        originPatterns = "*",  // Configure for mobile app (restrict in production)
        allowedHeaders = "*",
        exposedHeaders = {"Cache-Control", "X-Quota-Outcome", "X-Quota-Remaining", "X-Credits-Remaining", "X-Quota-Resets-At"},
        allowCredentials = "true"
)
public class RecipeController {

    private final RecipeService recipeService;

    /**
     * GET /v1/recipes - List all recipes with full parsing and pagination.
     * <p>
     * Returns complete recipe data (not just metadata) for mobile consumption.
     * Each recipe is parsed from YAML in Google Drive.
     *
     * @param userId    Firebase user ID (injected by FirebaseAuthFilter)
     * @param pageSize  Number of items per page (default 20, max 100)
     * @param pageToken Pagination token from previous response (null for first page)
     * @return RecipeListResponse with recipes and nextPageToken
     * <p>
     * HTTP Status Codes:
     * - 200 OK: Success
     * - 401 Unauthorized: No Firebase token
     * - 428 Precondition Required: Storage not connected
     * - 500 Internal Server Error: Drive API or parsing failure
     */
    @GetMapping
    public ResponseEntity<RecipeListResponse> listRecipes(
            @RequestAttribute("userId") String userId,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int pageSize,
            @RequestParam(required = false) String pageToken) {

        log.info("Listing recipes for user: {}, pageSize: {}, pageToken: {}",
                userId, pageSize, pageToken);

        // Get recipes with pagination
        RecipeService.RecipeListResult result = recipeService.listRecipes(
                userId, pageSize, pageToken);

        // Build response
        RecipeListResponse response = RecipeListResponse.builder()
                .recipes(result.recipes())
                .nextPageToken(result.nextPageToken())
                .count(result.recipes().size())
                .build();

        log.info("Returning {} recipes, hasMore: {}",
                response.getCount(), response.getNextPageToken() != null);

        return ResponseEntity.ok()
                .cacheControl(CacheControl.maxAge(5, TimeUnit.MINUTES))
                .body(response);
    }

    /**
     * GET /v1/recipes/{id} - Get single recipe by Drive file ID.
     * <p>
     * Returns complete recipe data, useful for deep links, single refresh,
     * or notifications.
     *
     * @param userId Firebase user ID (injected by FirebaseAuthFilter)
     * @param id     Google Drive file ID
     * @return RecipeDto with full recipe data
     * <p>
     * HTTP Status Codes:
     * - 200 OK: Success
     * - 401 Unauthorized: No Firebase token
     * - 404 Not Found: Recipe not found
     * - 422 Unprocessable Entity: Invalid YAML format
     * - 428 Precondition Required: Storage not connected
     */
    @GetMapping("/{id}")
    public ResponseEntity<RecipeDto> getRecipe(
            @RequestAttribute("userId") String userId,
            @PathVariable String id) {

        log.info("Getting recipe: {} for user: {}", id, userId);

        RecipeDto recipe = recipeService.getRecipe(userId, id);

        log.info("Successfully retrieved recipe: {}", recipe.getTitle());

        return ResponseEntity.ok()
                .cacheControl(CacheControl.maxAge(1, TimeUnit.HOURS))
                .body(recipe);
    }

    /**
     * PATCH /v1/recipes/{id} - Change the user's own data in a stored recipe.
     * <p>
     * Every body field is optional: absent leaves the stored value unchanged, present replaces it.
     * {@code userTags} are trimmed, lowercased, de-duplicated; {@code []} clears them.
     * {@code userNotes} (max 5000 characters) keeps its inner text, drops trailing whitespace; {@code ""} or
     * {@code null} clears it.
     *
     * @param userId Firebase user ID (injected by FirebaseAuthFilter)
     * @param id     storage file ID
     * @return the updated recipe, same shape as GET /v1/recipes/{id}
     * <p>
     * HTTP Status Codes:
     * - 200 OK: Updated
     * - 400 Bad Request: Empty body, no known field, or a limit exceeded
     * - 401 Unauthorized: No Firebase token
     * - 404 Not Found: Recipe not found
     * - 422 Unprocessable Entity: Stored file is not a valid recipe
     * - 428 Precondition Required: Storage not connected
     */
    @PatchMapping(path = "/{id}", consumes = "application/json", produces = "application/json")
    public ResponseEntity<RecipeDto> updateRecipe(
            @RequestAttribute("userId") String userId,
            @PathVariable String id,
            @RequestBody(required = false) RecipeUpdateRequest request) {

        log.info("Updating recipe: {} for user: {}", id, userId);

        RecipeDto recipe = recipeService.updateRecipe(userId, id, request);

        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(recipe);
    }

    /**
     * Save recipe endpoint
     * <p>
     * Authentication flow:
     * 1. Firebase ID token required in Authorization header (validates user)
     * 2. Backend retrieves storage OAuth tokens from Firestore (encrypted)
     * 3. Backend uses storage provider to save recipe
     * <p>
     * No OAuth tokens in headers - all managed server-side!
     * <p>
     * Billing: the three recipe-creation POSTs are charged per page by {@code PageSaveBilling} inside
     * {@code RecipeService} (429 when quota and credits are exhausted, 503 when billing is unavailable).
     */
    @PostMapping(
            consumes = "application/json",
            produces = "application/json"
    )
    @CrossOrigin(originPatterns = "chrome-extension://*",
            allowedHeaders = "*",
            exposedHeaders = "*",
            allowCredentials = "false"
    )
    public RecipeResponse createRecipe(@RequestBody @Valid Request request,
                                       @RequestParam(value = "compression", required = false) Compression compression,
                                       @RequestAttribute("userId") String userId,
                                       @RequestAttribute("userEmail") String userEmail
    )
            throws IOException {

        log.info("Creating recipe for user: {}", userId);
        log.info("Processing recipe request - URL: {}, Title: {}, Has HTML: {}, Compression: {}",
                request.url(),
                request.title() != null ? request.title() : "Not Provided",
                request.html() != null && !request.html().isEmpty(),
                compression != null ? compression : Compression.BASE64_GZIP);
        return SaveEvent.record("page", () -> recipeService.createRecipe(
                userId, request.url(), request.html(), compression, request.title()));
    }

    /**
     * POST /v1/recipes/custom - Create a recipe from a user-authored description.
     * No HTML or URL extraction is performed; the description is structured by AI.
     * URL is optional and used only for reference/storage.
     */
    @PostMapping(
            path = "/custom",
            consumes = "application/json",
            produces = "application/json"
    )
    @CrossOrigin(originPatterns = "chrome-extension://*",
            allowedHeaders = "*",
            exposedHeaders = "*",
            allowCredentials = "false"
    )
    public RecipeResponse createCustomRecipe(@RequestBody @Valid CustomRecipeRequest request,
                                             @RequestParam(value = "compression", required = false) Compression compression,
                                             @RequestAttribute("userId") String userId,
                                             @RequestAttribute("userEmail") String userEmail)
            throws IOException {

        log.info("Creating custom recipe for user: {}", userId);
        log.info("Processing custom recipe - Title: {}, Has URL: {}, Description length: {}, Compression: {}",
                request.title() != null ? request.title() : "Not Provided",
                request.url() != null,
                request.description().length(),
                compression != null ? compression : Compression.NONE);
        return SaveEvent.record("custom", () -> recipeService.createRecipeFromDescription(
                userId, request.description(), request.title(), request.url(), compression));
    }

    /**
     * POST /v1/recipes/url - Create a recipe from a URL only (no client-provided HTML).
     * The server fetches the page directly; if that is blocked (e.g. bot protection),
     * it falls back to fetching the page as Markdown via markdown.new.
     */
    @PostMapping(
            path = "/url",
            consumes = "application/json",
            produces = "application/json"
    )
    @CrossOrigin(originPatterns = "chrome-extension://*",
            allowedHeaders = "*",
            exposedHeaders = "*",
            allowCredentials = "false"
    )
    public RecipeResponse createRecipeFromUrl(@RequestBody @Valid UrlRecipeRequest request,
                                              @RequestAttribute("userId") String userId,
                                              @RequestAttribute("userEmail") String userEmail)
            throws IOException {

        log.info("Creating recipe from URL for user: {}", userId);
        log.info("Processing URL recipe request - URL: {}, Title: {}",
                request.url(), request.title() != null ? request.title() : "Not Provided");
        return SaveEvent.record("url", () -> recipeService.createRecipeFromUrl(userId, request.url(), request.title()));
    }
}
