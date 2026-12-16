package net.shamansoft.cookbook.entitlement;

import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.shamansoft.cookbook.entitlement.FirestoreRecipeSaveBilling.Authorization;
import net.shamansoft.cookbook.entitlement.FirestoreRecipeSaveBilling.Disposition;
import net.shamansoft.cookbook.entitlement.FirestoreRecipeSaveBilling.EntryType;
import net.shamansoft.cookbook.entitlement.FirestoreRecipeSaveBilling.Funding;
import net.shamansoft.cookbook.exception.DatabaseUnavailableException;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Charges recipe saves per page through {@link FirestoreRecipeSaveBilling}. It replaces the
 * {@link CheckEntitlement} aspect on the recipe-creation POSTs, because the page key and the re-grab
 * outcome are only known inside the save.
 * <p>
 * Billing fails closed: when the reservation cannot be read or written, the save is refused with
 * {@link DatabaseUnavailableException} (HTTP 503). A denied page raises {@link EntitlementException}
 * (HTTP 429, same body as before). Like the aspect, it publishes the {@link EntitlementResult} for
 * {@link EntitlementResponseAdvice} to turn into {@code X-Quota-*} headers.
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class PageSaveBilling {

    private static final Operation OPERATION = Operation.RECIPE_EXTRACTION;

    private final FirestoreRecipeSaveBilling billing;
    private final EntitlementService entitlementService;
    private final EntitlementPlanConfig planConfig;
    private final MeterRegistry meterRegistry;

    /**
     * Reserves the page for this user. The tier comes from the Firebase claim on the current request,
     * otherwise from the profile, as with the aspect.
     *
     * @throws EntitlementAuthException     when no user is known
     * @throws EntitlementException         when free quota and purchased credits are exhausted
     * @throws DatabaseUnavailableException when billing state cannot be read or written
     */
    public PageSave begin(String userId, String pageKey) {
        if (userId == null || userId.isBlank()) {
            throw new EntitlementAuthException("userId not set — unauthenticated request reached a billed save");
        }
        UserTier tier = entitlementService.resolveTier(userId, requestTierHint());
        if (tier != UserTier.FREE) {
            // Paid tiers are unlimited and skip billing state entirely, as they skipped the quota check:
            // no reservation, no ledger entry, and a billing outage never refuses their saves.
            record(EntitlementOutcome.ALLOWED_PAID);
            publish(EntitlementResult.paid());
            return new PageSave(userId, pageKey, null);
        }
        long daily = planConfig.dailyLimit(tier, OPERATION);
        long monthly = planConfig.monthlyLimit(tier, OPERATION);

        Authorization authorization;
        try {
            authorization = billing.reserve(userId, pageKey, tier, daily, monthly)
                    .get(timeoutMs(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable("reserve", userId, e);
        } catch (ExecutionException | TimeoutException e) {
            throw unavailable("reserve", userId, e);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (RuntimeException e) {
            throw unavailable("reserve", userId, e);
        }

        if (authorization.disposition() == Disposition.DENIED) {
            record(EntitlementOutcome.DENIED_QUOTA);
            throw new EntitlementException(new EntitlementResult(
                    false, EntitlementOutcome.DENIED_QUOTA, 0, null, authorization.nextResetAt()));
        }
        PageSave save = new PageSave(userId, pageKey, authorization);
        EntitlementResult result = save.result(false);
        record(result.outcome());
        publish(result);
        return save;
    }

    private DatabaseUnavailableException unavailable(String step, String userId, Exception e) {
        Throwable cause = e instanceof ExecutionException && e.getCause() != null ? e.getCause() : e;
        log.error("Recipe billing {} failed for userId={}; refusing the save: {}", step, userId, cause.toString());
        record(EntitlementOutcome.CIRCUIT_OPEN);
        return new DatabaseUnavailableException("Recipe billing is temporarily unavailable", cause);
    }

    private long timeoutMs() {
        return planConfig.timeouts().billingTimeoutMs();
    }

    private static UserTier requestTierHint() {
        RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
        Object hint = attrs == null ? null : attrs.getAttribute("userTier", RequestAttributes.SCOPE_REQUEST);
        return hint instanceof UserTier tier ? tier : null;
    }

    private static void publish(EntitlementResult result) {
        RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
        if (attrs != null) {
            attrs.setAttribute(EntitlementAspect.ENTITLEMENT_RESULT_ATTR, result, RequestAttributes.SCOPE_REQUEST);
        }
    }

    private void record(EntitlementOutcome outcome) {
        meterRegistry.counter("entitlement.check", "operation", OPERATION.name(), "outcome", outcome.name())
                .increment();
    }

    /**
     * One page save in progress. A metered save (FREE tier, ACQUIRED or TAKEOVER) settles its reservation
     * once; an unmetered save (paid tier, no reservation) never settles.
     */
    public final class PageSave {
        private final String userId;
        private final String pageKey;
        private final Authorization authorization;
        private boolean settled;

        private PageSave(String userId, String pageKey, Authorization authorization) {
            this.userId = userId;
            this.pageKey = pageKey;
            this.authorization = authorization;
        }

        /** Whether this save holds a reservation that it must settle. */
        public boolean holder() {
            return authorization != null && authorization.disposition() != Disposition.JOIN;
        }

        /** Confirmed page success: the reserved unit is spent. */
        public void spend() {
            settle(EntryType.SPEND);
        }

        /** Definitive failure, or an unchanged re-grab: the reserved unit is returned. */
        public void release() {
            if (settle(EntryType.RELEASE)) {
                publish(result(true));
            }
        }

        /**
         * Settles once. A failure is logged and the reservation is kept: it expires and is taken over by
         * the next request for the page, so the save result still reaches the user.
         */
        private boolean settle(EntryType type) {
            if (!holder() || settled) {
                return false;
            }
            settled = true;
            try {
                billing.settle(userId, pageKey, authorization.reservation().opId(), type)
                        .get(timeoutMs(), TimeUnit.MILLISECONDS);
                return true;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                log.warn("Recipe billing settle {} interrupted for userId={}; reservation kept", type, userId);
            } catch (Exception e) {
                Throwable cause = e instanceof ExecutionException && e.getCause() != null ? e.getCause() : e;
                log.warn("Recipe billing settle {} failed for userId={}; reservation kept until it expires: {}",
                        type, userId, cause.toString());
            }
            return false;
        }

        /** The entitlement result for the response headers, before or after a release. */
        EntitlementResult result(boolean released) {
            if (authorization == null) {
                return EntitlementResult.paid();
            }
            Funding funding = authorization.reservation().funding();
            RecipeSaveQuota quota = authorization.quota();
            if (funding == Funding.UNLIMITED || quota == null) {
                return EntitlementResult.paid();
            }
            boolean returned = released && authorization.disposition() != Disposition.JOIN;
            if (funding == Funding.FREE) {
                RecipeSaveQuota now = returned
                        ? new RecipeSaveQuota(quota.dailyLimit(), Math.max(0, quota.dailyUsed() - 1),
                        quota.monthlyLimit(), Math.max(0, quota.monthlyUsed() - 1), quota.purchasedBalance())
                        : quota;
                return new EntitlementResult(true, EntitlementOutcome.ALLOWED_FREE_QUOTA,
                        (int) now.usableFreeToday(), null, authorization.nextResetAt());
            }
            long credits = quota.purchasedBalance() + (returned ? 1 : 0);
            return new EntitlementResult(true, EntitlementOutcome.ALLOWED_CREDIT,
                    (int) quota.usableFreeToday(), (int) credits, authorization.nextResetAt());
        }
    }
}
