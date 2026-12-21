package net.shamansoft.cookbook.entitlement;

import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.shamansoft.cookbook.aot.JsonBindingHints;
import net.shamansoft.cookbook.repository.UserProfileRepository;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.OptionalInt;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

// Registered for reflection since the entitlement feature (#77) as a precaution; no Jackson or
// Firestore object-mapping path uses them today. Kept so moving them out of reflect-config.json
// drops nothing.
@JsonBindingHints({EntitlementResult.class, QuotaWindow.class, Operation.class, UserTier.class,
        EntitlementOutcome.class})
@Service
@Slf4j
@RequiredArgsConstructor
public class EntitlementService {

    private final EntitlementRepository entitlementRepository;
    private final UserProfileRepository userProfileRepository;
    private final EntitlementPlanConfig planConfig;
    private final MeterRegistry meterRegistry;
    private final Clock clock;

    /**
     * Check entitlement for the given user and operation.
     *
     * @param userId    the user identifier
     * @param tierHint  tier from JWT claim (null triggers profile load for FREE users)
     * @param operation the operation being requested
     * @return EntitlementResult indicating whether the operation is allowed
     */
    public EntitlementResult check(String userId, UserTier tierHint, Operation operation) {
        // Step 1-2: Determine tier (skip profile load if tier hint provided)
        UserTier tier = resolveTier(userId, tierHint);

        // Step 3: Paid users skip quota entirely
        if (tier != UserTier.FREE) {
            record(operation, EntitlementOutcome.ALLOWED_PAID);
            return EntitlementResult.paid();
        }

        // Step 4: FREE tier — check and increment quota
        int limit = planConfig.dailyLimit(tier, operation);
        Instant windowStart = clock.instant().truncatedTo(ChronoUnit.DAYS);

        QuotaWindow window;
        try {
            window = entitlementRepository.checkAndIncrement(userId, operation, windowStart, limit).get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Quota check interrupted for userId={}, operation={}; failing open", userId, operation);
            record(operation, EntitlementOutcome.CIRCUIT_OPEN);
            return EntitlementResult.circuitOpen();
        } catch (ExecutionException e) {
            log.warn("Quota check failed for userId={}, operation={}; failing open (CIRCUIT_OPEN): {}",
                    userId, operation, e.getCause() != null ? e.getCause().getMessage() : e.getMessage());
            record(operation, EntitlementOutcome.CIRCUIT_OPEN);
            return EntitlementResult.circuitOpen();
        }

        // Step 5: Within daily quota
        if (window.withinLimit()) {
            int remaining = limit < 0 ? -1 : limit - window.count();
            record(operation, EntitlementOutcome.ALLOWED_FREE_QUOTA);
            return new EntitlementResult(true, EntitlementOutcome.ALLOWED_FREE_QUOTA, remaining, null, window.resetAt());
        }

        // Step 6: Quota exhausted — try credits fast-path
        // Note: profile.credits() read will be added in Task 8 when UserProfile gains the credits field.
        // For now, deductCredit() atomically checks and deducts, returning OptionalInt.of(remaining) if successful.
        OptionalInt creditResult = OptionalInt.empty();
        try {
            creditResult = entitlementRepository.deductCredit(userId).get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Credit deduction interrupted for userId={}", userId);
        } catch (ExecutionException e) {
            log.warn("Credit deduction failed for userId={}: {}", userId,
                    e.getCause() != null ? e.getCause().getMessage() : e.getMessage());
        }

        if (creditResult.isPresent()) {
            record(operation, EntitlementOutcome.ALLOWED_CREDIT);
            return new EntitlementResult(true, EntitlementOutcome.ALLOWED_CREDIT, 0, creditResult.getAsInt(), window.resetAt());
        } else {
            record(operation, EntitlementOutcome.DENIED_QUOTA);
            return new EntitlementResult(false, EntitlementOutcome.DENIED_QUOTA, 0, null, window.resetAt());
        }
    }

    /**
     * The tier from the Firebase claim when present, otherwise from the user's profile (FREE when the
     * profile is missing or cannot be read in time).
     */
    public UserTier resolveTier(String userId, UserTier tierHint) {
        return tierHint != null ? tierHint : loadTierFromProfile(userId);
    }

    /**
     * Load user tier from profile. Defaults to FREE on empty profile or timeout.
     */
    private UserTier loadTierFromProfile(String userId) {
        try {
            return userProfileRepository.findByUserId(userId)
                    .orTimeout(planConfig.timeouts().checkMs(), TimeUnit.MILLISECONDS)
                    .get()
                    .map(profile -> profile.tier() != null ? profile.tier() : UserTier.FREE)
                    .orElse(UserTier.FREE);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Profile load interrupted for userId={}; defaulting to FREE", userId);
            return UserTier.FREE;
        } catch (Exception e) {
            log.warn("Failed to load tier from profile for userId={}; defaulting to FREE: {}", userId, e.getMessage());
            return UserTier.FREE;
        }
    }

    private void record(Operation operation, EntitlementOutcome outcome) {
        meterRegistry.counter("entitlement.check",
                        "operation", operation.name(),
                        "outcome", outcome.name())
                .increment();
    }
}
