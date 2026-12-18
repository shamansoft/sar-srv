package net.shamansoft.cookbook.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.shamansoft.cookbook.client.GoogleDrive;
import net.shamansoft.cookbook.dto.Compression;
import net.shamansoft.cookbook.dto.RecipeDto;
import net.shamansoft.cookbook.dto.RecipeItemResult;
import net.shamansoft.cookbook.dto.RecipeResponse;
import net.shamansoft.cookbook.dto.RecipeUpdateRequest;
import net.shamansoft.cookbook.dto.StorageInfo;
import net.shamansoft.cookbook.exception.InvalidRecipeFormatException;
import net.shamansoft.cookbook.exception.InvalidRecipeUpdateException;
import net.shamansoft.cookbook.exception.RecipeNotFoundException;
import net.shamansoft.cookbook.exception.StorageNotConnectedException;
import net.shamansoft.cookbook.html.HtmlExtractor;
import net.shamansoft.cookbook.html.PageContent;
import net.shamansoft.cookbook.service.gemini.GeminiRestTransformer;
import net.shamansoft.recipe.model.Recipe;
import net.shamansoft.recipe.parser.RecipeSerializeException;
import net.shamansoft.recipe.parser.RecipeSerializer;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Core business logic for recipe operations.
 * Routes storage I/O to the provider selected by the user's connected storage type.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class RecipeService {

    /** YAML key of {@link Recipe#userTags()} in the stored recipe file. */
    static final String USER_TAGS_KEY = "user_tags";
    /** YAML key of {@link Recipe#userNotes()} in the stored recipe file. */
    static final String USER_NOTES_KEY = "user_notes";

    /** Same YAML style as {@link RecipeValidationService#toYaml}; used to edit stored files in place. */
    private static final ObjectMapper YAML = new RecipeSerializer().getMapper();

    private final UrlKeyService urlKeyService;
    private final StorageProviderResolver storageProviderResolver;
    private final StorageService storageService;
    private final RecipeStoreService recipeStoreService;
    private final RecipeParser recipeParser;
    private final RecipeMapper recipeMapper;
    private final HtmlExtractor htmlExtractor;
    private final Compressor compressor;
    private final Transformer transformer;  // AdaptiveCleaningTransformerService (@Primary)
    private final RecipeValidationService validationService;
    private final GeminiRestTransformer geminiRestTransformer;
    private final RecipePostProcessor postProcessor;
    private final PageFingerprintService pageFingerprintService;
    /** Source of {@code extracted_at} for fresh extractions. */
    private final Clock clock;

    public RecipeResponse createRecipe(String userId, String url, String sourceHtml, Compression compression, String title) throws IOException {
        String decompressed = null;
        try {
            decompressed = decompressContent(sourceHtml, compression);
        } catch (IOException e) {
            log.warn("Failed to decompress HTML, falling back to URL fetch: {}", e.getMessage());
        }
        String html = decompressed;
        PageLoader loader = () -> PageContent.html(htmlExtractor.extractHtml(url, html));
        // Without usable HTML from the extension, extractHtml fetches the page with no blocked-page check
        boolean provided = html != null && !html.isBlank();
        return extractAndStore(userId, url, title,
                provided ? PageSource.provided(loader) : PageSource.fetched(loader, false));
    }

    /**
     * Creates a recipe from a URL alone. The page is fetched directly, falling back to
     * markdown.new when the direct fetch is blocked.
     */
    public RecipeResponse createRecipeFromUrl(String userId, String url, String title) throws IOException {
        return extractAndStore(userId, url, title, PageSource.fetched(() -> htmlExtractor.fetchWithFallback(url), true));
    }

    private RecipeResponse extractAndStore(String userId, String url, String title, PageSource source) throws IOException {
        StorageInfo storage = storageService.getStorageInfo(userId);

        if (storage.folderId() == null) {
            throw new StorageNotConnectedException(
                    "No folder configured for recipe storage. Please reconnect storage or configure a folder.");
        }

        StorageProvider provider = storageProviderResolver.resolve(storage.type());

        CachedExtraction extraction = createOrGetCached(url, source);
        var transformerResponse = extraction.response();
        RecipeResponse.RecipeResponseBuilder responseBuilder = RecipeResponse.builder()
                .title(title)
                .url(url)
                .isRecipe(transformerResponse.isRecipe());

        if (transformerResponse.isRecipe()) {
            List<RecipeItemResult> uploadedRecipes = new ArrayList<>();
            String pageKey = PageKey.forUrl(urlKeyService, url);
            List<Recipe> recipes = withCacheExtractedAt(transformerResponse.recipes(), extraction.extractedAt());
            for (int i = 0; i < recipes.size(); i++) {
                uploadedRecipes.add(uploadRecipe(provider, storage, recipes.get(i), title,
                        new StorageProvider.SourceTag(pageKey, i + 1)));
            }

            responseBuilder.recipes(uploadedRecipes);

            // Backward compat: populate top-level fields from the first recipe
            if (!uploadedRecipes.isEmpty()) {
                RecipeItemResult first = uploadedRecipes.get(0);
                responseBuilder
                        .title(first.title())
                        .driveFileId(first.driveFileId())
                        .driveFileUrl(first.driveFileUrl());
            }
        } else {
            log.info("Content is not a recipe. Skipping storage - URL: {}", url);
        }

        return responseBuilder.build();
    }

    public RecipeResponse createRecipeFromDescription(String userId, String description, String title, String url, Compression compression) throws IOException {
        StorageInfo storage = storageService.getStorageInfo(userId);

        if (storage.folderId() == null) {
            throw new StorageNotConnectedException(
                    "No folder configured for recipe storage. Please reconnect storage or configure a folder.");
        }

        StorageProvider provider = storageProviderResolver.resolve(storage.type());

        String plainDescription = decompressContent(description, compression);

        List<RecipeItemResult> uploadedRecipes = new ArrayList<>();
        List<Recipe> recipes = structureDescription(plainDescription, url);
        for (int i = 0; i < recipes.size(); i++) {
            uploadedRecipes.add(uploadRecipe(provider, storage, recipes.get(i), title,
                    new StorageProvider.SourceTag(PageKey.forContent(plainDescription), i + 1)));
        }

        RecipeResponse.RecipeResponseBuilder responseBuilder = RecipeResponse.builder()
                .title(title)
                .url(url)
                .isRecipe(true)
                .recipes(uploadedRecipes);

        if (!uploadedRecipes.isEmpty()) {
            RecipeItemResult first = uploadedRecipes.get(0);
            responseBuilder
                    .title(first.title())
                    .driveFileId(first.driveFileId())
                    .driveFileUrl(first.driveFileUrl());
        }

        return responseBuilder.build();
    }

    /**
     * Writes an extracted recipe to the user's folder, stamped with {@code extracted_at} and
     * {@code source_hash} and tagged with the page output it came from. Saving a recipe with the same file
     * name overwrites the existing file. That file's {@code date_created} replaces the extraction date, and
     * the user's own data in it ({@code user_tags}, {@code user_notes}), which extraction never sets, is
     * carried over.
     */
    private RecipeItemResult uploadRecipe(StorageProvider provider, StorageInfo storage, Recipe recipe, String title,
                                          StorageProvider.SourceTag source) {
        String recipeTitle = recipe.metadata() != null && recipe.metadata().title() != null
                ? recipe.metadata().title() : title;
        String fileName = provider.resolveFileName(storage.accessToken(), storage.folderId(), recipeTitle, source);
        Recipe toStore = withExistingUserData(withExtractionFacts(recipe), findExistingYaml(provider, storage, fileName));
        String yamlContent = convertRecipeToYaml(toStore);
        DriveService.UploadResult uploadResult = provider.uploadRecipeYaml(
                storage.accessToken(), storage.folderId(), fileName, yamlContent, source);
        return new RecipeItemResult(recipeTitle, uploadResult.fileId(), uploadResult.fileUrl());
    }

    /**
     * Looks up the file a save is about to overwrite. A failed lookup must never block the save, so any error
     * is logged and treated as "no existing file" (the user's data in it is then not carried over).
     */
    private Optional<String> findExistingYaml(StorageProvider provider, StorageInfo storage, String fileName) {
        try {
            return provider.findRecipeYaml(storage.accessToken(), storage.folderId(), fileName);
        } catch (RuntimeException e) {
            log.warn("Could not read the existing recipe file; saving without carrying over user data: {}",
                    e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Sets {@code extracted_at} (kept when the recipe already carries one, e.g. from a cache hit; otherwise
     * now) and {@code source_hash}.
     */
    Recipe withExtractionFacts(Recipe recipe) {
        if (recipe.metadata() == null) {
            return recipe;
        }
        Instant extractedAt = recipe.metadata().extractedAt() != null
                ? recipe.metadata().extractedAt() : clock.instant();
        return recipe.withMetadata(recipe.metadata().withExtraction(
                extractedAt.truncatedTo(ChronoUnit.SECONDS), RecipeSourceHash.of(recipe)));
    }

    /**
     * Copies the existing file's {@code date_created} and the user's data from the file being overwritten
     * (if any) onto a freshly extracted recipe.
     */
    Recipe withExistingUserData(Recipe extracted, Optional<String> existingYaml) {
        List<String> userTags = List.of();
        String userNotes = "";
        Recipe result = extracted;
        if (existingYaml.isPresent()) {
            try {
                Recipe existing = recipeParser.parse(existingYaml.get());
                userTags = existing.userTags();
                userNotes = existing.userNotes();
                if (existing.metadata() != null && existing.metadata().dateCreated() != null
                        && extracted.metadata() != null) {
                    result = extracted.withMetadata(
                            extracted.metadata().withDateCreated(existing.metadata().dateCreated()));
                }
            } catch (InvalidRecipeFormatException e) {
                log.warn("Existing recipe file is not a valid recipe; nothing to carry over: {}", e.getMessage());
            }
        }
        return result.withUserTags(userTags).withUserNotes(userNotes);
    }

    /**
     * Structures a free-text recipe with the model and post-processes it like HTML extraction: ingredient and
     * time cleanup, server-side date, schema/recipe version and source. Shared by {@code POST /v1/recipes/custom}
     * and the local debug endpoint.
     */
    public List<Recipe> structureDescription(String plainDescription, String sourceUrl) {
        return geminiRestTransformer.transformDescription(plainDescription).recipes().stream()
                .map(r -> postProcessor.process(r, sourceUrl))
                .toList();
    }

    /**
     * Returns the extraction for the page at {@code url}, from the extraction cache when the entry still describes
     * the page, otherwise from a fresh extraction that replaces the entry. The same rules apply to cached recipes
     * and cached not-a-recipe verdicts:
     * <ul>
     *   <li>Page content provided (HTML from the extension): reuse the entry only when its page fingerprint equals
     *       the provided page's fingerprint.</li>
     *   <li>No page content provided: reuse the entry while its extraction is less than three calendar months old
     *       (UTC). Otherwise load the page and compare fingerprints as above.</li>
     * </ul>
     * A reused entry keeps its {@code extractedAt}; checking the page never changes it.
     * <p>
     * A stale entry is also returned unchanged, with nothing written, when the refresh fails (the page load, the
     * fingerprint or the extraction throws), or when a valid entry would be replaced by a not-a-recipe verdict from
     * a page that was not checked for blocking (a plain fetch, or markdown.new output).
     */
    CachedExtraction createOrGetCached(String url, PageSource source) throws IOException {
        String urlKey = urlKeyService.generateUrlKey(url);
        Optional<RecipeStoreService.CachedRecipes> cached = recipeStoreService.findCachedRecipes(urlKey);
        if (cached.isPresent()) {
            RecipeStoreService.CachedRecipes hit = cached.get();
            if (!source.provided() && hit.isFresh(clock)) {
                log.debug("Cache HIT (extracted {}, no page provided) for URL key: {}", hit.extractedAt(), urlKey);
                return CachedExtraction.fromCache(hit);
            }
            try {
                PageContent page = source.load();
                String fingerprint = pageFingerprintService.fingerprint(page);
                if (hit.matches(fingerprint)) {
                    log.debug("Cache HIT (page fingerprint matches) for URL key: {}", urlKey);
                    return CachedExtraction.fromCache(hit);
                }
                log.info("Cache entry is stale ({}) - re-extracting URL: {}",
                        hit.pageFingerprint() == null ? "no page fingerprint" : "page fingerprint changed", url);
                return refresh(url, urlKey, hit, source, page, fingerprint);
            } catch (IOException | RuntimeException e) {
                // A failed refresh must not lose the cached extraction; the entry stays as it was
                log.warn("Could not refresh the cache entry - serving the cached extraction. URL: {}, error: {}",
                        url, e.toString());
                return CachedExtraction.fromCache(hit);
            }
        }

        // Cache miss — load the page, then extract
        PageContent page = source.load();
        String fingerprint = pageFingerprintService.fingerprint(page);
        Instant extractedAt = clock.instant();
        var response = transform(url, urlKey, page);
        store(url, urlKey, page, fingerprint, extractedAt, response);
        return new CachedExtraction(response, extractedAt, false);
    }

    /**
     * Re-extracts a page whose cache entry is stale and replaces the entry. A valid entry is kept, and returned,
     * when the new extraction finds no recipe on a page SAR loaded without a blocked-page check (or as Markdown):
     * such a page may be a challenge or error page rather than a page without a recipe.
     */
    private CachedExtraction refresh(String url, String urlKey, RecipeStoreService.CachedRecipes hit,
                                     PageSource source, PageContent page, String fingerprint) {
        Instant extractedAt = clock.instant();
        var response = transform(url, urlKey, page);
        if (hit.valid() && !response.isRecipe() && !source.checked(page)) {
            log.warn("Reloaded page shows no recipe but was not checked for blocking - keeping the cached "
                    + "extraction. URL: {}", url);
            return CachedExtraction.fromCache(hit);
        }
        store(url, urlKey, page, fingerprint, extractedAt, response);
        return new CachedExtraction(response, extractedAt, false);
    }

    private Transformer.Response transform(String url, String urlKey, PageContent page) {
        log.info("Extracted {} - URL: {}, length: {} chars, URL key: {}",
                page.format(), url, page.content().length(), urlKey);
        return page.isMarkdown()
                ? transformer.transformMarkdown(page.content(), url)
                : transformer.transform(page.content(), url);
    }

    private void store(String url, String urlKey, PageContent page, String fingerprint, Instant extractedAt,
                       Transformer.Response response) {
        if (response.isRecipe()) {
            recipeStoreService.storeValidRecipes(urlKey, url, response.recipes(), fingerprint, extractedAt);
            log.debug("Cached {} recipe(s) for URL key: {}", response.recipes().size(), urlKey);
        } else if (!response.cacheable()) {
            log.info("Jev page screen found no recipe - not caching. URL: {}", url);
        } else if (page.isMarkdown()) {
            // markdown.new output can be a challenge or error page we failed to detect; caching the
            // verdict by URL would also block POST /v1/recipes with the real HTML from the extension.
            log.warn("Gemini determined markdown content is NOT a recipe - not caching. URL: {}", url);
        } else {
            log.warn("Gemini determined content is NOT a recipe - URL: {}, URL key: {}", url, urlKey);
            recipeStoreService.storeInvalidRecipe(urlKey, url, fingerprint, extractedAt);
        }
    }

    /**
     * An extraction result and when the extraction ran: the cache entry's {@code extractedAt} on a cache hit
     * (null when the entry's age is unknown), now for a fresh extraction.
     */
    record CachedExtraction(Transformer.Response response, Instant extractedAt, boolean fromCache) {
        static CachedExtraction fromCache(RecipeStoreService.CachedRecipes hit) {
            List<Recipe> recipes = hit.recipes();
            Transformer.Response response;
            if (!hit.valid()) {
                response = Transformer.Response.notRecipe();
            } else {
                response = recipes.size() == 1
                        ? Transformer.Response.recipe(recipes.get(0))
                        : Transformer.Response.recipes(recipes);
            }
            return new CachedExtraction(response, hit.extractedAt(), true);
        }
    }

    /** Carries the extraction time (the cache entry's on a cache hit) into the recipe file. */
    private static List<Recipe> withCacheExtractedAt(List<Recipe> recipes, Instant extractedAt) {
        if (extractedAt == null) {
            return recipes;
        }
        return recipes.stream()
                .map(r -> r.metadata() == null ? r
                        : r.withMetadata(r.metadata().withExtraction(extractedAt, r.metadata().sourceHash())))
                .toList();
    }

    /**
     * List all recipes from the user's storage folder with full parsing.
     */
    public RecipeListResult listRecipes(String userId, int pageSize, String pageToken) {
        log.info("Listing recipes for user: {}, pageSize: {}, pageToken: {}",
                userId, pageSize, pageToken);

        StorageInfo storage = storageService.getStorageInfo(userId);

        if (storage.folderId() == null) {
            throw new StorageNotConnectedException(
                    "No folder configured for recipe storage. Please reconnect storage or configure a folder.");
        }

        StorageProvider provider = storageProviderResolver.resolve(storage.type());
        String folderId = storage.folderId();
        log.debug("Using folder ID from user profile: {}", folderId);

        GoogleDrive.DriveFileListResult driveFiles = provider.listRecipeFiles(
                storage.accessToken(), folderId, pageSize, pageToken);

        log.info("Found {} YAML files in folder: {}", driveFiles.files().size(), folderId);

        List<RecipeDto> recipes = driveFiles.files().stream()
                .map(file -> parseRecipeFile(provider, storage.accessToken(), file))
                .filter(Objects::nonNull)
                .toList();

        log.info("Successfully parsed {} out of {} recipes", recipes.size(), driveFiles.files().size());

        return new RecipeListResult(recipes, driveFiles.nextPageToken());
    }

    /**
     * Get single recipe by storage file ID.
     */
    public RecipeDto getRecipe(String userId, String fileId) {
        log.info("Getting recipe: {} for user: {}", fileId, userId);

        StorageInfo storage = storageService.getStorageInfo(userId);
        StorageProvider provider = storageProviderResolver.resolve(storage.type());

        try {
            GoogleDrive.DriveFileMetadata metadata = provider.getFileMetadata(
                    storage.accessToken(), fileId);

            log.debug("Found file: {} ({})", metadata.name(), metadata.mimeType());

            String yamlContent = provider.getFileContent(storage.accessToken(), fileId);
            Recipe recipe = recipeParser.parse(yamlContent);
            RecipeDto dto = recipeMapper.toDto(recipe, metadata);

            log.info("Successfully retrieved recipe: {}", dto.getTitle());
            return dto;

        } catch (Exception e) {
            log.error("Failed to get recipe: {}", fileId, e);

            if (e.getMessage() != null &&
                    (e.getMessage().contains("404") || e.getMessage().contains("not found"))) {
                throw new RecipeNotFoundException("Recipe not found: " + fileId, e);
            }

            throw e;
        }
    }

    /**
     * Applies a {@code PATCH /v1/recipes/{id}} to the stored recipe file: read, change only the fields present
     * in the request, write back. Every other key in the file is kept as is.
     *
     * @throws InvalidRecipeUpdateException if the request sets no field or breaks a limit
     * @throws RecipeNotFoundException      if the file does not exist
     */
    public RecipeDto updateRecipe(String userId, String fileId, RecipeUpdateRequest update) {
        if (update == null || update.isEmpty()) {
            throw new InvalidRecipeUpdateException("Request must set at least one of: userTags, userNotes");
        }
        List<String> userTags = update.hasUserTags() ? UserTags.normalize(update.getUserTags()) : null;
        String userNotes = update.hasUserNotes() ? UserNotes.normalize(update.getUserNotes()) : null;

        log.info("Updating recipe: {} for user: {}", fileId, userId);
        StorageInfo storage = storageService.getStorageInfo(userId);
        StorageProvider provider = storageProviderResolver.resolve(storage.type());

        try {
            String yamlContent = provider.getFileContent(storage.accessToken(), fileId);
            ObjectNode root = readYamlObject(yamlContent);
            if (userTags != null) {
                setOrRemove(root, USER_TAGS_KEY, userTags.isEmpty() ? null : YAML.valueToTree(userTags));
            }
            if (userNotes != null) {
                setOrRemove(root, USER_NOTES_KEY, userNotes.isEmpty() ? null : YAML.valueToTree(userNotes));
            }
            String updatedYaml = YAML.writeValueAsString(root);
            Recipe recipe = recipeParser.parse(updatedYaml);  // never write a file we could not read back

            provider.updateFileContent(storage.accessToken(), fileId, updatedYaml);
            GoogleDrive.DriveFileMetadata metadata = provider.getFileMetadata(storage.accessToken(), fileId);
            log.info("Updated recipe: {}", fileId);
            return recipeMapper.toDto(recipe, metadata);
        } catch (InvalidRecipeFormatException e) {
            throw e;
        } catch (Exception e) {
            log.error("Failed to update recipe: {}", fileId, e);
            if (e.getMessage() != null &&
                    (e.getMessage().contains("404") || e.getMessage().contains("not found"))) {
                throw new RecipeNotFoundException("Recipe not found: " + fileId, e);
            }
            throw e;
        }
    }

    private static ObjectNode readYamlObject(String yamlContent) {
        try {
            JsonNode tree = YAML.readTree(yamlContent);
            if (tree instanceof ObjectNode root) {
                return root;
            }
        } catch (JacksonException e) {
            throw new InvalidRecipeFormatException("Failed to parse recipe YAML: " + e.getMessage(), e);
        }
        throw new InvalidRecipeFormatException("Recipe YAML is not a mapping");
    }

    private static void setOrRemove(ObjectNode root, String key, JsonNode value) {
        if (value == null) {
            root.remove(key);
        } else {
            root.set(key, value);
        }
    }

    private RecipeDto parseRecipeFile(StorageProvider provider, String authToken, GoogleDrive.DriveFileInfo fileInfo) {
        try {
            log.debug("Parsing recipe file: {} ({})", fileInfo.name(), fileInfo.id());
            String yamlContent = provider.getFileContent(authToken, fileInfo.id());
            Recipe recipe = recipeParser.parse(yamlContent);
            RecipeDto dto = recipeMapper.toDto(recipe, fileInfo);
            log.debug("Successfully parsed: {}", dto.getTitle());
            return dto;
        } catch (Exception e) {
            log.error("Failed to parse recipe file: {} - Skipping. Error: {}",
                    fileInfo.name(), e.getMessage());
            return null;
        }
    }

    /**
     * Decompresses content only when compression is BASE64_GZIP.
     */
    private String decompressContent(String content, Compression compression) throws IOException {
        if (content == null || content.isBlank()) return content;
        if (compression != Compression.BASE64_GZIP) return content;
        return compressor.decompress(content);
    }

    private String convertRecipeToYaml(Recipe recipe) {
        try {
            return validationService.toYaml(recipe);
        } catch (RecipeSerializeException e) {
            log.error("Failed to serialize Recipe to YAML - Title: {}",
                    recipe.metadata() != null ? recipe.metadata().title() : "N/A", e);
            throw new RuntimeException("Failed to convert recipe to YAML for storage", e);
        }
    }

    /** Loads page content when the cache cannot answer without it. */
    @FunctionalInterface
    interface PageLoader {
        PageContent load() throws IOException;
    }

    /**
     * Where a request's page comes from. A <em>provided</em> page came with the request (HTML from the extension);
     * loading it costs nothing. Otherwise SAR fetches it, either with a blocked-page check ({@code checked}: a
     * challenge, soft-404 or JS shell page is rejected) or without one. {@link #load()} calls the loader at most
     * once.
     */
    static final class PageSource {
        private final boolean provided;
        private final boolean checkedFetch;
        private final PageLoader loader;
        private PageContent page;

        private PageSource(boolean provided, boolean checkedFetch, PageLoader loader) {
            this.provided = provided;
            this.checkedFetch = checkedFetch;
            this.loader = loader;
        }

        static PageSource provided(PageLoader loader) {
            return new PageSource(true, false, loader);
        }

        static PageSource fetched(PageLoader loader, boolean checked) {
            return new PageSource(false, checked, loader);
        }

        boolean provided() {
            return provided;
        }

        /**
         * True when a "no recipe" verdict on this page can be trusted: the page came with the request, or SAR
         * fetched it as HTML with the blocked-page check. Markdown from markdown.new may be an undetected
         * challenge page.
         */
        boolean checked(PageContent loaded) {
            return provided || (checkedFetch && !loaded.isMarkdown());
        }

        PageContent load() throws IOException {
            if (page == null) {
                page = loader.load();
            }
            return page;
        }
    }

    public record RecipeListResult(List<RecipeDto> recipes, String nextPageToken) {
    }
}
