package net.shamansoft.recipe.model;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/**
 * Represents metadata for a recipe.
 *
 * @param title Recipe name (required)
 * @param source Original recipe URL (required)
 * @param author Recipe author
 * @param language Language code (e.g., "en", "en/us")
 * @param dateCreated Date the recipe was created
 * @param category Recipe categories (e.g., "breakfast", "dessert")
 * @param tags Recipe tags (e.g., "chocolate", "vegan")
 * @param servings Number of servings (required)
 * @param prepTime Preparation time (e.g., "15m", "1h 30m")
 * @param cookTime Cooking time
 * @param totalTime Total time
 * @param difficulty Difficulty level ("easy", "medium", "hard")
 * @param coverImage Cover image for the recipe
 * @param extractedAt When SAR last extracted this recipe from its source (UTC, stored as {@code extracted_at},
 *                    omitted when unknown). Distinct from {@code date_created}.
 * @param sourceHash SHA-256 of the recipe fields that came from the source (stored as {@code source_hash},
 *                   omitted when unknown); used to tell whether a re-grab changed the recipe
 */
public record RecipeMetadata(
        @NotBlank
        @JsonProperty("title")
        String title,

        @NotBlank
        @JsonProperty("source")
        String source,

        @JsonProperty("author")
        String author,

        @JsonProperty("language")
        String language,

        @JsonProperty("date_created")
        @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = "yyyy-MM-dd")
        LocalDate dateCreated,

        @JsonProperty("category")
        List<String> category,

        @JsonProperty("tags")
        List<String> tags,

        @JsonProperty("servings")
        Integer servings,

        @JsonProperty("prep_time")
        String prepTime,

        @JsonProperty("cook_time")
        String cookTime,

        @JsonProperty("total_time")
        String totalTime,

        @JsonProperty("difficulty")
        String difficulty,

        @Valid
        @JsonProperty("cover_image")
        CoverImage coverImage,

        @JsonInclude(JsonInclude.Include.NON_NULL)
        @JsonProperty("extracted_at")
        Instant extractedAt,

        @JsonInclude(JsonInclude.Include.NON_NULL)
        @JsonProperty("source_hash")
        String sourceHash
) {
    /**
     * Metadata without extraction facts, as produced by extraction and post-processing.
     */
    public RecipeMetadata(String title, String source, String author, String language, LocalDate dateCreated,
                          List<String> category, List<String> tags, Integer servings, String prepTime,
                          String cookTime, String totalTime, String difficulty, CoverImage coverImage) {
        this(title, source, author, language, dateCreated, category, tags, servings, prepTime, cookTime,
                totalTime, difficulty, coverImage, null, null);
    }

    public RecipeMetadata {
        if (language == null) {
            language = "en";
        }
        if (category == null) {
            category = List.of();
        }
        if (tags == null) {
            tags = List.of();
        }
        if (difficulty == null) {
            difficulty = "medium";
        }
    }

    /**
     * Returns a copy with the given creation date.
     */
    public RecipeMetadata withDateCreated(LocalDate dateCreated) {
        return new RecipeMetadata(title, source, author, language, dateCreated, category, tags, servings,
                prepTime, cookTime, totalTime, difficulty, coverImage, extractedAt, sourceHash);
    }

    /**
     * Returns a copy with the given extraction time and source hash.
     */
    public RecipeMetadata withExtraction(Instant extractedAt, String sourceHash) {
        return new RecipeMetadata(title, source, author, language, dateCreated, category, tags, servings,
                prepTime, cookTime, totalTime, difficulty, coverImage, extractedAt, sourceHash);
    }
}
