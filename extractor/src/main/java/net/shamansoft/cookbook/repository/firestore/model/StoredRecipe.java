package net.shamansoft.cookbook.repository.firestore.model;

import lombok.Builder;
import lombok.Data;
import lombok.extern.jackson.Jacksonized;

import java.time.Instant;

@Data
@Builder
@Jacksonized
public class StoredRecipe {

    /**
     * The cache key: {@code UrlKeyService.generateUrlKey(url)}, a hash of the normalized URL (also the document ID).
     * The persisted field keeps its historical name.
     */
    private String contentHash;

    private String sourceUrl;

    private String recipesJson;

    private boolean isValid;

    private Instant createdAt;

    private Instant lastUpdatedAt;

    /** SHA-256 of the cleaned page this entry was extracted from; null for entries written before fingerprinting. */
    private String pageFingerprint;

    /** When the entry's extraction ran; null for entries written before it was recorded. */
    private Instant extractedAt;

    private long version;

    /**
     * When the extraction ran. Entries written before {@code extractedAt} was stored fall back to
     * {@code lastUpdatedAt}, then {@code createdAt}; null when none is known.
     */
    public Instant effectiveExtractedAt() {
        if (extractedAt != null) {
            return extractedAt;
        }
        return lastUpdatedAt != null ? lastUpdatedAt : createdAt;
    }

    public StoredRecipe withUpdatedVersion() {
        return StoredRecipe.builder()
                .contentHash(this.contentHash)
                .sourceUrl(this.sourceUrl)
                .recipesJson(this.recipesJson)
                .createdAt(this.createdAt)
                .lastUpdatedAt(Instant.now())
                .pageFingerprint(this.pageFingerprint)
                .extractedAt(this.extractedAt)
                .version(this.version + 1)
                .isValid(this.isValid)
                .build();
    }
}