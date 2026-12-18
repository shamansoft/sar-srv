package net.shamansoft.cookbook.entitlement;

import com.google.cloud.Timestamp;
import com.google.cloud.firestore.DocumentReference;
import com.google.cloud.firestore.DocumentSnapshot;
import com.google.cloud.firestore.FieldValue;
import com.google.cloud.firestore.Firestore;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Repository;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.Map;
import java.util.OptionalInt;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

@Repository
@Primary
@RequiredArgsConstructor
@Slf4j
public class FirestoreEntitlementRepository implements EntitlementRepository {

    private static final String QUOTA_COLLECTION = "quota_windows";
    private static final String USERS_COLLECTION = "users";
    static final DateTimeFormatter WINDOW_KEY_FORMAT =
            DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC);
    private final Firestore firestore;
    private final EntitlementPlanConfig planConfig;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    @PreDestroy
    public void shutdown() {
        executor.shutdown();
    }

    /**
     * Atomically checks and increments the quota counter for the given user/operation/window.
     *
     * Per RFC §2.3: TimeoutException is NOT caught here — it propagates to the service
     * which maps it to CIRCUIT_OPEN. This is intentional (no .exceptionally).
     */
    @Override
    public CompletableFuture<QuotaWindow> checkAndIncrement(
            String userId, Operation operation, Instant windowStart, int limit) {
        String windowKey = WINDOW_KEY_FORMAT.format(windowStart);
        Instant resetAt = windowStart.plus(Duration.ofDays(1));
        Instant expireAt = resetAt.plus(Duration.ofDays(2));
        DocumentReference docRef = quotaWindow(firestore, userId, operation, windowKey);

        return CompletableFuture.supplyAsync(() -> {
            try {
                return firestore.runTransaction(tx -> {
                    DocumentSnapshot snapshot = tx.get(docRef).get();
                    int currentCount = 0;
                    if (snapshot.exists()) {
                        Long stored = snapshot.getLong("count");
                        currentCount = stored != null ? stored.intValue() : 0;
                    }
                    boolean withinLimit = limit < 0 || currentCount < limit;
                    int newCount = withinLimit ? currentCount + 1 : currentCount;

                    // No write on the deny path: the quota window document already exists and has been
                    // counted to its limit. We intentionally skip tx.set() to avoid unnecessary writes.
                    //
                    // TTL invariant: expireAt = resetAt + 2 days. Firestore auto-deletes expired documents
                    // well after the quota window resets at midnight UTC, so a TTL-deleted document will
                    // never be mistaken for a fresh window within the same quota day.
                    if (withinLimit) {
                        Map<String, Object> data = new HashMap<>();
                        data.put("userId", userId);
                        data.put("operation", operation.name());
                        data.put("windowKey", windowKey);
                        data.put("count", newCount);
                        data.put("limit", limit);
                        data.put("resetAt", Timestamp.ofTimeSecondsAndNanos(
                                resetAt.getEpochSecond(), resetAt.getNano()));
                        data.put("expireAt", Timestamp.ofTimeSecondsAndNanos(
                                expireAt.getEpochSecond(), expireAt.getNano()));
                        tx.set(docRef, data);
                    }

                    return new QuotaWindow(userId, operation, windowKey, newCount, limit, resetAt, withinLimit);
                }).get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("checkAndIncrement interrupted for userId=" + userId, e);
            } catch (ExecutionException e) {
                log.error("checkAndIncrement Firestore error for userId={}, operation={}: {}",
                        userId, operation, e.getMessage());
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                throw new RuntimeException("checkAndIncrement failed for userId=" + userId, cause);
            }
        }, executor).orTimeout(planConfig.timeouts().incrementMs(), TimeUnit.MILLISECONDS);
    }

    static DocumentReference quotaWindow(Firestore firestore, String userId, Operation operation, String windowKey) {
        return firestore.collection(QUOTA_COLLECTION).document(userId + "::" + operation.name() + "::" + windowKey);
    }

    /**
     * Atomically deducts one credit from users/{userId}.
     *
     * Per RFC §2.3: timeout maps to OptionalInt.empty() (fail-safe, not CIRCUIT_OPEN).
     * .exceptionally handles TimeoutException from orTimeout.
     */
    @Override
    public CompletableFuture<OptionalInt> deductCredit(String userId) {
        DocumentReference docRef = firestore.collection(USERS_COLLECTION).document(userId);

        return CompletableFuture.supplyAsync(() -> {
            try {
                return firestore.runTransaction(tx -> {
                    DocumentSnapshot snapshot = tx.get(docRef).get();
                    if (!snapshot.exists()) {
                        return OptionalInt.empty();
                    }
                    Long credits = snapshot.getLong("credits");
                    if (credits == null || credits <= 0) {
                        return OptionalInt.empty();
                    }
                    tx.update(docRef, "credits", FieldValue.increment(-1));
                    return OptionalInt.of((int) (credits - 1));
                }).get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                log.warn("deductCredit interrupted for userId={}", userId);
                return OptionalInt.empty();
            } catch (ExecutionException e) {
                log.warn("deductCredit Firestore error for userId={}: {}", userId, e.getMessage());
                return OptionalInt.empty();
            }
        }, executor).orTimeout(planConfig.timeouts().incrementMs(), TimeUnit.MILLISECONDS)
                .exceptionally(ex -> {
                    log.warn("deductCredit timeout or error for userId={}: {}", userId, ex.getMessage());
                    return OptionalInt.empty();
                });
    }
}
