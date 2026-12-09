package net.shamansoft.cookbook.service;

import lombok.RequiredArgsConstructor;
import net.shamansoft.cookbook.html.HtmlCleaner;
import net.shamansoft.cookbook.html.PageContent;
import net.shamansoft.cookbook.html.strategy.Strategy;
import org.springframework.stereotype.Service;

import java.security.NoSuchAlgorithmException;

/**
 * Fingerprints page content for the extraction cache: a SHA-256 of the page after the HTML cleanup that runs
 * before Gemini, so scripts, styles, ads, comments and tracking attributes do not change it.
 *
 * <p>HTML goes through the {@link Strategy#CONTENT_FILTER} cleaning (the whole visible page, minus that markup),
 * without metrics or dumps. When that cleaning yields nothing (or cleanup is disabled), the raw HTML is used, as
 * the cleaner itself falls back to it. Markdown is fingerprinted as is.
 */
@Service
@RequiredArgsConstructor
public class PageFingerprintService {

    private final HtmlCleaner htmlCleaner;

    public String fingerprint(PageContent page) {
        String content = page.content() == null ? "" : page.content();
        String normalized = page.isMarkdown()
                ? content
                : htmlCleaner.tryStrategy(content, Strategy.CONTENT_FILTER).orElse(content);
        try {
            return UrlKeyService.sha256Hex(normalized);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }
}
