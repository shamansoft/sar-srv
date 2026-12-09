package net.shamansoft.cookbook.service;

import net.shamansoft.cookbook.html.HtmlCleaner;
import net.shamansoft.cookbook.html.PageContent;
import net.shamansoft.cookbook.html.strategy.StructuredDataStrategy;
import net.shamansoft.cookbook.html.strategy.Strategy;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import org.springframework.stereotype.Service;
import tools.jackson.core.json.JsonReadFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

import java.security.NoSuchAlgorithmException;

/**
 * Fingerprints page content for the extraction cache: a SHA-256 of the page after the HTML cleanup that runs
 * before Gemini, so scripts, styles, ads, comments and tracking attributes do not change it.
 *
 * <p>HTML goes through the {@link Strategy#CONTENT_FILTER} cleaning (the whole visible page, minus that markup),
 * without metrics or dumps. When that cleaning yields nothing (or cleanup is disabled), the raw HTML is used, as
 * the cleaner itself falls back to it. The text of every {@code application/ld+json} script that holds a schema.org
 * Recipe is appended, because extraction reads it ({@link StructuredDataStrategy}, {@link JsonLdFieldOverwriter})
 * while the cleaning drops all scripts; other scripts stay out. Markdown is fingerprinted as is.
 */
@Service
public class PageFingerprintService {

    private static final String RECIPE_JSON_LD_SEPARATOR = "\n<!-- recipe-json-ld -->\n";

    private final HtmlCleaner htmlCleaner;
    private final ObjectReader jsonLdReader;

    public PageFingerprintService(HtmlCleaner htmlCleaner, ObjectMapper objectMapper) {
        this.htmlCleaner = htmlCleaner;
        this.jsonLdReader = objectMapper.reader().with(JsonReadFeature.ALLOW_UNESCAPED_CONTROL_CHARS);
    }

    public String fingerprint(PageContent page) {
        String content = page.content() == null ? "" : page.content();
        String normalized = page.isMarkdown() ? content : normalizeHtml(content);
        try {
            return UrlKeyService.sha256Hex(normalized);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    private String normalizeHtml(String html) {
        StringBuilder normalized = new StringBuilder(
                htmlCleaner.tryStrategy(html, Strategy.CONTENT_FILTER).orElse(html));
        for (Element script : Jsoup.parse(html).select("script[type=application/ld+json]")) {
            String json = script.html().trim();
            if (isRecipeJsonLd(json)) {
                normalized.append(RECIPE_JSON_LD_SEPARATOR).append(json);
            }
        }
        return normalized.toString();
    }

    private boolean isRecipeJsonLd(String json) {
        try {
            return StructuredDataStrategy.containsRecipe(jsonLdReader.readTree(json));
        } catch (RuntimeException e) {
            return false;  // malformed JSON-LD is not read by extraction either
        }
    }
}
