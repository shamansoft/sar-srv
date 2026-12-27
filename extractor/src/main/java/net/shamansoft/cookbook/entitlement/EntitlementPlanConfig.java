package net.shamansoft.cookbook.entitlement;

import jakarta.annotation.PostConstruct;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.Map;

/**
 * Configuration properties for entitlement plans.
 * Registered via @EnableConfigurationProperties in EntitlementConfig.
 *
 * Validates on startup that every UserTier × Operation pair has an explicit
 * config entry — turns silent zero-quota into a loud startup failure.
 */
@ConfigurationProperties(prefix = "entitlement")
public record EntitlementPlanConfig(
        Map<UserTier, Map<Operation, PlanLimit>> plans,
        Timeouts timeouts
) {

    /**
     * @param daily   limit per UTC day (-1 = unlimited, PRO/ENTERPRISE only for recipe extraction)
     * @param monthly limit per UTC calendar month (-1 = unlimited, PRO/ENTERPRISE only); required for
     *                {@link Operation#RECIPE_EXTRACTION}, unused by other operations
     */
    public record PlanLimit(int daily, Integer monthly) {}

    /**
     * @param checkMs     profile load (read)
     * @param incrementMs legacy quota transactions ({@code checkAndIncrement}, {@code deductCredit})
     * @param billingMs   recipe-save billing transactions (reserve and settle) and the {@code GET /v1/user/quota}
     *                    read; a timeout refuses the save or the read with 503. Defaults to {@value #DEFAULT_BILLING_MS} ms when not configured.
     * @param joinWaitMs  how long a request for a page whose reservation is open waits for it to settle
     *                    before answering 503 (default {@value #DEFAULT_JOIN_WAIT_MS} ms)
     * @param joinPollMs  how often that request reads the reservation (default {@value #DEFAULT_JOIN_POLL_MS} ms)
     */
    public record Timeouts(int checkMs, int incrementMs, Integer billingMs, Integer joinWaitMs, Integer joinPollMs) {
        public static final int DEFAULT_BILLING_MS = 3000;
        public static final int DEFAULT_JOIN_WAIT_MS = 60_000;
        public static final int DEFAULT_JOIN_POLL_MS = 1000;

        public int billingTimeoutMs() {
            return billingMs == null ? DEFAULT_BILLING_MS : billingMs;
        }

        public int joinWaitTimeoutMs() {
            return joinWaitMs == null ? DEFAULT_JOIN_WAIT_MS : joinWaitMs;
        }

        public int joinPollIntervalMs() {
            return joinPollMs == null || joinPollMs <= 0 ? DEFAULT_JOIN_POLL_MS : joinPollMs;
        }
    }

    /**
     * Returns the daily limit for the given tier and operation.
     * Returns 0 if the combination is not configured (should not happen after startup validation).
     *
     * @param tier      the user's tier
     * @param operation the operation to check
     * @return daily limit (-1 for unlimited, 0 if missing config)
     */
    public int dailyLimit(UserTier tier, Operation operation) {
        if (plans == null) return 0;
        Map<Operation, PlanLimit> tierPlans = plans.get(tier);
        if (tierPlans == null) return 0;
        PlanLimit limit = tierPlans.get(operation);
        return limit == null ? 0 : limit.daily();
    }

    /**
     * Returns the monthly limit for the given tier and operation: -1 (unlimited) when not configured.
     * Startup validation requires it for {@link Operation#RECIPE_EXTRACTION}, and requires a nonnegative
     * value for FREE there; -1 = unlimited applies to PRO/ENTERPRISE only.
     */
    public int monthlyLimit(UserTier tier, Operation operation) {
        if (plans == null || plans.get(tier) == null) return -1;
        PlanLimit limit = plans.get(tier).get(operation);
        return limit == null || limit.monthly() == null ? -1 : limit.monthly();
    }

    /**
     * Validates that every UserTier × Operation pair has an explicit config entry.
     * Throws IllegalStateException on startup if any combination is missing.
     */
    @PostConstruct
    public void validate() {
        for (UserTier tier : UserTier.values()) {
            for (Operation op : Operation.values()) {
                Map<Operation, PlanLimit> tierPlans = plans == null ? null : plans.get(tier);
                if (tierPlans == null || !tierPlans.containsKey(op)) {
                    throw new IllegalStateException(
                            "Missing entitlement configuration for tier=" + tier +
                            " operation=" + op +
                            ". Add an entry under entitlement.plans." + tier + "." + op);
                }
                if (op == Operation.RECIPE_EXTRACTION && tierPlans.get(op).monthly() == null) {
                    throw new IllegalStateException(
                            "Missing monthly limit for tier=" + tier + " operation=" + op +
                            ". Add entitlement.plans." + tier + "." + op + ".monthly");
                }
                // FREE recipe saves are metered per page; the billing store has no unlimited free quota.
                if (tier == UserTier.FREE && op == Operation.RECIPE_EXTRACTION
                        && (tierPlans.get(op).daily() < 0 || tierPlans.get(op).monthly() < 0)) {
                    throw new IllegalStateException(
                            "FREE " + op + " daily and monthly limits must be nonnegative "
                                    + "(-1 = unlimited is for PRO/ENTERPRISE only)");
                }
            }
        }
    }
}
