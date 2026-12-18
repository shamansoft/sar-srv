package net.shamansoft.cookbook.service;

import net.shamansoft.recipe.model.Recipe;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@code source_hash}: SHA-256 of a canonical JSON serialization of the recipe fields that came from the
 * source page. SAR-set fields (versions, source URL, dates, extraction facts) and the user's own tags and
 * notes are left out, so a re-grab compares only what the page said. Map keys are sorted, and nulls, empty
 * strings and empty lists are dropped, so a recipe hashes the same before writing and after reading back.
 */
public final class RecipeSourceHash {

    private static final Set<String> SAR_FIELDS = Set.of("schema_version", "recipe_version", "user_tags", "user_notes");
    private static final Set<String> SAR_METADATA_FIELDS = Set.of("source", "date_created", "extracted_at", "source_hash");
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
            .build();

    private RecipeSourceHash() {
    }

    public static String of(Recipe recipe) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonicalJson(recipe).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    static String canonicalJson(Recipe recipe) {
        Map<String, Object> tree = JSON.convertValue(recipe, new TypeReference<LinkedHashMap<String, Object>>() {
        });
        SAR_FIELDS.forEach(tree::remove);
        if (tree.get("metadata") instanceof Map<?, ?> metadata) {
            SAR_METADATA_FIELDS.forEach(metadata::remove);
        }
        return JSON.writeValueAsString(prune(tree));
    }

    /** Drops nulls, empty strings and empty collections at every level. */
    private static Object prune(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> kept = new LinkedHashMap<>();
            map.forEach((k, v) -> {
                Object pruned = prune(v);
                if (pruned != null) {
                    kept.put(String.valueOf(k), pruned);
                }
            });
            return kept.isEmpty() ? null : kept;
        }
        if (value instanceof Collection<?> list) {
            List<Object> kept = list.stream().map(RecipeSourceHash::prune)
                    .filter(java.util.Objects::nonNull).toList();
            return kept.isEmpty() ? null : kept;
        }
        if (value instanceof String s && s.isEmpty()) {
            return null;
        }
        return value;
    }
}
