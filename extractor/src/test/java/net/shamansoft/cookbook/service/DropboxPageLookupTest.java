package net.shamansoft.cookbook.service;

import net.shamansoft.cookbook.client.DropboxClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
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
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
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

        var files = provider.findRecipeFilesByPage("token", "/Sub", KEY);

        assertThat(files).containsExactly(
                new StorageProvider.SourceFile("id:1", "apple-pie--0123456789.yaml", 1, "https://www.dropbox.com/home",
                        java.time.Instant.parse("2026-12-01T10:00:00Z")),
                new StorageProvider.SourceFile("id:5", "tart--0123456789-2.yaml", 2, "https://www.dropbox.com/home", null));
        server.verify();
    }

    @Test
    void rejectsAMalformedPageKeyWithoutCallingDropbox() {
        for (String bad : new String[]{null, "0123", KEY.toUpperCase()}) {
            assertThatThrownBy(() -> provider.findRecipeFilesByPage("token", "/Sub", bad))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        server.verify();
    }

    private static final String METADATA = "https://api.dropboxapi.com/2/files/get_metadata";

    private void expectMetadata(String path, boolean found) {
        var expectation = server.expect(requestTo(METADATA)).andExpect(jsonPath("$.path").value(path));
        if (found) {
            expectation.andRespond(withSuccess("""
                    {".tag":"file","id":"id:1","name":"x","path_display":"%s"}""".formatted(path),
                    MediaType.APPLICATION_JSON));
        } else {
            expectation.andRespond(withStatus(HttpStatus.CONFLICT).contentType(MediaType.APPLICATION_JSON)
                    .body("{\"error_summary\": \"path/not_found/..\"}"));
        }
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
    void findsATitleOnlyFile() {
        when(transliterator.toAsciiKebab("Apple Pie")).thenReturn("apple-pie");
        expectMetadata("/Sub/apple-pie.yaml", true);

        assertThat(provider.findTitleOnlyRecipeFile("token", "/Sub", "Apple Pie"))
                .contains(new StorageProvider.SourceFile("id:1", "x", 0, "https://www.dropbox.com/home", null));
        server.verify();
    }

    @Test
    void aMissingTitleOnlyFileIsEmpty() {
        when(transliterator.toAsciiKebab("Apple Pie")).thenReturn("apple-pie");
        expectMetadata("/apple-pie.yaml", false);

        assertThat(provider.findTitleOnlyRecipeFile("token", "", "Apple Pie")).isEmpty();
        server.verify();
    }

    @Test
    void aFailedTitleOnlyLookupFailsInsteadOfGuessing() {
        when(transliterator.toAsciiKebab("Apple Pie")).thenReturn("apple-pie");
        server.expect(requestTo(METADATA)).andRespond(withServerError());

        assertThatThrownBy(() -> provider.findTitleOnlyRecipeFile("token", "/Sub", "Apple Pie"))
                .isInstanceOf(RuntimeException.class);
        server.verify();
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
