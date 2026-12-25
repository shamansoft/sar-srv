package net.shamansoft.cookbook.service;

import net.shamansoft.cookbook.client.GoogleDrive;
import net.shamansoft.cookbook.dto.StorageType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class GoogleDriveStorageProviderTest {

    @Mock
    private GoogleDriveService googleDriveService;

    @InjectMocks
    private GoogleDriveStorageProvider provider;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        ReflectionTestUtils.setField(provider, "folderName", "_save_a_recipe");
    }

    @Test
    void type_isGoogleDrive() {
        assertThat(provider.type()).isEqualTo(StorageType.GOOGLE_DRIVE);
    }

    @Test
    void getOrCreateFolder_delegatesAndUsesConfiguredName() {
        when(googleDriveService.getOrCreateFolder("token")).thenReturn("folder-123");

        StorageProvider.FolderRef ref = provider.getOrCreateFolder("token", "ignored");

        assertThat(ref.id()).isEqualTo("folder-123");
        assertThat(ref.name()).isEqualTo("_save_a_recipe");
    }

    @Test
    void listRecipeFiles_delegates() {
        GoogleDrive.DriveFileListResult expected =
                new GoogleDrive.DriveFileListResult(java.util.List.of(), "next");
        when(googleDriveService.listRecipeFiles("token", "folder", 20, null)).thenReturn(expected);

        assertThat(provider.listRecipeFiles("token", "folder", 20, null)).isSameAs(expected);
    }

    private static final String PAGE_KEY = "0123456789abcdef".repeat(4);

    @Test
    void uploadRecipeYaml_tagsTheFileWithItsPageOutput() {
        DriveService.UploadResult expected = new DriveService.UploadResult("id1", "url1");
        when(googleDriveService.uploadRecipeYaml("token", "folder", "a.yaml", "yaml",
                java.util.Map.of("sarPageKey", PAGE_KEY, "sarOutput", "2"), java.util.Optional.empty())).thenReturn(expected);

        assertThat(provider.uploadRecipeYaml("token", "folder", "a.yaml", "yaml",
                new StorageProvider.SourceTag(PAGE_KEY, 2), java.util.Optional.empty())).isSameAs(expected);
    }

    @Test
    void generateFileName_keepsTheTitleBasedDriveName() {
        when(googleDriveService.generateFileName("Pie")).thenReturn("pie.yaml");

        assertThat(provider.resolveFileName("token", "folder", "Pie", new StorageProvider.SourceTag(PAGE_KEY, 2)))
                .isEqualTo("pie.yaml");
    }

    @Test
    void lookUpPage_readsTheOutputIndex() {
        when(googleDriveService.findFilesByPageKey("token", "folder", PAGE_KEY)).thenReturn(java.util.List.of(
                new GoogleDrive.TaggedFile("f1", "pie.yaml", java.util.Map.of("sarPageKey", PAGE_KEY, "sarOutput", "1"), "2026-12-01T10:00:00.000Z"),
                new GoogleDrive.TaggedFile("f2", "tart.yaml", java.util.Map.of("sarPageKey", PAGE_KEY, "sarOutput", "2"), null),
                new GoogleDrive.TaggedFile("f3", "odd.yaml", java.util.Map.of("sarPageKey", PAGE_KEY), "garbage")));

        assertThat(provider.lookUpPage("token", "folder", PAGE_KEY).files()).containsExactly(
                new StorageProvider.SourceFile("f1", "pie.yaml", 1, "https://drive.google.com/file/d/f1/view",
                        java.time.Instant.parse("2026-12-01T10:00:00Z")),
                new StorageProvider.SourceFile("f2", "tart.yaml", 2, "https://drive.google.com/file/d/f2/view", null),
                new StorageProvider.SourceFile("f3", "odd.yaml", 1, "https://drive.google.com/file/d/f3/view", null));
    }

    @Test
    void aFileFoundByNameIsReplacedByIdWithoutASecondLookup() {
        when(googleDriveService.findFile("token", "folder", "a.yaml")).thenReturn(java.util.Optional.of("file-1"));

        var found = provider.lookUpPage("token", "folder", PAGE_KEY).named("a.yaml");
        provider.uploadRecipeYaml("token", "folder", "a.yaml", "yaml", new StorageProvider.SourceTag(PAGE_KEY, 1), found);

        verify(googleDriveService).uploadRecipeYaml("token", "folder", "a.yaml", "yaml",
                java.util.Map.of("sarPageKey", PAGE_KEY, "sarOutput", "1"), java.util.Optional.of("file-1"));
        verify(googleDriveService, org.mockito.Mockito.times(1)).findFile("token", "folder", "a.yaml");
    }

    @Test
    void contentIsReplacedById() {
        provider.updateFileContent("token", "file-1", "new");
        provider.overwriteRecipeFile("token", "folder",
                new StorageProvider.SourceFile("file-2", "a.yaml", 1, "u", null), "newer");

        verify(googleDriveService).updateFileContent("token", "file-1", "new");
        verify(googleDriveService).updateFileContent("token", "file-2", "newer");
    }
}
