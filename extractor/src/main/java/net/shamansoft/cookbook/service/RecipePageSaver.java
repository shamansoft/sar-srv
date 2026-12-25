package net.shamansoft.cookbook.service;

import net.shamansoft.cookbook.usage.SaveEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.shamansoft.cookbook.dto.RecipeItemResult;
import net.shamansoft.cookbook.dto.StorageInfo;
import net.shamansoft.cookbook.entitlement.PageSaveBilling;
import net.shamansoft.cookbook.exception.InvalidRecipeFormatException;
import net.shamansoft.recipe.model.Recipe;
import net.shamansoft.recipe.parser.RecipeSerializeException;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientResponseException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Writes one page's extracted recipes to the user's storage and settles the page's billing reservation.
 * <ul>
 *   <li>Each output is matched to the page's existing file by output index (Drive {@code appProperties},
 *       Dropbox name suffix). On Dropbox, an output without a match may claim a title-only file saved
 *       before page suffixes, but only if the {@code source} inside it is the same page.</li>
 *   <li>Re-grab rule: when every output matches a file from a previous save (modified in storage more
 *       than 5 s before this reservation was authorized) with the same {@code source_hash}, extracted less than three
 *       calendar months ago, and the page has no extra outputs, nothing is written and the reservation is
 *       released (free). Otherwise the files are written and one unit is spent.</li>
 *   <li>A matched file is updated in place (same Drive id or Dropbox path), even when its title changed.
 *       A claimed title-only Dropbox file is rewritten under the page-suffixed name and then deleted.
 *       A genuinely new output is written under its title-based name: on Dropbox that is a new suffixed
 *       file; on Google Drive it overwrites and re-tags any same-named file in the folder, as before page
 *       tags.</li>
 *   <li>A failure before any write releases the reservation. A failure once a write may have happened
 *       keeps it: the outcome is ambiguous, so it expires and the next request for the page takes it
 *       over.</li>
 * </ul>
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class RecipePageSaver {

    /** A page re-grabbed this long after its previous extraction is charged even when unchanged. */
    static final int FREE_REGRAB_MONTHS = 3;

    /**
     * A matched file is a previous save only if storage modified it more than this long before the
     * reservation was authorized. The margin covers Dropbox's whole-second {@code server_modified} and clock
     * skew between SAR and the storage provider; a file inside it is treated as written by this reservation,
     * so the page is charged.
     */
    static final Duration PREVIOUS_SAVE_MARGIN = Duration.ofSeconds(5);

    private final RecipeParser recipeParser;
    private final RecipeValidationService validationService;
    private final UrlKeyService urlKeyService;
    private final Clock clock;

    /**
     * Saves the page's recipes and settles {@code save}.
     *
     * @return one result per output, in output order (the existing files when the page is unchanged)
     */
    public List<RecipeItemResult> save(PageSaveBilling.PageSave save, StorageProvider provider, StorageInfo storage,
                                       String pageKey, String fallbackTitle, List<Recipe> recipes) {
        List<Write> writes;
        try {
            if (recipes.isEmpty()) {
                save.release();
                SaveEvent.current().outcome("empty_result", 0);
                return List.of();
            }
            List<Recipe> stamped = recipes.stream().map(this::withExtractionFacts).toList();
            StorageProvider.PageLookup lookup = SaveEvent.current().time(SaveEvent.Step.STORAGE_FIND,
                    () -> provider.lookUpPage(storage.accessToken(), storage.folderId(), pageKey));
            PageFiles existing = SaveEvent.current().time(SaveEvent.Step.STORAGE_FIND,
                    () -> findPageFiles(provider, storage, lookup, pageKey, stamped, fallbackTitle));
            Instant now = clock.instant();
            Instant reservedAt = save.authorizedAt() != null ? save.authorizedAt() : now;
            if (existing.unchanged(stamped, now, reservedAt)) {
                log.info("Re-grab of an unchanged page; returning {} existing file(s) without a charge", stamped.size());
                save.release();
                SaveEvent.current().outcome("unchanged", stamped.size());
                return existing.results();
            }
            writes = SaveEvent.current().time(SaveEvent.Step.STORAGE_FIND,
                    () -> planWrites(provider, storage, lookup, pageKey, fallbackTitle, stamped, existing));
        } catch (RuntimeException e) {
            save.release();
            throw e;
        }

        List<RecipeItemResult> results = new ArrayList<>();
        Map<String, StorageProvider.SourceFile> written = new HashMap<>();
        try {
            for (Write write : writes) {
                results.add(SaveEvent.current().time(SaveEvent.Step.STORAGE_WRITE,
                        () -> write.execute(provider, storage, written)));
            }
        } catch (RuntimeException e) {
            if (results.isEmpty() && definitive(e)) {
                save.release();
            } else {
                log.warn("Recipe save ended with an ambiguous or partial write ({} of {} written); "
                        + "keeping the billing reservation until it expires", results.size(), writes.size());
            }
            throw e;
        }
        save.spend();
        SaveEvent.current().outcome("saved", results.size());
        return results;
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
     * (if any) onto a freshly extracted recipe. Extraction sets {@code date_created}, so the existing date
     * replaces it; extraction never sets {@code user_tags} or {@code user_notes}.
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

    private PageFiles findPageFiles(StorageProvider provider, StorageInfo storage, StorageProvider.PageLookup lookup,
                                    String pageKey, List<Recipe> stamped, String fallbackTitle) {
        Map<Integer, List<StorageProvider.SourceFile>> byOutput = lookup.files().stream()
                .collect(Collectors.groupingBy(StorageProvider.SourceFile::output));
        boolean extraOutputs = byOutput.keySet().stream().anyMatch(output -> output > stamped.size());
        List<Match> matches = new ArrayList<>();
        Set<String> claimed = new HashSet<>();
        for (int i = 0; i < stamped.size(); i++) {
            List<StorageProvider.SourceFile> files = byOutput.getOrDefault(i + 1, List.of());
            Match match = null;
            if (files.size() == 1) {
                match = read(provider, storage, files.get(0), false);
            } else if (files.isEmpty()) {
                match = titleOnlyMatch(provider, storage, lookup, pageKey, titleOf(stamped.get(i), fallbackTitle),
                        claimed);
            } else {
                log.warn("Output {} of the page has {} tagged files; treating it as new", i + 1, files.size());
            }
            if (match != null) {
                claimed.add(match.file().id());
            }
            matches.add(match);
        }
        return new PageFiles(matches, extraOutputs);
    }

    private Match titleOnlyMatch(StorageProvider provider, StorageInfo storage, StorageProvider.PageLookup lookup,
                                 String pageKey, String title, Set<String> claimed) {
        Optional<StorageProvider.SourceFile> file = lookup.titleOnly(title);
        if (file.isEmpty() || claimed.contains(file.get().id())) {
            return null;
        }
        Match match = read(provider, storage, file.get(), true);
        String source = match.recipe() == null || match.recipe().metadata() == null
                ? null : match.recipe().metadata().source();
        if (!samePage(source, pageKey)) {
            log.info("Title-only file {} belongs to another source; leaving it untouched", file.get().name());
            return null;
        }
        return match;
    }

    private boolean samePage(String source, String pageKey) {
        if (source == null || source.isBlank()) {
            return false;
        }
        try {
            return PageKey.forUrl(urlKeyService, source).equals(pageKey);
        } catch (IllegalArgumentException notAUrl) {
            return false;
        }
    }

    private Match read(StorageProvider provider, StorageInfo storage, StorageProvider.SourceFile file, boolean titleOnly) {
        String yaml = provider.getFileContent(storage.accessToken(), file.id());
        Recipe recipe = null;
        try {
            recipe = recipeParser.parse(yaml);
        } catch (InvalidRecipeFormatException e) {
            log.warn("Existing recipe file {} is not a valid recipe: {}", file.name(), e.getMessage());
        }
        return new Match(file, yaml, recipe, titleOnly);
    }

    private List<Write> planWrites(StorageProvider provider, StorageInfo storage, StorageProvider.PageLookup lookup,
                                   String pageKey, String fallbackTitle, List<Recipe> stamped, PageFiles existing) {
        List<Write> writes = new ArrayList<>();
        for (int i = 0; i < stamped.size(); i++) {
            Recipe recipe = stamped.get(i);
            String title = titleOf(recipe, fallbackTitle);
            StorageProvider.SourceTag tag = new StorageProvider.SourceTag(pageKey, i + 1);
            Match match = existing.matches().get(i);
            if (match != null && !match.titleOnly()) {
                String yaml = toYaml(withExistingUserData(recipe, Optional.of(match.yaml())));
                writes.add(new Write(title, tag, null, yaml, match, Optional.empty()));
            } else {
                String fileName = provider.resolveFileName(storage.accessToken(), storage.folderId(), title, tag);
                // The same-named file this write will replace (Google Drive keeps that behaviour). A failed lookup or
                // read fails the save before anything is written, so its user notes and tags are never lost.
                Optional<StorageProvider.SourceFile> replaced = lookup.named(fileName);
                Optional<String> carried = match != null ? Optional.of(match.yaml())
                        : replaced.map(file -> provider.getFileContent(storage.accessToken(), file.id()));
                writes.add(new Write(title, tag, fileName, toYaml(withExistingUserData(recipe, carried)), match, replaced));
            }
        }
        return writes;
    }

    private String toYaml(Recipe recipe) {
        try {
            return validationService.toYaml(recipe);
        } catch (RecipeSerializeException e) {
            log.error("Failed to serialize Recipe to YAML - Title: {}",
                    recipe.metadata() != null ? recipe.metadata().title() : "N/A", e);
            throw new RuntimeException("Failed to convert recipe to YAML for storage", e);
        }
    }

    private static String titleOf(Recipe recipe, String fallbackTitle) {
        return recipe.metadata() != null && recipe.metadata().title() != null
                ? recipe.metadata().title() : fallbackTitle;
    }

    /**
     * A storage error that proves nothing was written: an HTTP 4xx other than timeout or rate limit.
     * Anything else (timeouts, 5xx, I/O errors) may have written and is ambiguous.
     */
    static boolean definitive(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof RestClientResponseException http) {
                int status = http.getStatusCode().value();
                return status >= 400 && status < 500 && status != 408 && status != 429;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }

    /** An existing file of the page and its parsed content (null when unparsable). */
    private record Match(StorageProvider.SourceFile file, String yaml, Recipe recipe, boolean titleOnly) {
    }

    private record PageFiles(List<Match> matches, boolean extraOutputs) {

        /**
         * @param reservedAt when this page's reservation was authorized: only a file modified in storage
         *                   more than {@link #PREVIOUS_SAVE_MARGIN} before it is a previous save. A newer file was written under this reservation
         *                   (for example an ambiguous write that landed before a takeover), so it is charged.
         */
        boolean unchanged(List<Recipe> stamped, Instant now, Instant reservedAt) {
            if (extraOutputs) {
                return false;
            }
            for (int i = 0; i < stamped.size(); i++) {
                Match match = matches.get(i);
                if (match == null || match.recipe() == null || match.recipe().metadata() == null) {
                    return false;
                }
                Instant modifiedAt = match.file().modifiedAt();
                if (modifiedAt == null || !modifiedAt.isBefore(reservedAt.minus(PREVIOUS_SAVE_MARGIN))) {
                    return false;
                }
                String previousHash = match.recipe().metadata().sourceHash();
                Instant previousExtraction = match.recipe().metadata().extractedAt();
                if (previousHash == null || previousExtraction == null
                        || !previousHash.equals(stamped.get(i).metadata().sourceHash())
                        || !previousExtraction.atZone(ZoneOffset.UTC).plusMonths(FREE_REGRAB_MONTHS)
                        .toInstant().isAfter(now)) {
                    return false;
                }
            }
            return true;
        }

        List<RecipeItemResult> results() {
            return matches.stream()
                    .map(m -> new RecipeItemResult(m.recipe().metadata().title(), m.file().id(), m.file().url()))
                    .toList();
        }
    }

    /**
     * One planned output write: in place for a matched file, otherwise under {@code fileName}, replacing the file
     * that already has that name, if any.
     */
    private record Write(String title, StorageProvider.SourceTag tag, String fileName, String yaml, Match match,
                         Optional<StorageProvider.SourceFile> replaced) {

        boolean inPlace() {
            return match != null && !match.titleOnly();
        }

        /**
         * @param written the files this save wrote so far, by name: the lookup ran before them, and two outputs with
         *                one title share a file on Google Drive
         */
        RecipeItemResult execute(StorageProvider provider, StorageInfo storage,
                                 Map<String, StorageProvider.SourceFile> written) {
            if (inPlace()) {
                provider.overwriteRecipeFile(storage.accessToken(), storage.folderId(), match.file(), yaml);
                return new RecipeItemResult(title, match.file().id(), match.file().url());
            }
            DriveService.UploadResult uploaded = provider.uploadRecipeYaml(
                    storage.accessToken(), storage.folderId(), fileName, yaml, tag,
                    Optional.ofNullable(written.get(fileName)).or(() -> replaced));
            written.put(fileName, new StorageProvider.SourceFile(
                    uploaded.fileId(), fileName, tag.output(), uploaded.fileUrl(), null));
            if (match != null && match.titleOnly()) {
                try {
                    provider.deleteTitleOnlyRecipeFile(storage.accessToken(), match.file());
                } catch (RuntimeException e) {
                    log.warn("Rewrote {} as {} but could not delete the old file: {}",
                            match.file().name(), fileName, e.getMessage());
                }
            }
            return new RecipeItemResult(title, uploaded.fileId(), uploaded.fileUrl());
        }
    }
}
