package net.shamansoft.cookbook.service;

import net.shamansoft.cookbook.client.GoogleDrive;
import net.shamansoft.cookbook.dto.StorageType;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Provider-agnostic storage operation surface used by RecipeService / RecipeMediaProxyService.
 * Method names mirror {@link DriveService} so existing consumers change only which bean they call.
 */
public interface StorageProvider {

    StorageType type();

    /**
     * Name for a new recipe file saved from this page output. Google Drive uses the title (and still
     * overwrites a same-named file, as before page tags); Dropbox adds the page-key suffix.
     */
    String resolveFileName(String accessToken, String folderId, String title, SourceTag source);

    /**
     * Ensure the recipe folder exists.
     *
     * @param accessToken provider access token
     * @param folderName  desired folder name (may be blank → provider default / app-folder root)
     * @return the folder reference (id may be a Drive id, or a Dropbox path such as "" or "/Sub")
     */
    FolderRef getOrCreateFolder(String accessToken, String folderName);

    /**
     * Creates or overwrites the recipe file, marking it with the page output it was saved from.
     */
    DriveService.UploadResult uploadRecipeYaml(String accessToken, String folderId, String fileName, String content,
                                               SourceTag source);

    /**
     * Recipe files in the folder that were saved from the page with this key. Google Drive matches the
     * {@code sarPageKey} app property; Dropbox lists the folder and matches the page-key suffix in file
     * names. Neither uses full-text search. Files saved before page tagging are not found: on Drive a
     * re-save by name adds the tag, and on Dropbox a re-save renames a title-only file of the same source
     * (see {@link #findTitleOnlyRecipeFile}).
     */
    List<SourceFile> findRecipeFilesByPage(String accessToken, String folderId, String pageKey);

    /**
     * A recipe file saved before page tagging under the title-only name ({@code <title>.yaml}), if the
     * provider names files that way and one exists. Only Dropbox does; the caller decides whether the file
     * belongs to the page before claiming it. The returned file has output 0.
     */
    Optional<SourceFile> findTitleOnlyRecipeFile(String accessToken, String folderId, String title);

    /**
     * Deletes a title-only recipe file after its content was rewritten under the page-suffixed name.
     *
     * @throws UnsupportedOperationException for providers without title-only files
     */
    void deleteTitleOnlyRecipeFile(String accessToken, SourceFile file);

    GoogleDrive.DriveFileListResult listRecipeFiles(String accessToken, String folderId, int pageSize, String pageToken);

    String getFileContent(String accessToken, String fileId);

    byte[] downloadFile(String accessToken, String fileId);

    String getFileMimeType(String accessToken, String fileId);

    GoogleDrive.DriveFileMetadata getFileMetadata(String accessToken, String fileId);

    /**
     * Content of the recipe file with this name in the folder, if one exists (used to keep user data on re-save).
     */
    Optional<String> findRecipeYaml(String accessToken, String folderId, String fileName);

    /**
     * Replace the content of an existing file addressed by id, keeping its id and name.
     */
    void updateFileContent(String accessToken, String fileId, String content);

    record FolderRef(String id, String name) {
    }

    /**
     * Page a recipe file was saved from: its {@link PageKey} and the 1-based index of the recipe among
     * the page's outputs.
     */
    record SourceTag(String pageKey, int output) {
        public SourceTag {
            PageKey.requireValid(pageKey);
            if (output < 1) {
                throw new IllegalArgumentException("Output index starts at 1");
            }
        }
    }

    /**
     * A recipe file found by page key, with the output index it was saved as, its browser link and its
     * last modification time in storage (Drive {@code modifiedTime}, Dropbox {@code server_modified};
     * null when unknown).
     */
    record SourceFile(String id, String name, int output, String url, Instant modifiedAt) {

        /** Parses a storage timestamp (RFC 3339); null when absent or unreadable. */
        public static Instant parseTime(String value) {
            try {
                return value == null ? null : Instant.parse(value);
            } catch (java.time.format.DateTimeParseException e) {
                return null;
            }
        }
    }
}
