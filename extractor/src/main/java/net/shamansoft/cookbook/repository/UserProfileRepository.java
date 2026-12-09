package net.shamansoft.cookbook.repository;

import net.shamansoft.cookbook.repository.firestore.model.UserProfile;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * Repository interface for user profile data access.
 * Provides async operations for CRUD operations on user profiles.
 */
public interface UserProfileRepository {

    /**
     * Find user profile by userId
     *
     * @param userId Firebase UID
     * @return CompletableFuture containing Optional of UserProfile
     */
    CompletableFuture<Optional<UserProfile>> findByUserId(String userId);

    /**
     * Save user profile (create or update)
     *
     * @param profile UserProfile to save
     * @return CompletableFuture containing the saved UserProfile
     */
    CompletableFuture<UserProfile> save(UserProfile profile);

    /**
     * Update user profile with partial data
     * Useful for OAuth token updates without loading full profile
     *
     * @param userId  Firebase UID
     * @param updates Map of fields to update
     * @return CompletableFuture that completes when update is done
     */
    CompletableFuture<Void> update(String userId, Map<String, Object> updates);

    /**
     * Atomically apply a partial update to an existing profile, or create the profile from
     * {@code initialProfile} when no document exists yet.
     * <p>
     * An existing document is never replaced: only the keys in {@code updates} are written, so
     * server-owned fields (tier, credits, storage, OAuth tokens, createdAt) are preserved.
     * Creation never overwrites a document created concurrently by another writer.
     *
     * @param userId         Firebase UID
     * @param updates        top-level fields to write on an existing profile (must not be empty)
     * @param initialProfile profile to create when none exists
     * @return CompletableFuture containing the profile as stored after the write
     */
    CompletableFuture<UserProfile> updateOrCreate(String userId, Map<String, Object> updates,
                                                  UserProfile initialProfile);

    /**
     * Check if user profile exists
     *
     * @param userId Firebase UID
     * @return CompletableFuture containing true if profile exists, false otherwise
     */
    CompletableFuture<Boolean> existsByUserId(String userId);
}
