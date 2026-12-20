package net.shamansoft.cookbook.repository;

import com.google.cloud.Timestamp;
import com.google.cloud.firestore.DocumentSnapshot;
import net.shamansoft.cookbook.repository.firestore.model.StoredRecipe;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("Transformer - StoredRecipe document mapping")
class TransformerRecipeCacheTest {

    private final Transformer transformer = new Transformer();

    @Test
    @DisplayName("recipeCacheToDocument writes only Firestore-native values")
    void writesFirestoreNativeValues() {
        Instant created = Instant.parse("2026-11-21T10:15:30.123456789Z");
        Instant updated = Instant.parse("2026-12-20T08:00:00Z");
        StoredRecipe recipe = StoredRecipe.builder()
                .contentHash("hash-1")
                .sourceUrl("https://example.com/r")
                .recipesJson("[]")
                .isValid(true)
                .createdAt(created)
                .lastUpdatedAt(updated)
                .pageFingerprint("fp-1")
                .extractedAt(updated)
                .version(3L)
                .build();

        Map<String, Object> doc = transformer.recipeCacheToDocument(recipe);

        assertThat(doc).containsOnlyKeys("contentHash", "sourceUrl", "recipesJson", "valid",
                "createdAt", "lastUpdatedAt", "pageFingerprint", "extractedAt", "version");
        assertThat(doc.get("valid")).isEqualTo(true);
        assertThat(doc.get("version")).isEqualTo(3L);
        assertThat(doc.get("createdAt")).isInstanceOf(Timestamp.class);
        assertThat(transformer.toInstant(doc.get("createdAt"))).isEqualTo(created);
        assertThat(transformer.toInstant(doc.get("lastUpdatedAt"))).isEqualTo(updated);
        assertThat(doc.get("pageFingerprint")).isEqualTo("fp-1");
        assertThat(transformer.toInstant(doc.get("extractedAt"))).isEqualTo(updated);
    }

    @Test
    @DisplayName("recipeCacheToDocument keeps null timestamps null")
    void nullTimestamps() {
        StoredRecipe recipe = StoredRecipe.builder().contentHash("h").build();

        Map<String, Object> doc = transformer.recipeCacheToDocument(recipe);

        assertThat(doc.get("createdAt")).isNull();
        assertThat(doc.get("lastUpdatedAt")).isNull();
        assertThat(doc.get("extractedAt")).isNull();
        assertThat(doc.get("valid")).isEqualTo(false);
    }

    @Test
    @DisplayName("written document round-trips through documentToRecipeCache")
    void roundTrip() {
        StoredRecipe recipe = StoredRecipe.builder()
                .contentHash("hash-2")
                .sourceUrl("https://example.com/x")
                .recipesJson("[{\"title\":\"t\"}]")
                .isValid(true)
                .createdAt(Instant.parse("2026-12-01T00:00:00Z"))
                .lastUpdatedAt(Instant.parse("2026-12-02T00:00:00Z"))
                .pageFingerprint("fp-2")
                .extractedAt(Instant.parse("2026-12-02T00:00:00Z"))
                .version(5L)
                .build();
        Map<String, Object> doc = transformer.recipeCacheToDocument(recipe);

        DocumentSnapshot snapshot = mock(DocumentSnapshot.class);
        when(snapshot.getId()).thenReturn("hash-2");
        when(snapshot.getString("sourceUrl")).thenReturn((String) doc.get("sourceUrl"));
        when(snapshot.getString("recipesJson")).thenReturn((String) doc.get("recipesJson"));
        when(snapshot.getBoolean("valid")).thenReturn((Boolean) doc.get("valid"));
        when(snapshot.get("createdAt")).thenReturn(doc.get("createdAt"));
        when(snapshot.get("lastUpdatedAt")).thenReturn(doc.get("lastUpdatedAt"));
        when(snapshot.getString("pageFingerprint")).thenReturn((String) doc.get("pageFingerprint"));
        when(snapshot.get("extractedAt")).thenReturn(doc.get("extractedAt"));
        when(snapshot.getLong("version")).thenReturn((Long) doc.get("version"));

        assertThat(transformer.documentToRecipeCache(snapshot)).isEqualTo(recipe);
    }
}
