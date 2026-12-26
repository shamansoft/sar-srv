package net.shamansoft.cookbook.entitlement;

import lombok.RequiredArgsConstructor;
import net.shamansoft.cookbook.dto.UserQuotaResponse;
import net.shamansoft.cookbook.entitlement.FirestoreRecipeSaveBilling.AccountUsage;
import net.shamansoft.cookbook.exception.DatabaseUnavailableException;
import org.springframework.stereotype.Service;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Reads what the user has left to save with. It never charges or changes billing state. */
@Service
@RequiredArgsConstructor
public class UserQuotaService {

    private static final Operation OPERATION = Operation.RECIPE_EXTRACTION;

    private final FirestoreRecipeSaveBilling billing;
    private final EntitlementService entitlementService;
    private final EntitlementPlanConfig planConfig;

    /**
     * @param tierHint tier from the Firebase claim, or null to read it from the profile, as for a save
     * @throws DatabaseUnavailableException when billing state cannot be read
     */
    public UserQuotaResponse quota(String userId, UserTier tierHint) {
        UserTier tier = entitlementService.resolveTier(userId, tierHint);
        boolean free = tier == UserTier.FREE;
        AccountUsage usage = read(userId, free ? planConfig.dailyLimit(tier, OPERATION) : 0,
                free ? planConfig.monthlyLimit(tier, OPERATION) : 0);
        RecipeSaveQuota quota = usage.quota();
        var credits = new UserQuotaResponse.Credits(
                quota.purchasedBalance(), usage.creditsTotal(), usage.lastPurchasedAt());
        if (!free) {
            return new UserQuotaResponse(tier, null, null, credits);
        }
        return new UserQuotaResponse(tier,
                new UserQuotaResponse.Window(
                        quota.usableFreeToday(), quota.dailyLimit(), usage.periods().dayResetsAt()),
                new UserQuotaResponse.Window(
                        quota.remainingFreeThisMonth(), quota.monthlyLimit(), usage.periods().monthResetsAt()),
                credits);
    }

    private AccountUsage read(String userId, long dailyLimit, long monthlyLimit) {
        try {
            return billing.readUsage(userId, dailyLimit, monthlyLimit)
                    .get(planConfig.timeouts().billingTimeoutMs(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DatabaseUnavailableException("Quota is temporarily unavailable", e);
        } catch (ExecutionException e) {
            throw new DatabaseUnavailableException("Quota is temporarily unavailable", e.getCause());
        } catch (TimeoutException e) {
            throw new DatabaseUnavailableException("Quota is temporarily unavailable", e);
        }
    }
}
