package net.shamansoft.cookbook.service;

import lombok.extern.slf4j.Slf4j;
import net.shamansoft.cookbook.exception.InvalidUrlException;
import net.shamansoft.cookbook.html.PageUrl;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Builds the key of the extraction cache ({@code recipe_store}): a SHA-256 of the normalized URL with tracking
 * parameters and the fragment removed. It identifies the page, not its content; {@link PageFingerprintService}
 * fingerprints the content.
 */
@Service
@Slf4j
public class UrlKeyService {

    private static final List<String> TRACKING_PARAMETERS = Arrays.asList(
            "utm_source", "utm_medium", "utm_campaign", "utm_term", "utm_content",
            "fbclid", "gclid", "dclid", "msclkid", "twclid", "ref", "source"
    );

    private final ConcurrentMap<String, String> hashCache = new ConcurrentHashMap<>();

    @NonNull
    public String generateUrlKey(String url) {
        if (url == null || url.trim().isEmpty()) {
            throw new IllegalArgumentException("URL cannot be null or empty");
        }

        String cachedHash = hashCache.get(url);
        if (cachedHash != null) {
            log.debug("Cache hit for URL: {}", url);
            return cachedHash;
        }

        long startTime = System.currentTimeMillis();

        try {
            String normalizedUrl = normalizeUrl(url);
            String hash = generateSha256Hash(normalizedUrl);

            hashCache.put(url, hash);

            long processingTime = System.currentTimeMillis() - startTime;
            log.debug("Generated hash for URL in {}ms: {}", processingTime, url);

            return hash;
        } catch (InvalidUrlException e) {
            throw e;
        } catch (URISyntaxException e) {
            throw new InvalidUrlException(e);
        } catch (Exception e) {
            log.error("Failed to generate URL key for URL: {}", url, e);
            throw new RuntimeException("Failed to generate URL key", e);
        }
    }

    String normalizeUrl(String url) throws URISyntaxException {
        URI uri = PageUrl.parse(url);

        StringBuilder normalizedQuery = new StringBuilder();
        if (uri.getQuery() != null) {
            String[] queryParams = uri.getQuery().split("&");
            for (String param : queryParams) {
                String[] keyValue = param.split("=", 2);
                if (keyValue.length > 0) {
                    String key = keyValue[0].toLowerCase();
                    if (!TRACKING_PARAMETERS.contains(key)) {
                        if (normalizedQuery.length() > 0) {
                            normalizedQuery.append("&");
                        }
                        normalizedQuery.append(param);
                    }
                }
            }
        }

        String queryString = normalizedQuery.length() > 0 ? normalizedQuery.toString() : null;

        URI normalizedUri = new URI(
                uri.getScheme() != null ? uri.getScheme().toLowerCase() : null,
                uri.getAuthority() != null ? uri.getAuthority().toLowerCase() : null,
                uri.getPath(),
                queryString,
                null // Remove fragment
        );

        return normalizedUri.toString();
    }

    private String generateSha256Hash(String input) throws NoSuchAlgorithmException {
        return sha256Hex(input);
    }

    /** Lower-case hex SHA-256 of the UTF-8 bytes of {@code input}. */
    static String sha256Hex(String input) throws NoSuchAlgorithmException {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        return HexFormat.of().formatHex(digest.digest(input.getBytes(StandardCharsets.UTF_8)));
    }

    public void clearCache() {
        hashCache.clear();
        log.debug("Hash cache cleared");
    }

    public int getCacheSize() {
        return hashCache.size();
    }
}