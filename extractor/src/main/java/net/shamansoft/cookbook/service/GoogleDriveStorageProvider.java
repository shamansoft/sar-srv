package net.shamansoft.cookbook.service;

import net.shamansoft.cookbook.client.GoogleDrive;
import net.shamansoft.cookbook.dto.StorageType;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * {@link StorageProvider} backed by Google Drive. Delegates all file operations to the
 * existing {@link GoogleDriveService} bean (single source of truth for Drive logic).
 */
@Service
public class GoogleDriveStorageProvider implements StorageProvider {

    private final DriveService googleDriveService;

    @Value("${cookbook.drive.folder-name}")
    private String folderName;

    public GoogleDriveStorageProvider(DriveService googleDriveService) {
        this.googleDriveService = googleDriveService;
    }

    @Override
    public StorageType type() {
        return StorageType.GOOGLE_DRIVE;
    }

    @Override
    public String resolveFileName(String accessToken, String folderId, String title, SourceTag source) {
        return googleDriveService.generateFileName(title);
    }

    @Override
    public FolderRef getOrCreateFolder(String accessToken, String folderName) {
        String id = googleDriveService.getOrCreateFolder(accessToken);
        return new FolderRef(id, this.folderName);
    }

    @Override
    public DriveService.UploadResult uploadRecipeYaml(String accessToken, String folderId, String fileName,
                                                      String content, SourceTag source, Optional<SourceFile> existing) {
        return googleDriveService.uploadRecipeYaml(accessToken, folderId, fileName, content, Map.of(
                GoogleDrive.SAR_PAGE_KEY, source.pageKey(),
                GoogleDrive.SAR_OUTPUT, String.valueOf(source.output())), existing.map(SourceFile::id));
    }

    @Override
    public void overwriteRecipeFile(String accessToken, String folderId, SourceFile file, String content) {
        googleDriveService.updateFileContent(accessToken, file.id(), content);
    }

    @Override
    public PageLookup lookUpPage(String accessToken, String folderId, String pageKey) {
        List<SourceFile> files = googleDriveService.findFilesByPageKey(accessToken, folderId, pageKey).stream()
                .map(f -> new SourceFile(f.id(), f.name(), outputIndex(f.appProperties().get(GoogleDrive.SAR_OUTPUT)),
                        url(f.id(), f.name()), SourceFile.parseTime(f.modifiedTime())))
                .toList();
        return new PageLookup() {
            @Override
            public List<SourceFile> files() {
                return files;
            }

            /** Drive files are matched by name on save, so there is no separate title-only file to claim. */
            @Override
            public Optional<SourceFile> titleOnly(String title) {
                return Optional.empty();
            }

            @Override
            public Optional<SourceFile> named(String fileName) {
                return googleDriveService.findFile(accessToken, folderId, fileName)
                        .map(id -> new SourceFile(id, fileName, 0, url(id, fileName), null));
            }
        };
    }

    private static String url(String id, String name) {
        return new GoogleDrive.Item(id, name).url();
    }

    @Override
    public void deleteTitleOnlyRecipeFile(String accessToken, SourceFile file) {
        throw new UnsupportedOperationException("Google Drive recipe files are never renamed by deletion");
    }

    /** A file without a readable {@code sarOutput} counts as output 1. */
    private static int outputIndex(String value) {
        try {
            return value == null ? 1 : Math.max(1, Integer.parseInt(value));
        } catch (NumberFormatException notANumber) {
            return 1;
        }
    }

    @Override
    public GoogleDrive.DriveFileListResult listRecipeFiles(String accessToken, String folderId, int pageSize, String pageToken) {
        return googleDriveService.listRecipeFiles(accessToken, folderId, pageSize, pageToken);
    }

    @Override
    public String getFileContent(String accessToken, String fileId) {
        return googleDriveService.getFileContent(accessToken, fileId);
    }

    @Override
    public byte[] downloadFile(String accessToken, String fileId) {
        return googleDriveService.downloadFile(accessToken, fileId);
    }

    @Override
    public String getFileMimeType(String accessToken, String fileId) {
        return googleDriveService.getFileMimeType(accessToken, fileId);
    }

    @Override
    public GoogleDrive.DriveFileMetadata getFileMetadata(String accessToken, String fileId) {
        return googleDriveService.getFileMetadata(accessToken, fileId);
    }

    @Override
    public void updateFileContent(String accessToken, String fileId, String content) {
        googleDriveService.updateFileContent(accessToken, fileId, content);
    }
}
