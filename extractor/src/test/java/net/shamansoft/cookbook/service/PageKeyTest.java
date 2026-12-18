package net.shamansoft.cookbook.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PageKeyTest {
    private final ContentHashService urls = new ContentHashService();

    @Test
    void urlKeyIgnoresTrackingParametersFragmentAndHostCase() {
        String key = PageKey.forUrl(urls, "https://example.com/pie?id=7");

        assertThat(key).matches("[0-9a-f]{64}");
        assertThat(PageKey.forUrl(urls, "https://EXAMPLE.com/pie?id=7&utm_source=x#steps")).isEqualTo(key);
        assertThat(PageKey.forUrl(urls, "https://example.com/pie?id=8")).isNotEqualTo(key);
    }

    @Test
    void urlKeyDiffersFromTheExtractionCacheKey() {
        String url = "https://example.com/pie";
        assertThat(PageKey.forUrl(urls, url)).isNotEqualTo(urls.generateContentHash(url));
    }

    @Test
    void contentKeyHashesTheSubmittedInput() {
        String key = PageKey.forContent("2 eggs, whisk");

        assertThat(key).matches("[0-9a-f]{64}").isEqualTo(PageKey.forContent("2 eggs, whisk"));
        assertThat(PageKey.forContent("3 eggs, whisk")).isNotEqualTo(key);
        assertThat(PageKey.forContent("https://example.com/pie")).isNotEqualTo(PageKey.forUrl(urls, "https://example.com/pie"));
    }

    @Test
    void shortFormIsTheFirstTenHexCharacters() {
        String key = PageKey.forContent("x");
        assertThat(PageKey.shortForm(key)).hasSize(10).isEqualTo(key.substring(0, 10));
    }

    @Test
    void rejectsMissingOrInvalidInput() {
        assertThatThrownBy(() -> PageKey.forUrl(urls, " ")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PageKey.forUrl(urls, "http://bad host/")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PageKey.forContent(null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void requireValidAcceptsOnlyLowercaseSha256Hex() {
        String key = PageKey.forContent("x");
        assertThat(PageKey.requireValid(key)).isSameAs(key);
        for (String bad : new String[]{null, "", "abc", key.toUpperCase(), key + "0", key.substring(1) + "g"}) {
            assertThatThrownBy(() -> PageKey.requireValid(bad))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("A page key (SHA-256 hex) is required");
        }
        assertThatThrownBy(() -> new StorageProvider.SourceTag("abc", 1)).isInstanceOf(IllegalArgumentException.class);
    }
}
