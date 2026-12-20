package net.shamansoft.cookbook.repository;

import com.google.api.core.ApiFuture;
import com.google.cloud.firestore.DocumentReference;
import com.google.cloud.firestore.DocumentSnapshot;
import com.google.cloud.firestore.Firestore;
import com.google.cloud.firestore.WriteResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.shamansoft.cookbook.repository.firestore.model.StoredRecipe;
import org.springframework.stereotype.Repository;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

@Repository
@RequiredArgsConstructor
@Slf4j
public class FirestoreRecipeRepository implements RecipeRepository {

    private static final String COLLECTION_NAME = "recipe_store";
    private static final Executor executor = Executors.newCachedThreadPool();
    private final Firestore firestore;
    private final Transformer transformer;

    @Override
    public CompletableFuture<Optional<StoredRecipe>> findByUrlKey(String urlKey) {
        log.debug("Retrieving recipe for URL key: {}", urlKey);
        long startTime = System.currentTimeMillis();

        DocumentReference docRef = firestore.collection(COLLECTION_NAME).document(urlKey);
        ApiFuture<DocumentSnapshot> future = docRef.get();

        return CompletableFuture.supplyAsync(() -> {
            try {
                DocumentSnapshot documentSnapshot = future.get();
                long duration = System.currentTimeMillis() - startTime;

                if (!documentSnapshot.exists()) {
                    log.debug("Recipe not found for URL key: {} (retrieved in {}ms)", urlKey, duration);
                    return Optional.empty();
                }

                StoredRecipe recipe = transformer.documentToRecipeCache(documentSnapshot);
                log.debug("Retrieved recipe for URL key: {} (retrieved in {}ms)", urlKey, duration);

                return Optional.of(recipe);
            } catch (Exception e) {
                log.error("Error retrieving recipe for URL key {}: {}", urlKey, e.getMessage(), e);
                return Optional.empty();
            }
        }, executor);
    }

    @Override
    public CompletableFuture<Void> save(StoredRecipe recipe) {
        log.debug("Saving recipe for URL key: {}", recipe.getContentHash());

        DocumentReference docRef = firestore.collection(COLLECTION_NAME).document(recipe.getContentHash());
        ApiFuture<WriteResult> future = docRef.set(transformer.recipeCacheToDocument(recipe));

        return CompletableFuture.supplyAsync(() -> {
            try {
                future.get();
                log.debug("Successfully saved recipe for URL key: {}", recipe.getContentHash());
                return null;
            } catch (Exception e) {
                log.error("Error saving recipe for URL key {}: {}", recipe.getContentHash(), e.getMessage(), e);
                throw new CompletionException("Failed to save recipe", e);
            }
        }, executor);
    }

    @Override
    public CompletableFuture<Boolean> existsByUrlKey(String urlKey) {
        DocumentReference docRef = firestore.collection(COLLECTION_NAME).document(urlKey);
        ApiFuture<DocumentSnapshot> future = docRef.get();

        return CompletableFuture.supplyAsync(() -> {
            try {
                DocumentSnapshot documentSnapshot = future.get();
                return documentSnapshot.exists();
            } catch (Exception e) {
                log.error("Error checking existence for URL key {}: {}", urlKey, e.getMessage(), e);
                return false;
            }
        }, executor);
    }

    @Override
    public CompletableFuture<Void> deleteByUrlKey(String urlKey) {
        log.debug("Deleting recipe for URL key: {}", urlKey);

        DocumentReference docRef = firestore.collection(COLLECTION_NAME).document(urlKey);
        ApiFuture<WriteResult> future = docRef.delete();

        return CompletableFuture.supplyAsync(() -> {
            try {
                future.get();
                log.debug("Successfully deleted recipe for URL key: {}", urlKey);
                return null;
            } catch (Exception e) {
                log.error("Error deleting recipe for URL key {}: {}", urlKey, e.getMessage(), e);
                throw new CompletionException("Failed to delete recipe", e);
            }
        }, executor);
    }

    @Override
    public CompletableFuture<Long> count() {
        ApiFuture<com.google.cloud.firestore.QuerySnapshot> future = firestore.collection(COLLECTION_NAME).get();

        return CompletableFuture.supplyAsync(() -> {
            try {
                com.google.cloud.firestore.QuerySnapshot querySnapshot = future.get();
                return (long) querySnapshot.size();
            } catch (Exception e) {
                log.error("Error counting recipe documents: {}", e.getMessage(), e);
                return 0L;
            }
        }, executor);
    }
}