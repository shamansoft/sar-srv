package net.shamansoft.cookbook.repository;

import com.google.cloud.Timestamp;
import com.google.cloud.firestore.DocumentSnapshot;
import lombok.extern.slf4j.Slf4j;
import net.shamansoft.cookbook.entitlement.UserTier;
import net.shamansoft.cookbook.repository.firestore.model.StorageEntity;
import net.shamansoft.cookbook.repository.firestore.model.StoredRecipe;
import net.shamansoft.cookbook.repository.firestore.model.UserProfile;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;

@Slf4j
@Component
public class Transformer {

    public StoredRecipe documentToRecipeCache(DocumentSnapshot document) {
        return StoredRecipe.builder()
                .contentHash(document.getId())
                .sourceUrl(document.getString("sourceUrl"))
                .recipesJson(document.getString("recipesJson"))
                .isValid(Boolean.TRUE.equals(document.getBoolean("valid")))
                .createdAt(toInstant(document.get("createdAt")))
                .lastUpdatedAt(toInstant(document.get("lastUpdatedAt")))
                .pageFingerprint(document.getString("pageFingerprint"))
                .extractedAt(toInstant(document.get("extractedAt")))
                .version(Optional.ofNullable(document.getLong("version")).orElse(0L))
                .build();
    }

    public Instant toInstant(Object timestamp) {
        switch (timestamp) {
            case null -> {
                return null;
            }
            case com.google.cloud.Timestamp timestamp1 -> {
                return timestamp1.toSqlTimestamp().toInstant();
            }
            case java.sql.Timestamp timestamp1 -> {
                return timestamp1.toInstant();
            }
            case Instant instant -> {
                return instant;
            }
            case Long l -> {
                return Instant.ofEpochMilli(l);
            }
            case String s -> {
                return Instant.parse(s);
            }
            case Map map1 -> {
                @SuppressWarnings("unchecked")
                Map<String, Object> map = (Map<String, Object>) timestamp;
                if (map.containsKey("epochSecond") && map.containsKey("nano")) {
                    long epochSecond = ((Number) map.get("epochSecond")).longValue();
                    int nano = ((Number) map.get("nano")).intValue();
                    return Instant.ofEpochSecond(epochSecond, nano);
                }
            }
            default -> {
            }
        }
        log.warn("Unknown timestamp type: {}, value: {}", timestamp.getClass().getName(), timestamp);
        return null;
    }

    /**
     * Convert Firestore DocumentSnapshot to UserProfile entity
     */
    public UserProfile documentToUserProfile(DocumentSnapshot document) {
        // Extract storage entity if present
        StorageEntity storage = null;
        Object storageData = document.get("storage");
        if (storageData instanceof Map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> storageMap = (Map<String, Object>) storageData;
            storage = StorageEntity.builder()
                    .type((String) storageMap.get("type"))
                    .connected(Boolean.TRUE.equals(storageMap.get("connected")))
                    .accessToken((String) storageMap.get("accessToken"))
                    .refreshToken((String) storageMap.get("refreshToken"))
                    .expiresAt((Timestamp) storageMap.get("expiresAt"))
                    .connectedAt((Timestamp) storageMap.get("connectedAt"))
                    .folderId((String) storageMap.get("folderId"))
                    .folderName((String) storageMap.get("folderName"))
                    .build();
        }

        String tierStr = document.getString("tier");
        UserTier tier = null;
        if (tierStr != null) {
            try {
                tier = UserTier.valueOf(tierStr);
            } catch (IllegalArgumentException e) {
                log.warn("Unknown tier value '{}' in Firestore for userId={}", tierStr, document.getId());
            }
        }
        Long creditsLong = document.getLong("credits");
        int credits = creditsLong != null ? creditsLong.intValue() : 0;

        return UserProfile.builder()
                .uid(document.getId())
                .userId(document.getString("userId"))
                .email(document.getString("email"))
                .displayName(document.getString("displayName"))
                .createdAt(document.getTimestamp("createdAt"))
                .updatedAt(document.getTimestamp("updatedAt"))
                .googleOAuthToken(document.getString("googleOAuthToken"))
                .googleRefreshToken(document.getString("googleRefreshToken"))
                .tokenExpiresAt(document.getTimestamp("tokenExpiresAt"))
                .storage(storage)
                .tier(tier)
                .credits(credits)
                .build();
    }
}
