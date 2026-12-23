package net.shamansoft.cookbook.html;

import net.shamansoft.cookbook.exception.InvalidUrlException;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;

/**
 * Parses page addresses as browsers write them. {@code window.location.href} leaves characters such as
 * {@code | { }} and a bare {@code %} raw, which {@link URI} rejects.
 */
public final class PageUrl {

    /** ASCII characters {@link URI} rejects in both a path and a query. */
    private static final String ILLEGAL = "\"<>\\^`{|}";

    private PageUrl() {
    }

    /**
     * Parses {@code url}. A URL that {@link URI} accepts is parsed as is: cache and page keys are derived from the
     * result, so it must not change. Only a rejected one is retried with its raw characters percent-encoded and its
     * fragment dropped.
     *
     * @throws InvalidUrlException if it is not a URL even then
     */
    public static URI parse(String url) {
        try {
            return new URI(url);
        } catch (URISyntaxException raw) {
            try {
                return new URI(encodeRawCharacters(url));
            } catch (URISyntaxException e) {
                throw new InvalidUrlException(raw);
            }
        }
    }

    /** {@code url} in a form HTTP clients accept: unchanged when {@link URI} accepts it. */
    public static String fetchable(String url) {
        return parse(url).toString();
    }

    /** Encodes the path and the query; the scheme and the authority stay as they are. */
    private static String encodeRawCharacters(String url) {
        String page = url.strip();
        int fragment = page.indexOf('#');
        if (fragment >= 0) {
            page = page.substring(0, fragment);
        }
        int authority = page.indexOf("://");
        if (authority < 0) {
            return page;
        }
        int start = authority + 3;
        while (start < page.length() && page.charAt(start) != '/' && page.charAt(start) != '?') {
            start++;
        }
        StringBuilder encoded = new StringBuilder(page.length() + 16).append(page, 0, start);
        boolean inQuery = false;
        for (int i = start; i < page.length(); i++) {
            char c = page.charAt(i);
            inQuery |= c == '?';
            boolean illegal = ILLEGAL.indexOf(c) >= 0
                    || Character.isSpaceChar(c) || Character.isISOControl(c)
                    || c == '%' && !isEscape(page, i)
                    || !inQuery && (c == '[' || c == ']');
            if (illegal) {
                for (byte b : String.valueOf(c).getBytes(StandardCharsets.UTF_8)) {
                    encoded.append(String.format("%%%02X", b));
                }
            } else {
                encoded.append(c);
            }
        }
        return encoded.toString();
    }

    private static boolean isEscape(String value, int percent) {
        return percent + 2 < value.length()
                && isHexDigit(value.charAt(percent + 1)) && isHexDigit(value.charAt(percent + 2));
    }

    private static boolean isHexDigit(char c) {
        return c >= '0' && c <= '9' || c >= 'a' && c <= 'f' || c >= 'A' && c <= 'F';
    }
}
