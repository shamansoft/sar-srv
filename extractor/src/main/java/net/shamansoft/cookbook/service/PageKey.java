package net.shamansoft.cookbook.service;

import net.shamansoft.cookbook.exception.InvalidUrlException;
import net.shamansoft.cookbook.html.PageUrl;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.regex.Pattern;

/**
 * Identity of a saved page: a SHA-256 hex digest that billing reservations and storage lookups key on.
 * A URL save hashes the source URL after {@link UrlKeyService} normalization; input without a URL
 * hashes the submitted text. The digests are domain-separated, so a page key never equals the
 * extraction cache's URL hash.
 */
public final class PageKey {

    /** Length of the page key prefix used in Dropbox file names. */
    public static final int SHORT_LENGTH = 10;

    private static final Pattern FORMAT = Pattern.compile("[0-9a-f]{64}");

    private PageKey() {
    }

    /**
     * @throws IllegalArgumentException if {@code url} is blank, or ({@link InvalidUrlException}) not an absolute URL
     */
    public static String forUrl(UrlKeyService urls, String url) {
        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException("URL cannot be null or empty");
        }
        URI page = PageUrl.parse(url);
        boolean http = "http".equalsIgnoreCase(page.getScheme()) || "https".equalsIgnoreCase(page.getScheme());
        if (page.getScheme() == null || http && page.getRawAuthority() == null) {
            throw new InvalidUrlException(null);
        }
        try {
            return sha256("url\n" + urls.normalizeUrl(url));
        } catch (URISyntaxException e) {
            throw new InvalidUrlException(e);
        }
    }

    public static String forContent(String input) {
        if (input == null) {
            throw new IllegalArgumentException("Input cannot be null");
        }
        return sha256("content\n" + input);
    }

    /**
     * Returns the key if it has the page key format (64 lowercase hex characters).
     *
     * @throws IllegalArgumentException otherwise, including for null
     */
    public static String requireValid(String pageKey) {
        if (pageKey == null || !FORMAT.matcher(pageKey).matches()) {
            throw new IllegalArgumentException("A page key (SHA-256 hex) is required");
        }
        return pageKey;
    }

    public static String shortForm(String pageKey) {
        return requireValid(pageKey).substring(0, SHORT_LENGTH);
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
