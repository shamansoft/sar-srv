package net.shamansoft.recipe.parser;

import net.shamansoft.recipe.model.Ingredient;
import net.shamansoft.recipe.model.Instruction;
import net.shamansoft.recipe.model.Recipe;
import net.shamansoft.recipe.model.RecipeMetadata;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ExtractionMetadataTest {
    private final RecipeSerializer serializer = new RecipeSerializer();
    private final YamlRecipeParser parser = new YamlRecipeParser();

    @Test
    void writesAndReadsExtractedAtAndSourceHash() throws Exception {
        Instant extractedAt = Instant.parse("2026-12-08T10:15:30Z");
        Recipe recipe = recipe().withMetadata(recipe().metadata().withExtraction(extractedAt, "abc123"));

        String yaml = serializer.serialize(recipe);

        assertThat(yaml).contains("extracted_at: \"2026-12-08T10:15:30Z\"").contains("source_hash: \"abc123\"");
        RecipeMetadata parsed = parser.parse(yaml).metadata();
        assertThat(parsed.extractedAt()).isEqualTo(extractedAt);
        assertThat(parsed.sourceHash()).isEqualTo("abc123");
        assertThat(parsed.dateCreated()).isEqualTo(LocalDate.of(2026, 12, 1));
    }

    @Test
    void omitsUnknownExtractionFactsAndReadsOlderFiles() throws Exception {
        String yaml = serializer.serialize(recipe());

        assertThat(yaml).doesNotContain("extracted_at").doesNotContain("source_hash");
        RecipeMetadata parsed = parser.parse(yaml).metadata();
        assertThat(parsed.extractedAt()).isNull();
        assertThat(parsed.sourceHash()).isNull();
    }

    @Test
    void withDateCreatedKeepsExtractionFacts() {
        RecipeMetadata metadata = recipe().metadata().withExtraction(Instant.EPOCH, "h")
                .withDateCreated(LocalDate.of(2020, 1, 2));

        assertThat(metadata.dateCreated()).isEqualTo(LocalDate.of(2020, 1, 2));
        assertThat(metadata.extractedAt()).isEqualTo(Instant.EPOCH);
        assertThat(metadata.sourceHash()).isEqualTo("h");
    }

    private static Recipe recipe() {
        return new Recipe(true, "1.0.0", "1.0.0",
                new RecipeMetadata("Pie", "https://example.com/pie", null, "en", LocalDate.of(2026, 12, 1),
                        null, null, 4, null, null, null, null, null),
                null,
                List.of(new Ingredient("flour", "2", "cups", null, false, null, "main")),
                null,
                List.of(new Instruction(1, "Bake", null, null, null)),
                null, null, null);
    }
}
