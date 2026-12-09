package net.shamansoft.cookbook.service;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import net.shamansoft.cookbook.config.HtmlCleanupConfig;
import net.shamansoft.cookbook.html.HtmlCleaner;
import net.shamansoft.cookbook.html.PageContent;
import net.shamansoft.cookbook.html.strategy.ContentFilterStrategy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class PageFingerprintServiceTest {

    private static final String RECIPE_TEXT = "<h1>Pancakes</h1><ul><li>200 g flour</li><li>2 eggs</li></ul>"
            + "<p>" + "Whisk the flour and eggs, then fry in butter. ".repeat(20) + "</p>";

    private HtmlCleanupConfig config;
    private PageFingerprintService service;

    @BeforeEach
    void setUp() {
        config = new HtmlCleanupConfig();
        config.setEnabled(true);
        config.getContentFilter().setMinOutputSize(100);
        HtmlCleaner cleaner = new HtmlCleaner(config, new SimpleMeterRegistry(),
                List.of(new ContentFilterStrategy(config)), mock(DumpService.class));
        service = new PageFingerprintService(cleaner, new ObjectMapper());
    }

    private static String page(String head, String extra) {
        return "<html><head>" + head + "</head><body><nav>menu</nav><article>" + RECIPE_TEXT + "</article>"
                + extra + "</body></html>";
    }

    @Test
    void scriptsAdsCommentsAndAttributesDoNotChangeTheFingerprint() {
        String a = service.fingerprint(PageContent.html(page("<script>var t=1</script>", "")));
        String b = service.fingerprint(PageContent.html(page("<script>var t=2</script><style>p{}</style>",
                "<div class=\"ad-slot\">Buy now</div><div class=\"comments\">12 comments</div>"
                        + "<script>track()</script>")));

        assertThat(a).isEqualTo(b).hasSize(64);
    }

    @Test
    void changedRecipeTextChangesTheFingerprint() {
        String a = service.fingerprint(PageContent.html(page("", "")));
        String b = service.fingerprint(PageContent.html(page("", "").replace("200 g flour", "250 g flour")));

        assertThat(a).isNotEqualTo(b);
    }

    @Test
    void markdownIsFingerprintedAsIs() {
        String a = service.fingerprint(PageContent.markdown("# Pancakes\n\n<script>x</script>"));
        String b = service.fingerprint(PageContent.markdown("# Pancakes\n\n<script>y</script>"));

        assertThat(a).isNotEqualTo(b);
        assertThat(a).isEqualTo(service.fingerprint(PageContent.markdown("# Pancakes\n\n<script>x</script>")));
    }

    @Test
    void rawHtmlIsUsedWhenCleanupProducesNothing() {
        config.setEnabled(false);

        String a = service.fingerprint(PageContent.html(page("<script>var t=1</script>", "")));
        String b = service.fingerprint(PageContent.html(page("<script>var t=2</script>", "")));

        assertThat(a).isNotEqualTo(b);
    }

    @Test
    void nullContentIsFingerprintedAsEmpty() {
        assertThat(service.fingerprint(PageContent.markdown(null)))
                .isEqualTo(service.fingerprint(PageContent.markdown("")));
    }

    private static String jsonLd(String json) {
        return "<script type=\"application/ld+json\">" + json + "</script>";
    }

    private static final String RECIPE_LD = "{\"@context\":\"https://schema.org\",\"@type\":\"Recipe\","
            + "\"name\":\"Pancakes\",\"recipeYield\":\"4\"}";

    @Test
    void recipeJsonLdChangeChangesTheFingerprint() {
        String a = service.fingerprint(PageContent.html(page(jsonLd(RECIPE_LD), "")));
        String b = service.fingerprint(PageContent.html(page(jsonLd(RECIPE_LD.replace("\"4\"", "\"6\"")), "")));

        assertThat(a).isNotEqualTo(b);
    }

    @Test
    void recipeInGraphOrWithTypeArrayCounts() {
        String graph = "{\"@graph\":[{\"@type\":\"WebPage\"},{\"@type\":[\"Recipe\",\"Thing\"],\"name\":\"%s\"}]}";

        String a = service.fingerprint(PageContent.html(page(jsonLd(graph.formatted("Pancakes")), "")));
        String b = service.fingerprint(PageContent.html(page(jsonLd(graph.formatted("Waffles")), "")));

        assertThat(a).isNotEqualTo(b);
    }

    @Test
    void otherScriptsAndNonRecipeJsonLdDoNotChangeTheFingerprint() {
        String breadcrumbs = "{\"@type\":\"BreadcrumbList\",\"itemListElement\":[\"%s\"]}";
        String a = service.fingerprint(PageContent.html(page(
                jsonLd(RECIPE_LD) + jsonLd(breadcrumbs.formatted("Home")) + "<script>var nonce='a1'</script>", "")));
        String b = service.fingerprint(PageContent.html(page(
                jsonLd(RECIPE_LD) + jsonLd(breadcrumbs.formatted("Start")) + "<script>var nonce='b2'</script>"
                        + jsonLd("{ not json"), "")));

        assertThat(a).isEqualTo(b);
    }
}
