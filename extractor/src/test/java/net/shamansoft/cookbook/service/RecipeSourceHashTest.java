package net.shamansoft.cookbook.service;

import net.shamansoft.recipe.model.Ingredient;
import net.shamansoft.recipe.model.Instruction;
import net.shamansoft.recipe.model.Nutrition;
import net.shamansoft.recipe.model.Recipe;
import net.shamansoft.recipe.model.RecipeMetadata;
import net.shamansoft.recipe.parser.RecipeSerializer;
import net.shamansoft.recipe.parser.YamlRecipeParser;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;

class RecipeSourceHashTest {

    private static final Recipe BASE = new Recipe(true, "1.0.0", "1.0.0",
            new RecipeMetadata("Apple pie", "https://example.com/pie", "Ann", "en", LocalDate.of(2026, 12, 1),
                    List.of("dessert"), List.of("apple"), 8, "20m", "45m", "1h 5m", "medium", null),
            "Classic pie",
            List.of(new Ingredient("apples", "6", null, "sliced", false, null, "filling")),
            List.of("pie dish"),
            List.of(new Instruction(1, "Bake the pie", "45m", "180°C", null)),
            new Nutrition("1 slice", 300, 4.0, 40.0, 12.0, 3.0, 20.0, 100.0, null),
            "Serve warm", null);

    private static final String HASH = RecipeSourceHash.of(BASE);

    @Test
    void isSha256Hex() {
        assertThat(HASH).matches("[0-9a-f]{64}");
    }

    @Test
    void ignoresSarGeneratedAndUserFields() {
        assertSameHash(r -> r.withUserTags(List.of("mine")));
        assertSameHash(r -> r.withUserNotes("too sweet"));
        assertSameHash(r -> r.withMetadata(r.metadata().withDateCreated(LocalDate.of(2020, 1, 1))));
        assertSameHash(r -> r.withMetadata(r.metadata().withExtraction(Instant.parse("2026-12-08T00:00:00Z"), "old")));
        assertSameHash(r -> new Recipe(r.isRecipe(), "2.0.0", "3.1.0", r.metadata(), r.description(),
                r.ingredients(), r.equipment(), r.instructions(), r.nutrition(), r.notes(), r.storage(),
                r.userTags(), r.userNotes()));
        assertSameHash(r -> r.withMetadata(metadata(r, "Apple pie", "https://example.com/pie?utm_source=x")));
    }

    @Test
    void changesWithFieldsFromTheSource() {
        assertDifferentHash(r -> r.withMetadata(metadata(r, "Pear pie", r.metadata().source())));
        assertDifferentHash(r -> new Recipe(r.isRecipe(), r.schemaVersion(), r.recipeVersion(), r.metadata(),
                "Grandma's pie", r.ingredients(), r.equipment(), r.instructions(), r.nutrition(), r.notes(),
                r.storage()));
        assertDifferentHash(r -> new Recipe(r.isRecipe(), r.schemaVersion(), r.recipeVersion(), r.metadata(),
                r.description(), List.of(new Ingredient("apples", "7", null, "sliced", false, null, "filling")),
                r.equipment(), r.instructions(), r.nutrition(), r.notes(), r.storage()));
        assertDifferentHash(r -> new Recipe(r.isRecipe(), r.schemaVersion(), r.recipeVersion(), r.metadata(),
                r.description(), r.ingredients(), r.equipment(),
                List.of(new Instruction(1, "Bake the pie", "50m", "180°C", null)),
                r.nutrition(), r.notes(), r.storage()));
        assertDifferentHash(r -> new Recipe(r.isRecipe(), r.schemaVersion(), r.recipeVersion(), r.metadata(),
                r.description(), r.ingredients(), r.equipment(), r.instructions(), r.nutrition(), "Serve cold",
                r.storage()));
    }

    @Test
    void isStableAcrossAYamlRoundTrip() throws Exception {
        Recipe stamped = BASE.withUserTags(List.of("mine"))
                .withMetadata(BASE.metadata().withExtraction(Instant.parse("2026-12-08T00:00:00Z"), HASH));
        Recipe readBack = new YamlRecipeParser().parse(new RecipeSerializer().serialize(stamped));

        assertThat(RecipeSourceHash.of(readBack)).isEqualTo(HASH);
    }

    private static RecipeMetadata metadata(Recipe r, String title, String source) {
        RecipeMetadata m = r.metadata();
        return new RecipeMetadata(title, source, m.author(), m.language(), m.dateCreated(), m.category(), m.tags(),
                m.servings(), m.prepTime(), m.cookTime(), m.totalTime(), m.difficulty(), m.coverImage());
    }

    private static void assertSameHash(UnaryOperator<Recipe> change) {
        assertThat(RecipeSourceHash.of(change.apply(BASE))).isEqualTo(HASH);
    }

    private static void assertDifferentHash(UnaryOperator<Recipe> change) {
        assertThat(RecipeSourceHash.of(change.apply(BASE))).isNotEqualTo(HASH);
    }
}
