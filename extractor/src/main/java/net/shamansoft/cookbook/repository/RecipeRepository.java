package net.shamansoft.cookbook.repository;

import net.shamansoft.cookbook.repository.firestore.model.StoredRecipe;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;

public interface RecipeRepository {

    CompletableFuture<Optional<StoredRecipe>> findByUrlKey(String urlKey);

    CompletableFuture<Void> save(StoredRecipe recipe);

    CompletableFuture<Boolean> existsByUrlKey(String urlKey);

    CompletableFuture<Void> deleteByUrlKey(String urlKey);

    CompletableFuture<Long> count();
}