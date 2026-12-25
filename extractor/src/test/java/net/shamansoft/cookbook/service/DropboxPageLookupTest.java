package net.shamansoft.cookbook.service;

import net.shamansoft.cookbook.client.DropboxClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/** Page-derived Dropbox names and lookup against a mocked Dropbox HTTP API. */
class DropboxPageLookupTest {
    private static final String KEY = "0123456789abcdef".repeat(4);

    private MockRestServiceServer server;
    private DropboxStorageProvider provider;
    private final Transliterator transliterator = mock(Transliterator.class);

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        provider = new DropboxStorageProvider(new DropboxClient(builder.build(), new ObjectMapper()), transliterator);
    }

    @Test
    void namesNewFilesWithTheShortPageKey() {
        when(transliterator.toAsciiKebab("Apple Pie")).thenReturn("apple-pie");

        assertThat(provider.generateFileName("Apple Pie", new StorageProvider.SourceTag(KEY, 1)))
                .isEqualTo("apple-pie--0123456789.yaml");
        assertThat(provider.generateFileName("Apple Pie", new StorageProvider.SourceTag(KEY, 3)))
                .isEqualTo("apple-pie--0123456789-3.yaml");
        assertThat(provider.generateFileName("Apple Pie")).isEqualTo("apple-pie.yaml");
    }

    @Test
    void findsAPagesFilesByNameSuffixAcrossListPages() {
        server.expect(requestTo("https://api.dropboxapi.com/2/files/list_folder"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.path").value("/Sub"))
                .andExpect(jsonPath("$.limit").value(2000))
                .andRespond(withSuccess("""
                        {"entries":[
                          {".tag":"file","id":"id:1","name":"apple-pie--0123456789.yaml","path_display":"/Sub/apple-pie--0123456789.yaml","server_modified":"2026-12-01T10:00:00Z"},
                          {".tag":"file","id":"id:2","name":"apple-pie.yaml","path_display":"/Sub/apple-pie.yaml"},
                          {".tag":"file","id":"id:3","name":"tart--9999999999.yaml","path_display":"/Sub/tart--9999999999.yaml"},
                          {".tag":"folder","id":"id:4","name":"x--0123456789.yaml","path_display":"/Sub/x--0123456789.yaml"}],
                         "cursor":"c1","has_more":true}""", MediaType.APPLICATION_JSON));
        server.expect(requestTo("https://api.dropboxapi.com/2/files/list_folder/continue"))
                .andExpect(jsonPath("$.cursor").value("c1"))
                .andRespond(withSuccess("""
                        {"entries":[
                          {".tag":"file","id":"id:5","name":"tart--0123456789-2.yaml","path_display":"/Sub/tart--0123456789-2.yaml"},
                          {".tag":"file","id":"id:6","name":"tart--0123456789-2.yaml.bak","path_display":"/Sub/tart--0123456789-2.yaml.bak"}],
                         "cursor":"c2","has_more":false}""", MediaType.APPLICATION_JSON));

        var lookup = provider.lookUpPage("token", "/Sub", KEY);

        assertThat(lookup.files()).containsExactly(
                new StorageProvider.SourceFile("id:1", "apple-pie--0123456789.yaml", 1, "https://www.dropbox.com/home",
                        java.time.Instant.parse("2026-12-01T10:00:00Z")),
                new StorageProvider.SourceFile("id:5", "tart--0123456789-2.yaml", 2, "https://www.dropbox.com/home", null));
        server.verify();
    }

    @Test
    void rejectsAMalformedPageKeyWithoutCallingDropbox() {
        for (String bad : new String[]{null, "0123", KEY.toUpperCase()}) {
            assertThatThrownBy(() -> provider.lookUpPage("token", "/Sub", bad))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        server.verify();
    }

    private StorageProvider.PageLookup listing(String... names) {
        String entries = java.util.Arrays.stream(names).map("""
                {".tag":"file","id":"id:%1$s","name":"%1$s","path_display":"/Sub/%1$s"}"""::formatted)
                .collect(java.util.stream.Collectors.joining(","));
        server.expect(requestTo("https://api.dropboxapi.com/2/files/list_folder"))
                .andRespond(withSuccess("{\"entries\":[" + entries + "],\"cursor\":\"c\",\"has_more\":false}",
                        MediaType.APPLICATION_JSON));
        return provider.lookUpPage("token", "/Sub", KEY);
    }

    @Test
    void newFilesAlwaysGetThePageSuffixWithoutALookup() {
        when(transliterator.toAsciiKebab("Apple Pie")).thenReturn("apple-pie");

        assertThat(provider.resolveFileName("token", "/Sub", "Apple Pie", new StorageProvider.SourceTag(KEY, 1)))
                .isEqualTo("apple-pie--0123456789.yaml");
        assertThat(provider.resolveFileName("token", "", "Apple Pie", new StorageProvider.SourceTag(KEY, 2)))
                .isEqualTo("apple-pie--0123456789-2.yaml");
        server.verify();
    }

    @Test
    void oneListingAnswersForTitleOnlyAndSameNamedFiles() {
        when(transliterator.toAsciiKebab("Apple Pie")).thenReturn("apple-pie");
        when(transliterator.toAsciiKebab("Tart")).thenReturn("tart");
        var lookup = listing("Apple-Pie.yaml", "tart--9999999999.yaml");

        assertThat(lookup.titleOnly("Apple Pie")).contains(new StorageProvider.SourceFile(
                "id:Apple-Pie.yaml", "Apple-Pie.yaml", 0, "https://www.dropbox.com/home", null));
        assertThat(lookup.titleOnly("Tart")).isEmpty();
        assertThat(lookup.named("tart--9999999999.yaml")).map(StorageProvider.SourceFile::name)
                .contains("tart--9999999999.yaml");
        assertThat(lookup.named("tart--0123456789.yaml")).isEmpty();
        assertThat(lookup.files()).isEmpty();
        server.verify(); // a second request would have failed
    }

    @Test
    void aFailedListingFailsInsteadOfGuessing() {
        server.expect(requestTo("https://api.dropboxapi.com/2/files/list_folder")).andRespond(withServerError());

        assertThatThrownBy(() -> provider.lookUpPage("token", "/Sub", KEY)).isInstanceOf(RuntimeException.class);
        server.verify();
    }

    @Test
    void overwritesAListedFileAtItsPathWithoutResolvingTheId() {
        server.expect(requestTo("https://content.dropboxapi.com/2/files/upload"))
                .andExpect(org.springframework.test.web.client.match.MockRestRequestMatchers.header("Dropbox-API-Arg",
                        org.hamcrest.Matchers.containsString("\"/Sub/pie--0123456789.yaml\"")))
                .andRespond(withSuccess("""
                        {"id":"id:1","name":"pie--0123456789.yaml","path_display":"/Sub/pie--0123456789.yaml"}""",
                        MediaType.APPLICATION_JSON));

        provider.overwriteRecipeFile("token", "/Sub",
                new StorageProvider.SourceFile("id:1", "pie--0123456789.yaml", 1, "u", null), "yaml");
        server.verify();
    }

    @Test
    void savingANewRecipeTakesOneListingAndOneUpload() {
        when(transliterator.toAsciiKebab("Pie")).thenReturn("pie");
        server.expect(requestTo("https://api.dropboxapi.com/2/files/list_folder"))
                .andRespond(withSuccess("{\"entries\":[],\"cursor\":\"c\",\"has_more\":false}",
                        MediaType.APPLICATION_JSON));
        server.expect(requestTo("https://content.dropboxapi.com/2/files/upload"))
                .andRespond(withSuccess("""
                        {"id":"id:1","name":"pie--0123456789.yaml","path_display":"/Sub/pie--0123456789.yaml"}""",
                        MediaType.APPLICATION_JSON));
        var saver = new RecipePageSaver(new RecipeParser(), new RecipeValidationService(), new UrlKeyService(),
                java.time.Clock.systemUTC());
        var storage = net.shamansoft.cookbook.dto.StorageInfo.builder()
                .type(net.shamansoft.cookbook.dto.StorageType.DROPBOX).connected(true).accessToken("token")
                .connectedAt(java.time.Instant.now()).folderId("/Sub").build();
        var recipe = new net.shamansoft.recipe.model.Recipe(true, "1.0.0", "1.0.0",
                new net.shamansoft.recipe.model.RecipeMetadata("Pie", "https://example.com/pie", null, "en", null, null,
                        null, 4, null, null, null, null, null), null,
                java.util.List.of(new net.shamansoft.recipe.model.Ingredient("apples", "6", null, null, false, null, "main")),
                null, java.util.List.of(new net.shamansoft.recipe.model.Instruction(1, "Bake", null, null, null)),
                null, null, null);

        var results = saver.save(mock(net.shamansoft.cookbook.entitlement.PageSaveBilling.PageSave.class), provider,
                storage, KEY, "Fallback", java.util.List.of(recipe));

        assertThat(results).extracting(net.shamansoft.cookbook.dto.RecipeItemResult::driveFileId).containsExactly("id:1");
        server.verify(); // any other request would have failed
    }

    @Test
    void deletesATitleOnlyFileById() {
        server.expect(requestTo("https://api.dropboxapi.com/2/files/delete_v2"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.path").value("id:1"))
                .andRespond(withSuccess("{\"metadata\":{}}", MediaType.APPLICATION_JSON));

        provider.deleteTitleOnlyRecipeFile("token", new StorageProvider.SourceFile("id:1", "apple-pie.yaml", 0, "u", null));
        server.verify();
    }
}
