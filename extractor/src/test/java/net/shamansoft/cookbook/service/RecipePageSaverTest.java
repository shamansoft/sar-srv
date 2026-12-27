package net.shamansoft.cookbook.service;

import net.shamansoft.cookbook.dto.RecipeItemResult;
import net.shamansoft.cookbook.dto.StorageInfo;
import net.shamansoft.cookbook.dto.StorageType;
import net.shamansoft.cookbook.entitlement.PageSaveBilling;
import net.shamansoft.cookbook.exception.StorageNotConnectedException;
import net.shamansoft.recipe.model.Ingredient;
import net.shamansoft.recipe.model.Instruction;
import net.shamansoft.recipe.model.Recipe;
import net.shamansoft.recipe.model.RecipeMetadata;
import net.shamansoft.recipe.parser.RecipeSerializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class RecipePageSaverTest {
    private static final String URL = "https://example.com/pie?utm_source=feed";
    private static final String TOKEN = "token";
    private static final String FOLDER = "folder";
    private static final Instant NOW = Instant.parse("2026-12-15T12:00:00Z");
    /** Storage modification time of files from a previous save, before this reservation. */
    private static final Instant MODIFIED = NOW.minusSeconds(86_400);
    private static final UrlKeyService URLS = new UrlKeyService();
    private static final String PAGE = PageKey.forUrl(URLS, URL);
    private static final RecipeSerializer SERIALIZER = new RecipeSerializer();

    private final StorageProvider provider = mock(StorageProvider.class);
    private final StorageProvider.PageLookup lookup = mock(StorageProvider.PageLookup.class);
    private final PageSaveBilling.PageSave save = mock(PageSaveBilling.PageSave.class);
    private final RecipeParser parser = new RecipeParser();
    private final StorageInfo storage = StorageInfo.builder().type(StorageType.DROPBOX).connected(true)
            .accessToken(TOKEN).connectedAt(NOW).folderId(FOLDER).build();
    private RecipePageSaver saver;

    @BeforeEach
    void setUp() {
        saver = new RecipePageSaver(parser, new RecipeValidationService(), URLS, Clock.fixed(NOW, ZoneOffset.UTC));
        when(provider.lookUpPage(TOKEN, FOLDER, PAGE)).thenReturn(lookup);
        when(provider.resolveFileName(anyString(), anyString(), anyString(), any()))
                .thenAnswer(inv -> inv.getArgument(2, String.class).toLowerCase() + "--new.yaml");
        when(provider.uploadRecipeYaml(anyString(), anyString(), anyString(), anyString(), any(), any()))
                .thenAnswer(inv -> new DriveService.UploadResult("new-" + inv.getArgument(2), "url-new"));
    }

    private static Recipe recipe(String title, String step) {
        return new Recipe(true, "1.0.0", "1.0.0",
                new RecipeMetadata(title, "https://example.com/pie", null, "en", LocalDate.of(2026, 12, 15),
                        null, null, 4, null, null, null, null, null),
                null, List.of(new Ingredient("apples", "6", null, null, false, null, "main")), null,
                List.of(new Instruction(1, step, null, null, null)), null, null, null);
    }

    private static Recipe pie() {
        return recipe("Pie", "Bake");
    }

    /** A stored file as SAR wrote it earlier, with user data. */
    private static String stored(Recipe recipe, Instant extractedAt, String sourceHash) throws Exception {
        Recipe withFacts = recipe.withMetadata(recipe.metadata().withExtraction(extractedAt, sourceHash)
                        .withDateCreated(LocalDate.of(2025, 5, 6)))
                .withUserTags(List.of("weeknight")).withUserNotes("less sugar");
        return SERIALIZER.serialize(withFacts);
    }

    private static String storedUnchanged(Recipe recipe, Instant extractedAt) throws Exception {
        return stored(recipe, extractedAt, RecipeSourceHash.of(recipe));
    }

    private void pageHas(StorageProvider.SourceFile... files) {
        when(lookup.files()).thenReturn(List.of(files));
    }

    private static StorageProvider.SourceFile file(String id, int output) {
        return new StorageProvider.SourceFile(id, id + ".yaml", output, "url-" + id, MODIFIED);
    }

    private List<RecipeItemResult> saveAll(Recipe... recipes) {
        return saver.save(save, provider, storage, PAGE, "Fallback", List.of(recipes));
    }

    private Recipe writtenInPlace(String fileId) {
        ArgumentCaptor<String> yaml = ArgumentCaptor.forClass(String.class);
        verify(provider).overwriteRecipeFile(eq(TOKEN), eq(FOLDER), argThat(file -> file.id().equals(fileId)), yaml.capture());
        return parser.parse(yaml.getValue());
    }

    private Recipe uploaded(String fileName) {
        ArgumentCaptor<String> yaml = ArgumentCaptor.forClass(String.class);
        verify(provider).uploadRecipeYaml(eq(TOKEN), eq(FOLDER), eq(fileName), yaml.capture(), any(), any());
        return parser.parse(yaml.getValue());
    }

    @Test
    void aNewPageIsWrittenUnderATitleNameAndSpendsOneUnit() {
        List<RecipeItemResult> results = saveAll(pie());

        assertThat(results).containsExactly(new RecipeItemResult("Pie", "new-pie--new.yaml", "url-new"));
        verify(provider).uploadRecipeYaml(eq(TOKEN), eq(FOLDER), eq("pie--new.yaml"), anyString(),
                eq(new StorageProvider.SourceTag(PAGE, 1)), any());
        Recipe written = uploaded("pie--new.yaml");
        assertThat(written.metadata().extractedAt()).isEqualTo(NOW);
        assertThat(written.metadata().sourceHash()).isEqualTo(RecipeSourceHash.of(pie()));
        verify(save).spend();
        verify(save, never()).release();
    }

    @Test
    void anUnchangedPageWithinThreeMonthsIsFreeAndNotRewritten() throws Exception {
        pageHas(file("f1", 1));
        when(provider.getFileContent(TOKEN, "f1")).thenReturn(storedUnchanged(pie(), NOW.minusSeconds(86_400 * 30)));

        List<RecipeItemResult> results = saveAll(pie());

        assertThat(results).containsExactly(new RecipeItemResult("Pie", "f1", "url-f1"));
        verify(save).release();
        verify(save, never()).spend();
        verify(provider, never()).overwriteRecipeFile(any(), any(), any(), any());
        verify(provider, never()).uploadRecipeYaml(any(), any(), any(), any(), any(), any());
    }

    @Test
    void theFreeWindowEndsExactlyThreeCalendarMonthsAfterTheLastExtraction() throws Exception {
        pageHas(file("f1", 1));
        Instant justInside = Instant.parse("2026-09-15T12:00:01Z");
        when(provider.getFileContent(TOKEN, "f1")).thenReturn(storedUnchanged(pie(), justInside));
        saveAll(pie());
        verify(save).release();

        PageSaveBilling.PageSave second = mock(PageSaveBilling.PageSave.class);
        when(provider.getFileContent(TOKEN, "f1"))
                .thenReturn(storedUnchanged(pie(), Instant.parse("2026-09-15T12:00:00Z")));
        saver.save(second, provider, storage, PAGE, "Fallback", List.of(pie()));
        verify(second).spend();
        verify(second, never()).release();
        assertThat(writtenInPlace("f1").metadata().extractedAt()).isEqualTo(NOW);
    }

    @Test
    void aChangedRecipeIsUpdatedInPlaceKeepingUserDataAndSpends() throws Exception {
        pageHas(file("f1", 1));
        when(provider.getFileContent(TOKEN, "f1")).thenReturn(storedUnchanged(pie(), NOW.minusSeconds(60)));

        List<RecipeItemResult> results = saveAll(recipe("Apple pie", "Bake longer"));

        assertThat(results).containsExactly(new RecipeItemResult("Apple pie", "f1", "url-f1"));
        Recipe written = writtenInPlace("f1");
        assertThat(written.metadata().title()).isEqualTo("Apple pie");
        assertThat(written.metadata().dateCreated()).isEqualTo(LocalDate.of(2025, 5, 6));
        assertThat(written.userTags()).containsExactly("weeknight");
        assertThat(written.userNotes()).isEqualTo("less sugar");
        verify(provider, never()).uploadRecipeYaml(any(), any(), any(), any(), any(), any());
        verify(provider, never()).resolveFileName(any(), any(), any(), any());
        verify(save).spend();
    }

    @Test
    void missingExtractionFactsAreCharged() throws Exception {
        pageHas(file("f1", 1), file("f2", 2));
        when(provider.getFileContent(TOKEN, "f1")).thenReturn(stored(pie(), null, RecipeSourceHash.of(pie())));
        when(provider.getFileContent(TOKEN, "f2")).thenReturn(stored(recipe("Tart", "Chill"), NOW, null));

        saveAll(pie(), recipe("Tart", "Chill"));

        verify(save, times(1)).spend();
        verify(save, never()).release();
        writtenInPlace("f1");
        writtenInPlace("f2");
    }

    @Test
    void anExtraOutputOnThePageIsCharged() throws Exception {
        pageHas(file("f1", 1), file("f2", 2));
        when(provider.getFileContent(TOKEN, "f1")).thenReturn(storedUnchanged(pie(), NOW));
        when(provider.getFileContent(TOKEN, "f2")).thenReturn(storedUnchanged(recipe("Tart", "Chill"), NOW));

        saveAll(pie());

        verify(save).spend();
        writtenInPlace("f1");
    }

    @Test
    void aMultiRecipePageSpendsOnceAndTagsEachOutput() {
        List<RecipeItemResult> results = saveAll(pie(), recipe("Tart", "Chill"));

        assertThat(results).extracting(RecipeItemResult::title).containsExactly("Pie", "Tart");
        verify(provider).uploadRecipeYaml(any(), any(), eq("tart--new.yaml"), any(),
                eq(new StorageProvider.SourceTag(PAGE, 2)), any());
        verify(save, times(1)).spend();
    }

    @Test
    void twoTaggedFilesForOneOutputAreAmbiguousAndTreatedAsNew() throws Exception {
        pageHas(file("f1", 1), file("f9", 1));

        saveAll(pie());

        verify(provider, never()).getFileContent(any(), any());
        uploaded("pie--new.yaml");
        verify(save).spend();
    }

    @Test
    void aTitleOnlyDropboxFileFromThisPageIsRenamedWithItsUserData() throws Exception {
        var titleOnly = new StorageProvider.SourceFile("id:old", "pie.yaml", 0, "url-old", MODIFIED);
        when(lookup.titleOnly("Pie")).thenReturn(Optional.of(titleOnly));
        when(provider.getFileContent(TOKEN, "id:old")).thenReturn(stored(recipe("Pie", "Old step"), null, null));

        List<RecipeItemResult> results = saveAll(pie());

        assertThat(results).containsExactly(new RecipeItemResult("Pie", "new-pie--new.yaml", "url-new"));
        Recipe written = uploaded("pie--new.yaml");
        assertThat(written.metadata().dateCreated()).isEqualTo(LocalDate.of(2025, 5, 6));
        assertThat(written.userTags()).containsExactly("weeknight");
        verify(provider).deleteTitleOnlyRecipeFile(TOKEN, titleOnly);
                verify(save).spend();
    }

    @Test
    void anUnchangedTitleOnlyFileIsFreeAndKeepsItsName() throws Exception {
        var titleOnly = new StorageProvider.SourceFile("id:old", "pie.yaml", 0, "url-old", MODIFIED);
        when(lookup.titleOnly("Pie")).thenReturn(Optional.of(titleOnly));
        when(provider.getFileContent(TOKEN, "id:old")).thenReturn(storedUnchanged(pie(), NOW.minusSeconds(60)));

        assertThat(saveAll(pie())).containsExactly(new RecipeItemResult("Pie", "id:old", "url-old"));
        verify(save).release();
        verify(provider, never()).deleteTitleOnlyRecipeFile(any(), any());
    }

    @Test
    void aTitleOnlyFileFromAnotherSourceIsLeftAlone() throws Exception {
        var titleOnly = new StorageProvider.SourceFile("id:other", "pie.yaml", 0, "url-other", MODIFIED);
        when(lookup.titleOnly("Pie")).thenReturn(Optional.of(titleOnly));
        Recipe other = new Recipe(true, "1.0.0", "1.0.0",
                new RecipeMetadata("Pie", "https://other.example/pie", null, "en", null, null, null, 4,
                        null, null, null, null, null),
                null, pie().ingredients(), null, pie().instructions(), null, null, null);
        when(provider.getFileContent(TOKEN, "id:other")).thenReturn(stored(other, null, null));

        saveAll(pie());

        Recipe written = uploaded("pie--new.yaml");
        assertThat(written.userTags()).isEmpty();
        verify(provider, never()).deleteTitleOnlyRecipeFile(any(), any());
        verify(save).spend();
    }

    @Test
    void anUnreadableTitleOnlyFileIsLeftAlone() {
        var titleOnly = new StorageProvider.SourceFile("id:bad", "pie.yaml", 0, "url-bad", MODIFIED);
        when(lookup.titleOnly("Pie")).thenReturn(Optional.of(titleOnly));
        when(provider.getFileContent(TOKEN, "id:bad")).thenReturn("not: [valid");

        saveAll(pie());

        uploaded("pie--new.yaml");
        verify(provider, never()).deleteTitleOnlyRecipeFile(any(), any());
    }

    @Test
    void aFailedDeleteAfterTheRenameStillSucceeds() throws Exception {
        var titleOnly = new StorageProvider.SourceFile("id:old", "pie.yaml", 0, "url-old", MODIFIED);
        when(lookup.titleOnly("Pie")).thenReturn(Optional.of(titleOnly));
        when(provider.getFileContent(TOKEN, "id:old")).thenReturn(stored(pie(), null, null));
        doThrow(new IllegalStateException("dropbox 500")).when(provider).deleteTitleOnlyRecipeFile(TOKEN, titleOnly);

        assertThat(saveAll(pie())).hasSize(1);
        verify(save).spend();
    }

    @Test
    void aLookupFailureReleasesAndFails() {
        when(provider.lookUpPage(TOKEN, FOLDER, PAGE)).thenThrow(new IllegalStateException("drive 503"));

        assertThatThrownBy(() -> saveAll(pie())).hasMessage("drive 503");
        verify(save).release();
        verify(provider, never()).uploadRecipeYaml(any(), any(), any(), any(), any(), any());
    }

    @Test
    void aFailedReadOfTheSameNamedFileReleasesAndWritesNothing() {
        when(lookup.named("pie--new.yaml")).thenThrow(new IllegalStateException("drive 500"));

        assertThatThrownBy(() -> saveAll(pie())).hasMessage("drive 500");
        verify(save).release();
        verify(save, never()).spend();
        verify(provider, never()).uploadRecipeYaml(any(), any(), any(), any(), any(), any());
    }

    @Test
    void aSameNamedFileIsReadOnceAndReplacedWithItsUserData() throws Exception {
        var sameName = new StorageProvider.SourceFile("f7", "pie--new.yaml", 0, "url-f7", MODIFIED);
        when(lookup.named("pie--new.yaml")).thenReturn(Optional.of(sameName));
        when(provider.getFileContent(TOKEN, "f7")).thenReturn(stored(pie(), null, null));

        saveAll(pie());

        verify(provider).uploadRecipeYaml(any(), any(), eq("pie--new.yaml"), any(), any(), eq(Optional.of(sameName)));
        assertThat(uploaded("pie--new.yaml").userTags()).containsExactly("weeknight");
        verify(lookup, times(1)).named(any());
    }

    @Test
    void aSecondOutputWithTheSameNameReplacesTheFirst() {
        saveAll(pie(), pie());

        ArgumentCaptor<Optional<StorageProvider.SourceFile>> replaced = ArgumentCaptor.captor();
        verify(provider, times(2)).uploadRecipeYaml(any(), any(), eq("pie--new.yaml"), any(), any(), replaced.capture());
        assertThat(replaced.getAllValues().get(0)).isEmpty();
        assertThat(replaced.getAllValues().get(1)).map(StorageProvider.SourceFile::id).contains("new-pie--new.yaml");
    }

    @Test
    void aRejectedFirstWriteReleases() {
        when(provider.uploadRecipeYaml(anyString(), anyString(), anyString(), anyString(), any(), any()))
                .thenThrow(new RuntimeException("wrapped",
                        HttpClientErrorException.create(HttpStatus.FORBIDDEN, "Forbidden", null, null, null)));

        assertThatThrownBy(() -> saveAll(pie())).hasMessage("wrapped");
        verify(save).release();
        verify(save, never()).spend();
    }

    @Test
    void aRejectedTokenOnTheFirstWriteReleases() {
        when(provider.uploadRecipeYaml(anyString(), anyString(), anyString(), anyString(), any(), any()))
                .thenThrow(StorageNotConnectedException.tokenRejected(
                        HttpClientErrorException.create(HttpStatus.UNAUTHORIZED, "Unauthorized", null, null, null)));

        assertThatThrownBy(() -> saveAll(pie())).isInstanceOf(StorageNotConnectedException.class);
        verify(save).release();
        verify(save, never()).spend();
    }

    @Test
    void aTimedOutWriteKeepsTheReservation() {
        when(provider.uploadRecipeYaml(anyString(), anyString(), anyString(), anyString(), any(), any()))
                .thenThrow(new ResourceAccessException("read timed out"));

        assertThatThrownBy(() -> saveAll(pie())).isInstanceOf(ResourceAccessException.class);
        verify(save, never()).release();
        verify(save, never()).spend();
    }

    @Test
    void aServerErrorOnWriteKeepsTheReservation() {
        when(provider.uploadRecipeYaml(anyString(), anyString(), anyString(), anyString(), any(), any()))
                .thenThrow(HttpServerErrorException.create(HttpStatus.BAD_GATEWAY, "Bad Gateway", null, null, null));

        assertThatThrownBy(() -> saveAll(pie())).isInstanceOf(HttpServerErrorException.class);
        verify(save, never()).release();
    }

    @Test
    void aPartialWriteKeepsTheReservationEvenOnARejection() {
        when(provider.uploadRecipeYaml(anyString(), anyString(), eq("tart--new.yaml"), anyString(), any(), any()))
                .thenThrow(HttpClientErrorException.create(HttpStatus.FORBIDDEN, "Forbidden", null, null, null));

        assertThatThrownBy(() -> saveAll(pie(), recipe("Tart", "Chill")))
                .isInstanceOf(HttpClientErrorException.class);
        verify(save, never()).release();
        verify(save, never()).spend();
    }

    @Test
    void noRecipesReleases() {
        assertThat(saveAll()).isEmpty();
        verify(save).release();
        verifyNoInteractions(provider);
    }

    @Test
    void aSerializationFailureBeforeWritingReleases() throws Exception {
        RecipeValidationService failing = mock(RecipeValidationService.class);
        when(failing.toYaml(any())).thenThrow(new net.shamansoft.recipe.parser.RecipeSerializeException("boom", null));
        saver = new RecipePageSaver(parser, failing, URLS, Clock.fixed(NOW, ZoneOffset.UTC));

        assertThatThrownBy(() -> saveAll(pie())).hasMessageContaining("Failed to convert recipe to YAML");
        verify(save).release();
        verify(provider, never()).uploadRecipeYaml(any(), any(), any(), any(), any(), any());
    }

    @Test
    void definitiveMeansA4xxOtherThanTimeoutOrRateLimit() {
        assertThat(RecipePageSaver.definitive(
                HttpClientErrorException.create(HttpStatus.NOT_FOUND, "x", null, null, null))).isTrue();
        assertThat(RecipePageSaver.definitive(
                HttpClientErrorException.create(HttpStatus.TOO_MANY_REQUESTS, "x", null, null, null))).isFalse();
        assertThat(RecipePageSaver.definitive(
                HttpClientErrorException.create(HttpStatus.REQUEST_TIMEOUT, "x", null, null, null))).isFalse();
        assertThat(RecipePageSaver.definitive(new IllegalStateException("x"))).isFalse();
    }

    // ---- a matched file is a previous save only if modified in storage before the reservation ---------

    private StorageProvider.SourceFile fileModifiedAt(String id, Instant modifiedAt) {
        return new StorageProvider.SourceFile(id, id + ".yaml", 1, "url-" + id, modifiedAt);
    }

    @Test
    void aFileWrittenDuringThisReservationIsChargedNotReleased() throws Exception {
        // Another request's write landed after this reservation was authorized: identical, recent, but not
        // a previous save.
        when(save.authorizedAt()).thenReturn(NOW.minusSeconds(30));
        pageHas(fileModifiedAt("f1", NOW.minusSeconds(10)));
        when(provider.getFileContent(TOKEN, "f1")).thenReturn(storedUnchanged(pie(), NOW.minusSeconds(86_400)));

        saveAll(pie());

        verify(save).spend();
        verify(save, never()).release();
        writtenInPlace("f1");
    }

    @Test
    void aTakeoverFindingTheStaleHoldersLandedWriteIsCharged() throws Exception {
        // The reservation was authorized 20 minutes ago; its first holder's ambiguous upload landed 18
        // minutes ago, and this takeover keeps the original authorizedAt.
        when(save.authorizedAt()).thenReturn(NOW.minusSeconds(1200));
        pageHas(fileModifiedAt("f1", NOW.minusSeconds(1080)));
        when(provider.getFileContent(TOKEN, "f1")).thenReturn(storedUnchanged(pie(), NOW.minusSeconds(1080)));

        saveAll(pie());

        verify(save).spend();
        verify(save, never()).release();
    }

    @Test
    void aFileModifiedExactlyAtAuthorizationIsCharged() throws Exception {
        when(save.authorizedAt()).thenReturn(NOW.minusSeconds(30));
        pageHas(fileModifiedAt("f1", NOW.minusSeconds(30)));
        when(provider.getFileContent(TOKEN, "f1")).thenReturn(storedUnchanged(pie(), NOW.minusSeconds(86_400)));

        saveAll(pie());

        verify(save).spend();
    }

    @Test
    void aFileFromBeforeTheReservationIsAPreviousSaveEvenWithAnOldCacheExtractionTime() throws Exception {
        // A cache hit carries an older extracted_at; what decides "previous save" is the storage time.
        when(save.authorizedAt()).thenReturn(NOW.minusSeconds(30));
        pageHas(fileModifiedAt("f1", NOW.minusSeconds(60)));
        when(provider.getFileContent(TOKEN, "f1")).thenReturn(storedUnchanged(pie(), NOW.minusSeconds(86_400 * 60)));

        saveAll(pie());

        verify(save).release();
        verify(save, never()).spend();
    }

    @Test
    void anUnknownModificationTimeIsCharged() throws Exception {
        pageHas(fileModifiedAt("f1", null));
        when(provider.getFileContent(TOKEN, "f1")).thenReturn(storedUnchanged(pie(), NOW.minusSeconds(60)));

        saveAll(pie());

        verify(save).spend();
    }

    @Test
    void twoOutputsWithOneTitleCannotBothClaimTheTitleOnlyFile() throws Exception {
        var titleOnly = new StorageProvider.SourceFile("id:old", "pie.yaml", 0, "url-old", MODIFIED);
        when(lookup.titleOnly("Pie")).thenReturn(Optional.of(titleOnly));
        when(provider.getFileContent(TOKEN, "id:old")).thenReturn(stored(recipe("Pie", "Old step"), null, null));

        saveAll(pie(), pie());

        ArgumentCaptor<String> yaml = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<StorageProvider.SourceTag> tag = ArgumentCaptor.forClass(StorageProvider.SourceTag.class);
        verify(provider, times(2)).uploadRecipeYaml(eq(TOKEN), eq(FOLDER), anyString(), yaml.capture(), tag.capture(), any());
        assertThat(tag.getAllValues()).extracting(StorageProvider.SourceTag::output).containsExactly(1, 2);
        assertThat(parser.parse(yaml.getAllValues().get(0)).userTags()).containsExactly("weeknight");
        assertThat(parser.parse(yaml.getAllValues().get(1)).userTags()).isEmpty();
        verify(provider, times(1)).getFileContent(TOKEN, "id:old");
        verify(provider, times(1)).deleteTitleOnlyRecipeFile(TOKEN, titleOnly);
        verify(save).spend();
    }

    // ---- 5 s margin between storage modification time and authorizedAt --------------------------------

    private void unchangedFileModifiedAt(Instant authorizedAt, Instant modifiedAt) throws Exception {
        when(save.authorizedAt()).thenReturn(authorizedAt);
        pageHas(fileModifiedAt("f1", modifiedAt));
        when(provider.getFileContent(TOKEN, "f1")).thenReturn(storedUnchanged(pie(), NOW.minusSeconds(86_400)));
    }

    @Test
    void aFileModifiedExactlyFiveSecondsBeforeAuthorizationIsCharged() throws Exception {
        Instant authorizedAt = NOW.minusSeconds(60);
        unchangedFileModifiedAt(authorizedAt, authorizedAt.minusSeconds(5));

        saveAll(pie());

        verify(save).spend();
        verify(save, never()).release();
    }

    @Test
    void aFileModifiedMoreThanFiveSecondsBeforeAuthorizationIsAPreviousSave() throws Exception {
        Instant authorizedAt = NOW.minusSeconds(60);
        unchangedFileModifiedAt(authorizedAt, authorizedAt.minusMillis(5001));

        saveAll(pie());

        verify(save).release();
        verify(save, never()).spend();
    }

    @Test
    void aDropboxTimeTruncatedToTheReservationsSecondIsCharged() throws Exception {
        // Authorized at .300; the upload landed at .900 but Dropbox reports whole seconds (12:00:00).
        Instant authorizedAt = Instant.parse("2026-12-15T11:59:00.300Z");
        unchangedFileModifiedAt(authorizedAt, Instant.parse("2026-12-15T11:59:00Z"));

        saveAll(pie());

        verify(save).spend();
        verify(save, never()).release();
    }
}
