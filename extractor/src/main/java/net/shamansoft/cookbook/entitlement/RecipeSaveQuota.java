package net.shamansoft.cookbook.entitlement;

import java.time.Instant;

/** Account-wide quota inputs for one save, using counts from the current UTC windows. */
public record RecipeSaveQuota(
        long dailyLimit,
        long dailyUsed,
        long monthlyLimit,
        long monthlyUsed,
        long purchasedBalance
) {
    public RecipeSaveQuota {
        if (dailyLimit < 0 || dailyUsed < 0 || monthlyLimit < 0 || monthlyUsed < 0 || purchasedBalance < 0) {
            throw new IllegalArgumentException("Quota limits, counts and balance must be nonnegative");
        }
    }

    public long usableFreeToday() {
        return Math.min(Math.max(0, dailyLimit - dailyUsed), remainingFreeThisMonth());
    }

    public long remainingFreeThisMonth() {
        return Math.max(0, monthlyLimit - monthlyUsed);
    }

    /** Returns the reset of the monthly window when exhausted, or the daily window otherwise. */
    public Instant nextResetAt(UtcQuotaPeriods periods) {
        return remainingFreeThisMonth() == 0 ? periods.monthResetsAt() : periods.dayResetsAt();
    }

    /** Chooses how to fund one page using this quota snapshot. */
    public Funding funding() {
        if (usableFreeToday() > 0) {
            return Funding.FREE;
        }
        return purchasedBalance > 0 ? Funding.PURCHASED : Funding.DENIED;
    }

    public enum Funding {
        /** Increment both free usage counts by one. */
        FREE,
        /** Decrement the purchased balance by one. */
        PURCHASED,
        /** Apply no change. */
        DENIED
    }
}
