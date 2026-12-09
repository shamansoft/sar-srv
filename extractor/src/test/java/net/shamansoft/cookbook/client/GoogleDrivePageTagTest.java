package net.shamansoft.cookbook.client;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/** Page tagging and lookup against a mocked Drive HTTP API. */
class GoogleDrivePageTagTest {
    private static final String KEY = "0123456789abcdef".repeat(4);
    private static final String DRIVE = "https://drive.test";
    private static final String UPLOAD = "https://upload.test";

    private MockRestServiceServer drive;
    private MockRestServiceServer upload;
    private GoogleDrive client;

    @BeforeEach
    void setUp() {
        RestClient.Builder driveBuilder = RestClient.builder().baseUrl(DRIVE);
        RestClient.Builder uploadBuilder = RestClient.builder().baseUrl(UPLOAD);
        drive = MockRestServiceServer.bindTo(driveBuilder).build();
        upload = MockRestServiceServer.bindTo(uploadBuilder).build();
        client = new GoogleDrive(driveBuilder.build(), uploadBuilder.build());
    }

    @Test
    void createFileSetsAppProperties() {
        drive.expect(requestTo(DRIVE + "/files?fields=id"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.name").value("pie.yaml"))
                .andExpect(jsonPath("$.appProperties.sarPageKey").value(KEY))
                .andExpect(jsonPath("$.appProperties.sarOutput").value("2"))
                .andRespond(withSuccess("{\"id\":\"f1\"}", MediaType.APPLICATION_JSON));
        upload.expect(requestTo(UPLOAD + "/files/f1?uploadType=media&fields=id"))
                .andExpect(method(HttpMethod.PATCH))
                .andRespond(withSuccess("{\"id\":\"f1\"}", MediaType.APPLICATION_JSON));

        var file = client.createFile("pie.yaml", "folder1", "yaml",
                Map.of("sarPageKey", KEY, "sarOutput", "2"), "token");

        assertThat(file.id()).isEqualTo("f1");
        drive.verify();
        upload.verify();
    }

    @Test
    void createFileWithoutAppPropertiesSendsNone() {
        drive.expect(requestTo(DRIVE + "/files?fields=id"))
                .andExpect(jsonPath("$.appProperties").doesNotExist())
                .andRespond(withSuccess("{\"id\":\"f1\"}", MediaType.APPLICATION_JSON));
        upload.expect(requestTo(UPLOAD + "/files/f1?uploadType=media&fields=id"))
                .andRespond(withSuccess("{\"id\":\"f1\"}", MediaType.APPLICATION_JSON));

        client.createFile("pie.yaml", "folder1", "yaml", Map.of(), "token");
        drive.verify();
    }

    @Test
    void updateFileMergesAppProperties() {
        drive.expect(requestTo(DRIVE + "/files/f1"))
                .andExpect(method(HttpMethod.PATCH))
                .andExpect(jsonPath("$.name").value("pie.yaml"))
                .andExpect(jsonPath("$.appProperties.sarPageKey").value(KEY))
                .andRespond(withSuccess("{\"id\":\"f1\"}", MediaType.APPLICATION_JSON));
        upload.expect(requestTo(UPLOAD + "/files/f1?uploadType=media&fields=id"))
                .andRespond(withSuccess("{\"id\":\"f1\"}", MediaType.APPLICATION_JSON));

        client.updateFile(new GoogleDrive.Item("f1", "pie.yaml"), "yaml", Map.of("sarPageKey", KEY), "token");
        drive.verify();
        upload.verify();
    }

    @Test
    void findsFilesByPageKeyAcrossResultPages() {
        String query = "appProperties has { key='sarPageKey' and value='" + KEY + "' }"
                + " and 'folder1' in parents and trashed=false";
        drive.expect(request -> {
                    String q = URLDecoder.decode(request.getURI().getRawQuery(), StandardCharsets.UTF_8);
                    assertThat(request.getURI().getPath()).isEqualTo("/files");
                    assertThat(q).contains("q=" + query).doesNotContain("pageToken");
                })
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("""
                        {"files":[{"id":"f1","name":"pie.yaml","appProperties":{"sarPageKey":"%s","sarOutput":"1"}}],
                         "nextPageToken":"p2"}""".formatted(KEY), MediaType.APPLICATION_JSON));
        drive.expect(request -> assertThat(URLDecoder.decode(request.getURI().getRawQuery(), StandardCharsets.UTF_8))
                        .contains("q=" + query).contains("pageToken=p2"))
                .andRespond(withSuccess("""
                        {"files":[{"id":"f2","name":"tart.yaml","appProperties":{"sarPageKey":"%s","sarOutput":"2"}}]}
                        """.formatted(KEY), MediaType.APPLICATION_JSON));

        var files = client.findFilesByPageKey("token", "folder1", KEY);

        assertThat(files).extracting(GoogleDrive.TaggedFile::id).containsExactly("f1", "f2");
        assertThat(files.get(1).appProperties()).containsEntry("sarOutput", "2");
        drive.verify();
    }

    @Test
    void rejectsAPageKeyThatCouldAlterTheQuery() {
        assertThatThrownBy(() -> client.findFilesByPageKey("token", "folder1", "x' or name contains '"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
