package net.shamansoft.cookbook.client;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.test.web.client.RequestMatcher;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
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

    private static final String MULTIPART = "?uploadType=multipart&fields=id";

    /** Asserts a multipart/related body with a JSON metadata part and a YAML content part. */
    private static RequestMatcher multipart(String... jsonFragments) {
        return request -> {
            MediaType type = request.getHeaders().getContentType();
            assertThat(type.isCompatibleWith(MediaType.parseMediaType("multipart/related"))).isTrue();
            String boundary = type.getParameter("boundary");
            String body = ((MockClientHttpRequest) request).getBodyAsString();
            assertThat(body).startsWith("--" + boundary + "\r\n").endsWith("--" + boundary + "--\r\n");
            String json = body.substring(body.indexOf("Content-Type: application/json"),
                    body.indexOf("Content-Type: application/x-yaml"));
            for (String fragment : jsonFragments) {
                assertThat(json).contains(fragment);
            }
            assertThat(body).contains("Content-Type: application/x-yaml; charset=UTF-8\r\n\r\nname: Pie\r\n");
        };
    }

    @Test
    void createFileSendsTagAndContentInOneRequest() {
        upload.expect(requestTo(UPLOAD + "/files" + MULTIPART))
                .andExpect(method(HttpMethod.POST))
                .andExpect(multipart("\"name\":\"pie.yaml\"", "\"parents\":[\"folder1\"]",
                        "\"mimeType\":\"application/x-yaml\"",
                        "\"sarPageKey\":\"" + KEY + "\"", "\"sarOutput\":\"2\""))
                .andRespond(withSuccess("{\"id\":\"f1\"}", MediaType.APPLICATION_JSON));

        var file = client.createFile("pie.yaml", "folder1", "name: Pie",
                Map.of("sarPageKey", KEY, "sarOutput", "2"), "token");

        assertThat(file.id()).isEqualTo("f1");
        upload.verify();
        drive.verify();
    }

    @Test
    void createFileWithoutAppPropertiesSendsNone() {
        upload.expect(requestTo(UPLOAD + "/files" + MULTIPART))
                .andExpect(request -> assertThat(((MockClientHttpRequest) request).getBodyAsString())
                        .doesNotContain("appProperties"))
                .andRespond(withSuccess("{\"id\":\"f1\"}", MediaType.APPLICATION_JSON));

        client.createFile("pie.yaml", "folder1", "name: Pie", Map.of(), "token");
        upload.verify();
    }

    @Test
    void updateFileSendsTagAndContentInOneRequest() {
        upload.expect(requestTo(UPLOAD + "/files/f1" + MULTIPART))
                .andExpect(method(HttpMethod.PATCH))
                .andExpect(multipart("\"name\":\"pie.yaml\"", "\"sarPageKey\":\"" + KEY + "\""))
                .andRespond(withSuccess("{\"id\":\"f1\"}", MediaType.APPLICATION_JSON));

        client.updateFile(new GoogleDrive.Item("f1", "pie.yaml"), "name: Pie", Map.of("sarPageKey", KEY), "token");
        upload.verify();
        drive.verify();
    }

    @Test
    void failedCreateMakesNoOtherRequest() {
        upload.expect(requestTo(UPLOAD + "/files" + MULTIPART)).andRespond(withServerError());

        assertThatThrownBy(() -> client.createFile("pie.yaml", "folder1", "name: Pie", Map.of("sarPageKey", KEY), "token"))
                .isInstanceOf(ClientException.class)
                .hasMessage("Failed to create file");
        upload.verify();
        drive.verify();
    }

    @Test
    void failedUpdateMakesNoOtherRequest() {
        upload.expect(requestTo(UPLOAD + "/files/f1" + MULTIPART)).andRespond(withStatus(HttpStatus.UNAUTHORIZED));

        assertThatThrownBy(() -> client.updateFile(new GoogleDrive.Item("f1", "pie.yaml"), "name: Pie",
                Map.of("sarPageKey", KEY), "token"))
                .isInstanceOf(ClientException.class)
                .hasMessage("Failed to update file");
        upload.verify();
        drive.verify();
    }

    @Test
    void responseWithoutIdFails() {
        upload.expect(requestTo(UPLOAD + "/files" + MULTIPART))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));
        upload.expect(requestTo(UPLOAD + "/files/f1" + MULTIPART))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> client.createFile("pie.yaml", "folder1", "name: Pie", Map.of(), "token"))
                .hasMessage("Failed to create Drive file");
        assertThatThrownBy(() -> client.updateFile(new GoogleDrive.Item("f1", "pie.yaml"), "name: Pie", Map.of(), "token"))
                .hasMessage("Failed to update Drive file");
    }

    @Test
    void findsFilesByPageKeyAcrossResultPages() {
        String query = "appProperties has { key='sarPageKey' and value='" + KEY + "' }"
                + " and 'folder1' in parents and trashed=false";
        drive.expect(request -> {
                    String q = URLDecoder.decode(request.getURI().getRawQuery(), StandardCharsets.UTF_8);
                    assertThat(request.getURI().getPath()).isEqualTo("/files");
                    assertThat(q).contains("q=" + query).doesNotContain("pageToken");
                    assertThat(q).contains("fields=files(id,name,appProperties,modifiedTime),nextPageToken");
                })
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("""
                        {"files":[{"id":"f1","name":"pie.yaml","modifiedTime":"2026-12-01T10:00:00.000Z","appProperties":{"sarPageKey":"%s","sarOutput":"1"}}],
                         "nextPageToken":"p2"}""".formatted(KEY), MediaType.APPLICATION_JSON));
        drive.expect(request -> assertThat(URLDecoder.decode(request.getURI().getRawQuery(), StandardCharsets.UTF_8))
                        .contains("q=" + query).contains("pageToken=p2"))
                .andRespond(withSuccess("""
                        {"files":[{"id":"f2","name":"tart.yaml","appProperties":{"sarPageKey":"%s","sarOutput":"2"}}]}
                        """.formatted(KEY), MediaType.APPLICATION_JSON));

        var files = client.findFilesByPageKey("token", "folder1", KEY);

        assertThat(files).extracting(GoogleDrive.TaggedFile::id).containsExactly("f1", "f2");
        assertThat(files.get(1).appProperties()).containsEntry("sarOutput", "2");
        assertThat(files.get(0).modifiedTime()).isEqualTo("2026-12-01T10:00:00.000Z");
        drive.verify();
    }

    @Test
    void rejectsAPageKeyThatCouldAlterTheQuery() {
        assertThatThrownBy(() -> client.findFilesByPageKey("token", "folder1", "x' or name contains '"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
