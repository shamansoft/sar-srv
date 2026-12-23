package net.shamansoft.cookbook.service;

import org.junit.jupiter.params.provider.CsvSource;
import net.shamansoft.cookbook.exception.InvalidUrlException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URISyntaxException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class UrlKeyServiceTest {

    private UrlKeyService urlKeyService;

    @BeforeEach
    void setUp() {
        urlKeyService = new UrlKeyService();
    }

    @Test
    @DisplayName("Should generate consistent hashes for identical URLs")
    void shouldGenerateConsistentHashesForIdenticalUrls() {
        String url = "https://example.com/recipe";
        String hash1 = urlKeyService.generateUrlKey(url);
        String hash2 = urlKeyService.generateUrlKey(url);

        assertThat(hash1).isEqualTo(hash2);
        assertThat(hash1).hasSize(64); // SHA-256 produces 64 character hex string
    }

    @Test
    @DisplayName("Should generate different hashes for different URLs")
    void shouldGenerateDifferentHashesForDifferentUrls() {
        String url1 = "https://example.com/recipe1";
        String url2 = "https://example.com/recipe2";

        String hash1 = urlKeyService.generateUrlKey(url1);
        String hash2 = urlKeyService.generateUrlKey(url2);

        assertThat(hash1).isNotEqualTo(hash2);
    }

    @Test
    @DisplayName("Should normalize URLs by removing tracking parameters")
    void shouldNormalizeUrlsByRemovingTrackingParameters() throws URISyntaxException {
        String originalUrl = "https://example.com/recipe?utm_source=google&utm_medium=cpc&keep=this";
        String expected = "https://example.com/recipe?keep=this";

        String normalized = urlKeyService.normalizeUrl(originalUrl);

        assertThat(normalized).isEqualTo(expected);
    }

    @Test
    @DisplayName("Should generate identical hashes for URLs with and without tracking parameters")
    void shouldGenerateIdenticalHashesForUrlsWithAndWithoutTrackingParameters() {
        String cleanUrl = "https://example.com/recipe?category=dessert";
        String urlWithTracking = "https://example.com/recipe?category=dessert&utm_source=google&fbclid=123";

        String hash1 = urlKeyService.generateUrlKey(cleanUrl);
        String hash2 = urlKeyService.generateUrlKey(urlWithTracking);

        assertThat(hash1).isEqualTo(hash2);
    }

    @Test
    @DisplayName("Should remove all supported tracking parameters")
    void shouldRemoveAllSupportedTrackingParameters() throws URISyntaxException {
        String urlWithAllTracking = "https://example.com/recipe?utm_source=google&utm_medium=cpc&utm_campaign=test&utm_term=keyword&utm_content=content&fbclid=123&gclid=456&dclid=789&msclkid=abc&twclid=def&ref=twitter&source=facebook&keep=this";
        String expected = "https://example.com/recipe?keep=this";

        String normalized = urlKeyService.normalizeUrl(urlWithAllTracking);

        assertThat(normalized).isEqualTo(expected);
    }

    @Test
    @DisplayName("Should handle URLs without query parameters")
    void shouldHandleUrlsWithoutQueryParameters() throws URISyntaxException {
        String url = "https://example.com/recipe";
        String normalized = urlKeyService.normalizeUrl(url);

        assertThat(normalized).isEqualTo(url);
    }

    @Test
    @DisplayName("Should handle URLs with only tracking parameters")
    void shouldHandleUrlsWithOnlyTrackingParameters() throws URISyntaxException {
        String urlWithOnlyTracking = "https://example.com/recipe?utm_source=google&fbclid=123";
        String expected = "https://example.com/recipe";

        String normalized = urlKeyService.normalizeUrl(urlWithOnlyTracking);

        assertThat(normalized).isEqualTo(expected);
    }

    @Test
    @DisplayName("Should normalize domain and scheme to lowercase")
    void shouldNormalizeDomainAndSchemeToLowercase() throws URISyntaxException {
        String url = "HTTPS://EXAMPLE.COM/Recipe";
        String normalized = urlKeyService.normalizeUrl(url);

        assertThat(normalized.startsWith("https://example.com")).isTrue();
    }

    @Test
    @DisplayName("Should remove fragment from URL")
    void shouldRemoveFragmentFromUrl() throws URISyntaxException {
        String url = "https://example.com/recipe#section1";
        String expected = "https://example.com/recipe";

        String normalized = urlKeyService.normalizeUrl(url);

        assertThat(normalized).isEqualTo(expected);
    }

    @Test
    @DisplayName("Should handle malformed URLs gracefully")
    void shouldHandleMalformedUrlsGracefully() {
        assertThatThrownBy(() -> {
            urlKeyService.generateUrlKey("ht tp://invalid url with spaces");
        }).isInstanceOf(RuntimeException.class);
    }

    @Test
    @DisplayName("Should throw exception for null URL")
    void shouldThrowExceptionForNullUrl() {
        assertThatThrownBy(() -> {
            urlKeyService.generateUrlKey(null);
        }).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("Should throw exception for empty URL")
    void shouldThrowExceptionForEmptyUrl() {
        assertThatThrownBy(() -> {
            urlKeyService.generateUrlKey("");
        }).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("Should throw exception for whitespace-only URL")
    void shouldThrowExceptionForWhitespaceOnlyUrl() {
        assertThatThrownBy(() -> {
            urlKeyService.generateUrlKey("   ");
        }).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("Should preserve non-tracking query parameters")
    void shouldPreserveNonTrackingQueryParameters() throws URISyntaxException {
        String url = "https://example.com/recipe?category=dessert&difficulty=easy&utm_source=google";
        String normalized = urlKeyService.normalizeUrl(url);

        assertThat(normalized.contains("category=dessert")).isTrue();
        assertThat(normalized.contains("difficulty=easy")).isTrue();
        assertThat(normalized.contains("utm_source=google")).isFalse();
    }

    @Test
    @DisplayName("Should handle URLs with port numbers")
    void shouldHandleUrlsWithPortNumbers() throws URISyntaxException {
        String url = "https://example.com:8080/recipe";
        String normalized = urlKeyService.normalizeUrl(url);

        assertThat(normalized).isEqualTo("https://example.com:8080/recipe");
    }

    @Test
    @DisplayName("Should handle URLs with paths containing special characters")
    void shouldHandleUrlsWithPathsContainingSpecialCharacters() throws URISyntaxException {
        String url = "https://example.com/recipe/chocolate-chip-cookies";
        String normalized = urlKeyService.normalizeUrl(url);

        assertThat(normalized).isEqualTo(url);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "https://example.com/recipe1",
            "https://example.com/recipe2",
            "https://different-site.com/recipe",
            "https://example.com/recipe?param=value",
            "https://example.com/recipe/subpath"
    })
    @DisplayName("Should generate unique hashes for different URLs")
    void shouldGenerateUniqueHashesForDifferentUrls(String url) {
        String baseUrl = "https://example.com/recipe";
        String baseHash = urlKeyService.generateUrlKey(baseUrl);
        String testHash = urlKeyService.generateUrlKey(url);

        if (!url.equals(baseUrl)) {
            assertThat(baseHash).isNotEqualTo(testHash);
        }
    }

    @Test
    @DisplayName("Should use cache for repeated URL requests")
    void shouldUseCacheForRepeatedUrlRequests() {
        String url = "https://example.com/recipe";

        assertThat(urlKeyService.getCacheSize()).isEqualTo(0);

        urlKeyService.generateUrlKey(url);
        assertThat(urlKeyService.getCacheSize()).isEqualTo(1);

        urlKeyService.generateUrlKey(url);
        assertThat(urlKeyService.getCacheSize()).isEqualTo(1);
    }

    @Test
    @DisplayName("Should clear cache when requested")
    void shouldClearCacheWhenRequested() {
        String url = "https://example.com/recipe";

        urlKeyService.generateUrlKey(url);
        assertThat(urlKeyService.getCacheSize()).isEqualTo(1);

        urlKeyService.clearCache();
        assertThat(urlKeyService.getCacheSize()).isEqualTo(0);
    }

    @Test
    @DisplayName("Should handle URLs with international domain names")
    void shouldHandleUrlsWithInternationalDomainNames() throws URISyntaxException {
        String url = "https://example.com/recipe/café";
        String normalized = urlKeyService.normalizeUrl(url);

        assertThat(normalized.startsWith("https://example.com")).isTrue();
    }

    @Test
    @DisplayName("Should be case-insensitive for tracking parameters")
    void shouldBeCaseInsensitiveForTrackingParameters() throws URISyntaxException {
        String url = "https://example.com/recipe?UTM_SOURCE=google&fbclid=123&keep=this";
        String normalized = urlKeyService.normalizeUrl(url);

        assertThat(normalized.contains("UTM_SOURCE")).isFalse();
        assertThat(normalized.contains("fbclid")).isFalse();
        assertThat(normalized.contains("keep=this")).isTrue();
    }

    /**
     * Normalized form and cache key of URLs that already worked, recorded before raw characters were accepted.
     * These keys identify cache entries, billing reservations and saved files, so they must never change.
     */
    @ParameterizedTest
    @CsvSource(delimiter = ' ', value = {
            "https://example.com/pie 850f0cce0bc27befb32129ea878a995d1608569c58c8fc1315603c2c6f8932af 0b95011676d7c4170f64b1044fc9454602e5520e795610b92c66002b719d4074",
            "https://example.com 100680ad546ce6a577f42f52df33b4cfdca756859e664b8d7de329b150d09ce9 c4bb785dd048e4237b91319f15581760378f12af13e0762be2ec9f584a373bf6",
            "HTTPS://EXAMPLE.com/Pie?id=7&utm_source=x#steps fa4cb0b11bf1a31fa1bac9353f797eb1e20ac7bccca25009ef8f41b29846bb41 61ede499e488b0113a69e700d3611146b63da6af7826a0a52e2962db317f21f5",
            "http://example.com:8080/pie/ bad8f5b0744092fde0bc8fc2e6e24b09d182d344912706002cd19c6db3bcda60 d0d519bf16a3cd7d5ba8ea77de25f86ee6c8d22e723d1b7415347b6159b19c3c",
            "https://example.com/r?tags=a%7Cb fae63b6a7ab766e674046cfc8611c9159e37105e7489e31a797045c8637a568e 272d293410c667da0d2512746cd3c8c74d8dd2226f2914c588fa9316197425d6",
            "https://example.com/r?a[]=1&a[]=2 a87f243afb5d214caeac1d37737390756cc6b43a3d5c1779ee9f71eefc10764b 68acfe2b0fa82d62ce6b72958131aac81710717d223bd412e1dd6f587b392fff",
            "https://example.com/r?off=50%25 6926603e3fba16625fda0bba77dc05e9c51da93714f5b83be1a0d42dd4fc05b3 0caa3e3f81a5a265262b0e7818b28ebc7223fcc6af5bbf82efbab1134cc4c607",
            "https://example.com/50%25-rye 2f4df9b6fe0d3660555de80c6624c1d6811aebb6d905a9948e068b36a07afdc9 4a4545b7f2081f655264a5e2b127cda46bde6a1fd90dae3df381d2ef67bb5204",
            "https://example.com/r?q=a%26b+c%20d&empty=&flag a9557f6fbe358aa31f0be3f6f575f80fc48ab898cfbb2e8c66965986794c8c45 ce49b710eb2b8443eacdf0a067852a6d1ee304b972b3f07833ac9dec8160ad6e",
            "https://example.com/caf%C3%A9 b65dae36fa32fd0db71ab2d58573376219f4afbe1717022ca5ec766b8b5fb9aa ab232e4915dfd5b130703d9300710bdc03cddf691ac4ca53729136b0b80ab743",
            "https://example.com/café?q=crème 8b70972a198f8500c0f900083d1c992a22f25acc933c01d420c3591fe0ace97e 5247b1843b9aa829f58d576d51617325245a675ca52cfe5e3d369f4712e6eca2",
            "https://example.com/рецепт b8bac95f761b4391ea6220f90ddc91c12b9275090ab4d2746eccc758936a6eef 3d9b61e3e13d41ac2315b37bb038133ae2d474348f2fd0f42febd4ed3a06ab1a",
            "https://example.com/a%5B1%5D/b%2Fc d63afae913f5054bd4744f447067567a8ab1575826c7a5670bd0d258b8e6fe47 706880421b2b32c99c37e4bbf07a1de0102442927b08f9cc7323d581b86989a0",
            "https://example.com//a/../b;v=1 635f790d42219edc8b81fcf587ad7e723a21406ee0d92a2851a646b249741068 3059796497ac6abf37743d92738965319426735187ad3f67313746226e7323d3",
            "https://my_blog.example.com/pie 1bcdde91a1a01bcd92c31e30c9c9cee4c6c0970cf2e5e442cd8c6d2c318aeedb 1133cd3118b66ccbc11cdfe8399b99d9508cfdba384f452d4d2cd3659720d303",
            "https://user@example.com/pie 4c5256d6c2a32df62dfb5e2f02e2b575b2f27f4fc45f700577e5d4aafd32a207 8d169614b88411c9128f19cf18fe6b1768d9a56a904374939b2e39a2924124cc",
            "https://[::1]:8080/pie 95d4144cd07801acf75d4a91b9e51e56b9d288b7d8ac1b2e353ac1c42ae54240 a3afb545c75c5ca86f4afa9d24d32b46b174d06e87ac147b1f9c3cab291ede55",
            "https://example.com/r?bad=%FF 211f2c8b2ecc08c29318f76f83c125e2a5de3a8f1d167979b1ccf7d323c6e998 db86b34edbee6ee42897f4deef4b62601ff0cc43d5befdaed0bea8b9e57df0b2",
            "https://example.com/r?u=https://x.com/?y=1 9ab2a5f702623106225a2abdf3b9e290fa3688f61adb8311a85b035b83fdd64f 8017a8716408e570761a56f0aca93314e853cd321da979d226c0c27348e3a011",
            "file:///Users/me/pie.html 101157d9167dfb8fc76e26c4c2e9be0078d82f7540333cd6f0e0085a3f886169 d0322f354a3bb62f11f5e4a3c076f5d3784b8cd99e752053e9311200a7c0920e",
    })
    @DisplayName("Should keep the keys of URLs that java.net.URI accepts")
    void shouldKeepKeysOfValidUrls(String url, String cacheKey, String pageKey) {
        assertThat(urlKeyService.generateUrlKey(url)).isEqualTo(cacheKey);
        assertThat(PageKey.forUrl(urlKeyService, url)).isEqualTo(pageKey);
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://bad host/", "about:blank"})
    @DisplayName("Should report a string that is no URL as such")
    void shouldRejectWhatIsNoUrl(String url) {
        assertThatThrownBy(() -> urlKeyService.generateUrlKey(url)).isInstanceOf(InvalidUrlException.class);
    }

    /** Browsers leave these characters raw in {@code window.location.href}; java.net.URI rejects them. */
    @ParameterizedTest
    @CsvSource(delimiter = ' ', quoteCharacter = '~', value = {
            "https://site.com/r?tags=a|b https://site.com/r?tags=a%7Cb",
            "https://site.com/r?q={x} https://site.com/r?q=%7Bx%7D",
            "https://site.com/r?q=^`\\ https://site.com/r?q=%5E%60%5C",
            "https://site.com/r?off=50% https://site.com/r?off=50%25",
            "https://site.com/r?off=50%&x=%zz&y=%7C https://site.com/r?off=50%25&x=%25zz&y=%7C",
            "https://site.com/100%-rye/a|b https://site.com/100%25-rye/a%7Cb",
            "https://site.com/a[1] https://site.com/a%5B1%5D",
            "https://site.com/r?a[]=1|2 https://site.com/r?a[]=1%7C2",
            "https://site.com/r?id=7#a#b https://site.com/r?id=7",
            "https://site.com/r?id=7#:~:text={x} https://site.com/r?id=7",
            "~ https://site.com/pie ~ https://site.com/pie",
            "https://SITE.com/r?t=a|b&utm_source=x|y https://site.com/r?t=a%7Cb",
    })
    @DisplayName("Should give a URL with raw characters the key of its percent-encoded form")
    void shouldAcceptCharactersBrowsersLeaveRaw(String raw, String encoded) {
        assertThat(urlKeyService.generateUrlKey(raw)).isEqualTo(urlKeyService.generateUrlKey(encoded));
        assertThat(PageKey.forUrl(urlKeyService, raw)).isEqualTo(PageKey.forUrl(urlKeyService, encoded));
    }
}
