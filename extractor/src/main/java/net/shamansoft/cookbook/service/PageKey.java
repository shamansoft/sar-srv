package net.shamansoft.cookbook.service;

import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Identity of a saved page: a SHA-256 hex digest that billing reservations and storage lookups key on.
 * A URL save hashes the source URL after {@link ContentHashService} normalization; input without a URL
 * hashes the submitted text. The digests are domain-separated, so a page key never equals the
 * extraction cache's URL hash.
 */
public final class PageKey {

    /** Length of the page key prefix used in Dropbox file names. */
    public static final int SHORT_LENGTH = 10;

    private PageKey() {
    }

    public static String forUrl(ContentHashService urls, String url) {
        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException("URL cannot be null or empty");
        }
        try {
            return sha256("url\n" + urls.normalizeUrl(url));
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("Invalid source URL", e);
        }
    }

    public static String forContent(String input) {
        if (input == null) {
            throw new IllegalArgumentException("Input cannot be null");
        }
        return sha256("content\n" + input);
    }

    public static String shortForm(String pageKey) {
        return pageKey.substring(0, SHORT_LENGTH);
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }
}
