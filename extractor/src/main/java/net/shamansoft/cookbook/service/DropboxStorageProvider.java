package net.shamansoft.cookbook.service;

import lombok.extern.slf4j.Slf4j;
import net.shamansoft.cookbook.client.ClientException;
import net.shamansoft.cookbook.client.DropboxClient;
import net.shamansoft.cookbook.client.GoogleDrive;
import net.shamansoft.cookbook.dto.StorageType;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.util.UriUtils;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@link StorageProvider} backed by Dropbox (App-folder access). Paths are relative to the
 * app folder; {@code ""} is the app-folder root. Recipe/media files are addressed by Dropbox id.
 */
@Slf4j
@Service
public class DropboxStorageProvider implements StorageProvider {

    private static final String DROPBOX_HOME = "https://www.dropbox.com/home";
    private static final String YAML = ".yaml";
    private static final String PAGE_SUFFIX = "--";
    private static final int LIST_LIMIT = 2000;

    private final DropboxClient dropboxClient;
    private final Transliterator transliterator;

    /** Name of the app folder under the user's /Apps (= the Dropbox app's name); only used to build web links. */
    @Value("${cookbook.dropbox.app-folder-name:}")
    private String appFolderName;

    public DropboxStorageProvider(DropboxClient dropboxClient, Transliterator transliterator) {
        this.dropboxClient = dropboxClient;
        this.transliterator = transliterator;
    }

    @Override
    public StorageType type() {
        return StorageType.DROPBOX;
    }

    public String generateFileName(String title) {
        String lowerAscii = transliterator.toAsciiKebab(title);
        String base = lowerAscii == null || lowerAscii.isEmpty()
                ? "recipe-" + System.currentTimeMillis()
                : lowerAscii;
        return base + YAML;
    }

    /**
     * Always the page-suffixed name: existing files of the page are found and updated by the caller, and
     * a title-only file is renamed to this name only when it belongs to the page.
     */
    @Override
    public String resolveFileName(String accessToken, String folderId, String title, SourceTag source) {
        return generateFileName(title, source);
    }

    @Override
    public void deleteTitleOnlyRecipeFile(String accessToken, SourceFile file) {
        dropboxClient.delete(fileRef(file.id()), accessToken);
    }

    /**
     * Title-based name plus the short page key, so a page's files can be found by name:
     * {@code <title>--<key10>.yaml}, and {@code <title>--<key10>-<n>.yaml} for output n &gt; 1.
     */
    String generateFileName(String title, SourceTag source) {
        String titleName = generateFileName(title);
        String base = titleName.substring(0, titleName.length() - YAML.length());
        String output = source.output() > 1 ? "-" + source.output() : "";
        return base + PAGE_SUFFIX + PageKey.shortForm(source.pageKey()) + output + YAML;
    }

    @Override
    public FolderRef getOrCreateFolder(String accessToken, String folderName) {
        String sub = normalizeSubfolder(folderName);
        if (sub.isEmpty()) {
            // App-folder root: nothing to create (Dropbox provisions the app folder on first write).
            return new FolderRef("", folderName == null ? "" : folderName.trim());
        }
        dropboxClient.createFolder(sub, accessToken);
        return new FolderRef(sub, folderName.trim());
    }

    @Override
    public DriveService.UploadResult uploadRecipeYaml(String accessToken, String folderId, String fileName,
                                                      String content, SourceTag source, Optional<SourceFile> existing) {
        // An upload replaces a file with the same path, so it does not matter whether one exists
        String path = joinPath(folderId, fileName);
        DropboxClient.FileEntry entry =
                dropboxClient.upload(path, content.getBytes(StandardCharsets.UTF_8), accessToken);
        return new DriveService.UploadResult(entry.id(), webUrl(entry.pathDisplay() != null ? entry.pathDisplay() : path));
    }

    /** Uploads to the listed file's path: one call, where {@link #updateFileContent} first resolves the id. */
    @Override
    public void overwriteRecipeFile(String accessToken, String folderId, SourceFile file, String content) {
        dropboxClient.upload(joinPath(folderId, file.name()), content.getBytes(StandardCharsets.UTF_8), accessToken);
    }

    /**
     * Browser link to a file. Clients open {@code fileUrl} as-is, so it must be a real URL, not a
     * Dropbox path. Without a configured app-folder name the best we can do is the Dropbox home.
     */
    private String webUrl(String pathInAppFolder) {
        if (appFolderName == null || appFolderName.isBlank()) {
            return DROPBOX_HOME;
        }
        return DROPBOX_HOME + UriUtils.encodePath("/Apps/" + appFolderName.trim() + pathInAppFolder, StandardCharsets.UTF_8);
    }

    @Override
    public GoogleDrive.DriveFileListResult listRecipeFiles(String accessToken, String folderId, int pageSize, String pageToken) {
        DropboxClient.ListResult result = (pageToken == null)
                ? dropboxClient.listFolder(rootPath(folderId), pageSize, accessToken)
                : dropboxClient.listFolderContinue(pageToken, accessToken);

        List<GoogleDrive.DriveFileInfo> files = result.files().stream()
                .filter(f -> f.name() != null && f.name().endsWith(".yaml"))
                .map(f -> new GoogleDrive.DriveFileInfo(f.id(), f.name(), f.serverModified()))
                .toList();

        String nextPageToken = result.hasMore() ? result.cursor() : null;
        return new GoogleDrive.DriveFileListResult(files, nextPageToken);
    }

    /**
     * Lists the folder once (following the cursor) and answers every question from the listing. Uses list_folder
     * rather than search, which is not immediately consistent after a write.
     */
    @Override
    public PageLookup lookUpPage(String accessToken, String folderId, String pageKey) {
        PageKey.requireValid(pageKey);
        List<DropboxClient.FileEntry> listing = new ArrayList<>();
        DropboxClient.ListResult page = dropboxClient.listFolder(rootPath(folderId), LIST_LIMIT, accessToken);
        listing.addAll(page.files());
        while (page.hasMore()) {
            page = dropboxClient.listFolderContinue(page.cursor(), accessToken);
            listing.addAll(page.files());
        }
        return new FolderListing(folderId, pageKey, listing);
    }

    private final class FolderListing implements PageLookup {
        private final String folderId;
        private final Pattern pageFile;
        private final List<DropboxClient.FileEntry> listing;

        private FolderListing(String folderId, String pageKey, List<DropboxClient.FileEntry> listing) {
            this.folderId = folderId;
            this.pageFile = Pattern.compile(".*" + PAGE_SUFFIX + Pattern.quote(PageKey.shortForm(pageKey))
                    + "(?:-(\\d+))?" + Pattern.quote(YAML));
            this.listing = listing;
        }

        @Override
        public List<SourceFile> files() {
            List<SourceFile> found = new ArrayList<>();
            for (DropboxClient.FileEntry file : listing) {
                Matcher m = file.name() == null ? null : pageFile.matcher(file.name());
                if (m != null && m.matches()) {
                    found.add(sourceFile(file, m.group(1) == null ? 1 : Integer.parseInt(m.group(1))));
                }
            }
            return found;
        }

        @Override
        public Optional<SourceFile> titleOnly(String title) {
            return named(generateFileName(title));
        }

        /** Dropbox paths ignore case, so "Pie.yaml" is the file that an upload of "pie.yaml" replaces. */
        @Override
        public Optional<SourceFile> named(String fileName) {
            return listing.stream().filter(file -> fileName.equalsIgnoreCase(file.name())).findFirst()
                    .map(file -> sourceFile(file, 0));
        }

        private SourceFile sourceFile(DropboxClient.FileEntry file, int output) {
            return new SourceFile(file.id(), file.name(), output,
                    webUrl(file.pathDisplay() != null ? file.pathDisplay() : joinPath(folderId, file.name())),
                    SourceFile.parseTime(file.serverModified()));
        }
    }

    @Override
    public String getFileContent(String accessToken, String fileId) {
        return dropboxClient.downloadAsString(fileRef(fileId), accessToken);
    }

    @Override
    public byte[] downloadFile(String accessToken, String fileId) {
        return dropboxClient.downloadAsBytes(fileRef(fileId), accessToken);
    }

    @Override
    public String getFileMimeType(String accessToken, String fileId) {
        return mimeTypeForName(dropboxClient.getMetadata(fileRef(fileId), accessToken).name());
    }

    @Override
    public GoogleDrive.DriveFileMetadata getFileMetadata(String accessToken, String fileId) {
        DropboxClient.FileEntry e = dropboxClient.getMetadata(fileRef(fileId), accessToken);
        return new GoogleDrive.DriveFileMetadata(e.id(), e.name(), mimeTypeForName(e.name()), e.serverModified());
    }

    /**
     * Dropbox uploads take a path, not an id: resolve the id to the file's current path and overwrite it
     * there. Overwriting keeps the file's Dropbox id.
     */
    @Override
    public void updateFileContent(String accessToken, String fileId, String content) {
        DropboxClient.FileEntry entry = dropboxClient.getMetadata(fileRef(fileId), accessToken);
        dropboxClient.upload(entry.pathDisplay(), content.getBytes(StandardCharsets.UTF_8), accessToken);
    }

    /**
     * Dropbox only accepts {@code id:...} or {@code /path} references. Anything else (e.g. a Google
     * Drive id a client cached before the user switched provider) cannot exist here: report it as
     * not found instead of letting Dropbox reject the request as malformed.
     */
    static String fileRef(String fileId) {
        if (fileId == null || !(fileId.startsWith("id:") || fileId.startsWith("/"))) {
            throw new ClientException("Dropbox file not found: " + fileId);
        }
        return fileId;
    }

    /** App-folder root is "" (also accept "/"); a stored subfolder path is returned as-is. */
    static String rootPath(String folderId) {
        return (folderId == null || folderId.isBlank() || "/".equals(folderId)) ? "" : folderId;
    }

    static String joinPath(String folderId, String fileName) {
        String root = rootPath(folderId);
        return root.isEmpty() ? "/" + fileName : root + "/" + fileName;
    }

    static String normalizeSubfolder(String folderName) {
        if (folderName == null || folderName.isBlank()) {
            return "";
        }
        String n = folderName.trim();
        return n.startsWith("/") ? n : "/" + n;
    }

    static String mimeTypeForName(String name) {
        if (name == null) {
            return "application/octet-stream";
        }
        String lower = name.toLowerCase();
        if (lower.endsWith(".yaml") || lower.endsWith(".yml")) {
            return "application/x-yaml";
        }
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) {
            return "image/jpeg";
        }
        if (lower.endsWith(".png")) {
            return "image/png";
        }
        if (lower.endsWith(".gif")) {
            return "image/gif";
        }
        if (lower.endsWith(".webp")) {
            return "image/webp";
        }
        if (lower.endsWith(".pdf")) {
            return "application/pdf";
        }
        return "application/octet-stream";
    }
}
