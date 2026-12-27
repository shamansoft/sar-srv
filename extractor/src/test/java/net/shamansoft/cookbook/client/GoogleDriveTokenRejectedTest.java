package net.shamansoft.cookbook.client;

import net.shamansoft.cookbook.config.RestClientConfig;
import net.shamansoft.cookbook.exception.StorageNotConnectedException;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.web.client.HttpClientErrorException;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Google answers 401 when the user removed the app's access: the user must reconnect, it is not a server error. */
class GoogleDriveTokenRejectedTest {

    /** Uses the real client beans: they hold the 401 handling. */
    private static GoogleDrive driveAnswering(HttpStatus status) {
        ClientHttpRequestFactory factory = (uri, method) -> {
            MockClientHttpRequest request = new MockClientHttpRequest(method, uri);
            request.setResponse(new MockClientHttpResponse(
                    "{\"error\":{\"message\":\"Invalid Credentials\"}}".getBytes(StandardCharsets.UTF_8), status));
            return request;
        };
        RestClientConfig config = new RestClientConfig();
        return new GoogleDrive(config.driveRestClient("https://drive.test", factory),
                config.uploadRestClient("https://upload.test", factory));
    }

    @Test
    void everyCallAsksToReconnectAndKeepsTheHttpError() {
        GoogleDrive drive = driveAnswering(HttpStatus.UNAUTHORIZED);
        List<ThrowingCallable> calls = List.of(
                () -> drive.listFiles("token", "folder", 20, null),
                () -> drive.findFilesByPageKey("token", "folder", "0123456789abcdef".repeat(4)),
                () -> drive.getFile("pie.yaml", "folder", "token"),
                () -> drive.getFolder("recipes", "token"),
                () -> drive.getFileMetadata("token", "f1"),
                () -> drive.downloadFileAsString("token", "f1"),
                () -> drive.downloadFileAsBytes("token", "f1"),
                () -> drive.createFolder("recipes", "token"),
                () -> drive.createFile("pie.yaml", "folder", "name: Pie", Map.of(), "token"),
                () -> drive.updateFile(new GoogleDrive.Item("f1", "pie.yaml"), "name: Pie", Map.of(), "token"),
                () -> drive.updateFileContent("f1", "name: Pie", "token"));

        assertThat(calls).allSatisfy(call -> assertThatThrownBy(call)
                .isInstanceOf(StorageNotConnectedException.class)
                .hasMessageContaining("reconnect storage")
                .hasCauseInstanceOf(HttpClientErrorException.Unauthorized.class));
    }

    @Test
    void otherErrorsAreUnchanged() {
        assertThatThrownBy(() -> driveAnswering(HttpStatus.FORBIDDEN).listFiles("token", "folder", 20, null))
                .isInstanceOf(HttpClientErrorException.Forbidden.class);
        assertThatThrownBy(() -> driveAnswering(HttpStatus.NOT_FOUND).downloadFileAsString("token", "f1"))
                .isInstanceOf(HttpClientErrorException.NotFound.class);
        assertThatThrownBy(() -> driveAnswering(HttpStatus.FORBIDDEN).updateFileContent("f1", "x", "token"))
                .isInstanceOf(ClientException.class);
    }
}
