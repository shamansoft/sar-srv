package net.shamansoft.cookbook.controller;

import net.shamansoft.cookbook.service.RecipeMediaProxyService;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MediaControllerTest {

    private final RecipeMediaProxyService mediaProxyService = mock(RecipeMediaProxyService.class);
    private final MediaController controller = new MediaController(mediaProxyService);

    @Test
    void userMediaIsCachedByTheClientOnly() {
        byte[] image = {1, 2, 3};
        when(mediaProxyService.getMediaFile("user-1", "file-1"))
                .thenReturn(new RecipeMediaProxyService.MediaContent(image, "image/png"));

        ResponseEntity<byte[]> response = controller.getMedia("user-1", "file-1");

        assertThat(response.getBody()).isEqualTo(image);
        assertThat(response.getHeaders().getContentType()).isEqualTo(MediaType.IMAGE_PNG);
        assertThat(response.getHeaders().getCacheControl())
                .contains("private", "max-age=2592000")
                .doesNotContain("public");
    }
}
