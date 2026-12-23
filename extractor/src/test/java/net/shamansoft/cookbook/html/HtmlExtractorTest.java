package net.shamansoft.cookbook.html;

import com.sun.net.httpserver.HttpServer;
import net.shamansoft.cookbook.exception.BlockedPageException;
import net.shamansoft.cookbook.exception.UrlFetchException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.InstanceOfAssertFactories.type;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class HtmlExtractorTest {

    private static final String URL = "https://example.com/page";
    private static final String RECIPE_MARKDOWN = "---\ntitle: Cookies\n---\n\n# Cookies\n\n"
            + "* 1 cup flour\n".repeat(60);

    @Mock
    private HtmlFetcher htmlFetcher;

    @Mock
    private UrlContentFetcher markdownFetcher;

    @Mock
    private RecipeUrlCheck recipeUrlCheck;

    private HtmlExtractor htmlExtractor;

    @BeforeEach
    void setUp() {
        htmlExtractor = new HtmlExtractor(htmlFetcher, markdownFetcher, recipeUrlCheck, true);
        lenient().when(recipeUrlCheck.worthFetching(anyString())).thenReturn(true);
    }

    // ---- extractHtml (POST /v1/recipes) ------------------------------------

    @Test
    void returnsProvidedHtmlWhenPresent() throws IOException {
        String result = htmlExtractor.extractHtml("https://example.com", "<html>content</html>");

        assertThat(result).isEqualTo("<html>content</html>");
        verifyNoInteractions(htmlFetcher, markdownFetcher);
    }

    @Test
    void fetchesFromUrlWhenHtmlIsNull() throws IOException {
        when(htmlFetcher.fetch(URL)).thenReturn("fetched-html");

        String result = htmlExtractor.extractHtml(URL, null);

        assertThat(result).isEqualTo("fetched-html");
        verify(htmlFetcher).fetch(URL);
    }

    @Test
    void fetchesFromUrlWhenHtmlIsBlank() throws IOException {
        when(htmlFetcher.fetch(URL)).thenReturn("fetched-html");

        String result = htmlExtractor.extractHtml(URL, "   ");

        assertThat(result).isEqualTo("fetched-html");
        verify(htmlFetcher).fetch(URL);
    }

    @Test
    void fetchesFromUrlWhenHtmlIsEmptyString() throws IOException {
        when(htmlFetcher.fetch(URL)).thenReturn("fetched-html");

        String result = htmlExtractor.extractHtml(URL, "");

        assertThat(result).isEqualTo("fetched-html");
        verify(htmlFetcher).fetch(URL);
    }

    @Test
    void extractHtmlNeverFallsBackToMarkdown() throws IOException {
        when(htmlFetcher.fetch("https://example.com")).thenThrow(new IOException("fetch failed"));

        assertThatThrownBy(() -> htmlExtractor.extractHtml("https://example.com", null))
                .isInstanceOf(IOException.class)
                .hasMessage("fetch failed");
        verifyNoInteractions(markdownFetcher);
    }

    // ---- fetchWithFallback (POST /v1/recipes/url) --------------------------

    @Test
    void fetchWithFallbackReturnsHtmlWhenDirectFetchSucceeds() throws IOException {
        when(htmlFetcher.fetchUsable(URL)).thenReturn("fetched-html");

        PageContent result = htmlExtractor.fetchWithFallback(URL);

        assertThat(result).isEqualTo(PageContent.html("fetched-html"));
        verifyNoInteractions(markdownFetcher);
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 403, 429, 503})
    void fallsBackToMarkdownOnBotProtectionStatus(int status) throws IOException {
        when(htmlFetcher.fetchUsable(URL)).thenThrow(new UrlFetchException(URL, status));
        when(markdownFetcher.fetch(URL)).thenReturn(RECIPE_MARKDOWN);

        PageContent result = htmlExtractor.fetchWithFallback(URL);

        assertThat(result).isEqualTo(PageContent.markdown(RECIPE_MARKDOWN));
        assertThat(result.isMarkdown()).isTrue();
    }

    @Test
    void fallsBackToMarkdownWhenPageIsAChallenge() throws IOException {
        when(htmlFetcher.fetchUsable(URL)).thenThrow(new BlockedPageException("bot-protection challenge page"));
        when(markdownFetcher.fetch(URL)).thenReturn(RECIPE_MARKDOWN);

        assertThat(htmlExtractor.fetchWithFallback(URL)).isEqualTo(PageContent.markdown(RECIPE_MARKDOWN));
    }

    @Test
    void fallsBackToMarkdownOnTimeout() throws IOException {
        when(htmlFetcher.fetchUsable(URL)).thenThrow(new SocketTimeoutException("Read timed out"));
        when(markdownFetcher.fetch(URL)).thenReturn(RECIPE_MARKDOWN);

        assertThat(htmlExtractor.fetchWithFallback(URL)).isEqualTo(PageContent.markdown(RECIPE_MARKDOWN));
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 404, 410, 500})
    void doesNotFallBackOnOtherStatuses(int status) throws IOException {
        UrlFetchException original = new UrlFetchException(URL, status);
        when(htmlFetcher.fetchUsable(URL)).thenThrow(original);

        assertThatThrownBy(() -> htmlExtractor.fetchWithFallback(URL))
                .asInstanceOf(type(UrlFetchException.class))
                .satisfies(e -> {
                    assertThat(e.getHttpStatus()).isEqualTo(status);
                    assertThat(e.getCause()).isSameAs(original);
                    assertThat(e.getMessage()).contains("HTTP " + status).doesNotContain("HTML content");
                });
        verifyNoInteractions(markdownFetcher);
    }

    @Test
    void notFoundMessageAsksToCheckTheLink() throws IOException {
        when(htmlFetcher.fetchUsable(URL)).thenThrow(new UrlFetchException(URL, 404));

        assertThatThrownBy(() -> htmlExtractor.fetchWithFallback(URL))
                .hasMessageContaining("page was not found");
    }

    @Test
    void networkErrorBecomesUrlFetchExceptionWithoutFallback() throws IOException {
        UnknownHostException original = new UnknownHostException("exmaple.com");
        when(htmlFetcher.fetchUsable(URL)).thenThrow(original);

        assertThatThrownBy(() -> htmlExtractor.fetchWithFallback(URL))
                .asInstanceOf(type(UrlFetchException.class))
                .satisfies(e -> {
                    assertThat(e.getHttpStatus()).isZero();
                    assertThat(e.getCause()).isSameAs(original);
                    assertThat(e.getMessage()).contains("could not be reached");
                });
        verifyNoInteractions(markdownFetcher);
    }

    @Test
    void rejectsMarkdownThatIsItselfAChallengePage() throws IOException {
        when(htmlFetcher.fetchUsable(URL)).thenThrow(new UrlFetchException(URL, 403));
        when(markdownFetcher.fetch(URL)).thenReturn("---\ntitle: Just a moment...\n---\n\nChecking your browser.");

        assertThatThrownBy(() -> htmlExtractor.fetchWithFallback(URL))
                .asInstanceOf(type(UrlFetchException.class))
                .satisfies(e -> {
                    assertThat(e.getHttpStatus()).isEqualTo(403);
                    assertThat(e.getSuppressed()).singleElement().isInstanceOf(BlockedPageException.class);
                    assertThat(e.getMessage()).contains("markdown.new also failed");
                });
    }

    @Test
    void dropsMarkdownNotFoundPageAndReportsNotFound() throws IOException {
        when(htmlFetcher.fetchUsable(URL)).thenThrow(new UrlFetchException(URL, 403));
        when(markdownFetcher.fetch(URL)).thenReturn(
                "---\ntitle: \"Page not found - Preppy Kitchen\"\n---\n\n" + "Sorry, there isn't a page here. ".repeat(40));

        assertThatThrownBy(() -> htmlExtractor.fetchWithFallback(URL))
                .asInstanceOf(type(UrlFetchException.class))
                .satisfies(e -> {
                    assertThat(e.getHttpStatus()).isEqualTo(404);
                    assertThat(e.getMessage()).contains("page was not found").doesNotContain("markdown.new");
                });
    }

    @Test
    void reportsRateLimitWhenFallbackIsThrottled() throws IOException {
        UrlFetchException fallbackError = new UrlFetchException(429, "rate limited");
        when(htmlFetcher.fetchUsable(URL)).thenThrow(new BlockedPageException("challenge"));
        when(markdownFetcher.fetch(URL)).thenThrow(fallbackError);

        assertThatThrownBy(() -> htmlExtractor.fetchWithFallback(URL))
                .asInstanceOf(type(UrlFetchException.class))
                .satisfies(e -> {
                    assertThat(e.getHttpStatus()).isEqualTo(429);
                    assertThat(e.getMessage()).contains("try again later");
                    assertThat(e.getSuppressed()).containsExactly(fallbackError);
                });
    }

    @Test
    void doesNotFallBackWhenDisabled() throws IOException {
        htmlExtractor = new HtmlExtractor(htmlFetcher, markdownFetcher, recipeUrlCheck, false);
        when(htmlFetcher.fetchUsable(URL)).thenThrow(new UrlFetchException(URL, 403));

        assertThatThrownBy(() -> htmlExtractor.fetchWithFallback(URL))
                .isInstanceOf(UrlFetchException.class)
                .hasMessageContaining("HTTP 403");
        verifyNoInteractions(markdownFetcher);
    }

    // ---- Jev URL check before markdown.new ----------------------------------

    @Test
    void doesNotCallMarkdownNewForALinkThatIsNotARecipe() throws IOException {
        UrlFetchException original = new UrlFetchException(URL, 403).withFinalUrl(URL);
        when(htmlFetcher.fetchUsable(URL)).thenThrow(original);
        when(recipeUrlCheck.worthFetching(URL)).thenReturn(false);

        assertThatThrownBy(() -> htmlExtractor.fetchWithFallback(URL))
                .asInstanceOf(type(UrlFetchException.class))
                .satisfies(e -> {
                    assertThat(e.getHttpStatus()).isEqualTo(403);
                    assertThat(e.getCause()).isSameAs(original);
                    assertThat(e.getMessage()).contains("does not look like a recipe page");
                });
        verifyNoInteractions(markdownFetcher);
    }

    @Test
    void urlCheckJudgesWhereARedirectLed() throws IOException {
        String shortLink = "https://t.co/abc123";
        String target = "https://example.com/recipes/pumpkin-soup/";
        when(htmlFetcher.fetchUsable(shortLink))
                .thenThrow(new BlockedPageException("challenge").withFinalUrl(target));
        when(markdownFetcher.fetch(shortLink)).thenReturn(RECIPE_MARKDOWN);

        assertThat(htmlExtractor.fetchWithFallback(shortLink)).isEqualTo(PageContent.markdown(RECIPE_MARKDOWN));
        verify(recipeUrlCheck).worthFetching(target);
    }

    @Test
    void urlCheckIsSkippedAfterATimeoutBecauseTheUrlMayBeAShortLink() throws IOException {
        when(htmlFetcher.fetchUsable("https://pin.it/abc")).thenThrow(new SocketTimeoutException("Read timed out"));
        when(markdownFetcher.fetch("https://pin.it/abc")).thenReturn(RECIPE_MARKDOWN);

        assertThat(htmlExtractor.fetchWithFallback("https://pin.it/abc"))
                .isEqualTo(PageContent.markdown(RECIPE_MARKDOWN));
        verify(recipeUrlCheck, never()).worthFetching(anyString());
    }

    @Test
    void urlCheckIsNotAskedWhenThereIsNoFallback() throws IOException {
        when(htmlFetcher.fetchUsable(URL)).thenReturn("fetched-html");

        htmlExtractor.fetchWithFallback(URL);

        verify(recipeUrlCheck, never()).worthFetching(anyString());
    }

    // ---- URLs with characters browsers leave raw ----------------------------

    /** What the fetchers send for {@code /100%-rye?tags=a|b}: the request line must hold no raw characters. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void fetchesUrlWithRawCharacters(boolean urlOnly) throws Exception {
        AtomicReference<String> requested = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/", exchange -> {
            requested.set(exchange.getRequestURI().toString());
            byte[] bytes = ("<html><body><h1>Rye bread</h1>" + "<p>1 cup flour, mix and bake</p>".repeat(60)
                    + "</body></html>").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/html; charset=utf-8");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            HtmlExtractor extractor = new HtmlExtractor(new HtmlFetcher(), markdownFetcher, recipeUrlCheck, true);
            String url = "http://localhost:" + server.getAddress().getPort() + "/100%-rye?tags=a|b&q={x}&off=5%";

            String html = urlOnly ? extractor.fetchWithFallback(url).content() : extractor.extractHtml(url, null);

            assertThat(html).contains("Rye bread");
            assertThat(requested.get()).isEqualTo("/100%25-rye?tags=a%7Cb&q=%7Bx%7D&off=5%25");
        } finally {
            server.stop(0);
        }
    }
}
