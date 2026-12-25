package net.shamansoft.cookbook.entitlement;

import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.shamansoft.cookbook.entitlement.FirestoreRecipeSaveBilling.Authorization;
import net.shamansoft.cookbook.entitlement.FirestoreRecipeSaveBilling.EntryType;
import net.shamansoft.cookbook.entitlement.FirestoreRecipeSaveBilling.Funding;
import net.shamansoft.cookbook.exception.DatabaseUnavailableException;
import net.shamansoft.cookbook.exception.SaveInProgressException;
import net.shamansoft.cookbook.usage.SaveEvent;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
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
 * <p>
 * PRO and ENTERPRISE skip billing entirely. A FREE request that finds the page's reservation open waits
 * for it to settle and then reserves again; it never saves alongside the holder.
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
    private final Clock clock;

    /** Pauses between reservation reads while waiting for another save of the page; replaceable in tests. */
    Sleeper sleeper = Thread::sleep;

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

        // A request for a page whose reservation is open does not save: it waits for the holder to settle
        // (or for the reservation to expire) and then starts over from reserve, like a client retry. The
        // re-grab rule then makes it free when the holder's files are unchanged and recent.
        int pollMs = planConfig.timeouts().joinPollIntervalMs();
        Instant deadline = clock.instant().plusMillis(planConfig.timeouts().joinWaitTimeoutMs());
        while (true) {
            Authorization authorization = reserve(userId, pageKey, tier, daily, monthly);
            switch (authorization.disposition()) {
                case DENIED -> {
                    record(EntitlementOutcome.DENIED_QUOTA);
                    throw new EntitlementException(new EntitlementResult(
                            false, EntitlementOutcome.DENIED_QUOTA, 0, null, authorization.nextResetAt()));
                }
                case ACQUIRED, TAKEOVER -> {
                    PageSave save = new PageSave(userId, pageKey, authorization);
                    EntitlementResult result = save.result(false);
                    record(result.outcome());
                    publish(result);
                    return save;
                }
                case JOIN -> awaitSettlement(userId, pageKey, pollMs, deadline);
            }
        }
    }

    private Authorization reserve(String userId, String pageKey, UserTier tier, long daily, long monthly) {
        try {
            return billing.reserve(userId, pageKey, tier, daily, monthly).get(timeoutMs(), TimeUnit.MILLISECONDS);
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
    }

    /**
     * Polls the open reservation until it is settled (deleted) or expired. The whole wait of a request,
     * across repeated JOINs, ends at {@code deadline} ({@code join-wait-ms} after the first reserve): every
     * pause and read is cut to the time left.
     *
     * @throws DatabaseUnavailableException when it is still open at the deadline
     */
    private void awaitSettlement(String userId, String pageKey, int pollMs, Instant deadline) {
        while (true) {
            long leftMs = Duration.between(clock.instant(), deadline).toMillis();
            if (leftMs <= 0) {
                break;
            }
            try {
                sleeper.sleep(Math.min(pollMs, leftMs));
                leftMs = Duration.between(clock.instant(), deadline).toMillis();
                if (leftMs <= 0) {
                    break;
                }
                Optional<FirestoreRecipeSaveBilling.Reservation> open = billing.findReservation(userId, pageKey)
                        .get(Math.min(timeoutMs(), leftMs), TimeUnit.MILLISECONDS);
                if (open.isEmpty() || !open.get().expiresAt().isAfter(clock.instant())) {
                    return;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw unavailable("wait", userId, e);
            } catch (TimeoutException e) {
                if (!clock.instant().isBefore(deadline)) {
                    break;
                }
                throw unavailable("wait", userId, e);
            } catch (ExecutionException | RuntimeException e) {
                throw unavailable("wait", userId, e);
            }
        }
        // Contention, not a billing failure: one WARN, no ERROR line, still counted and refused with 503.
        log.warn("Another save of this page for userId={} is still running; refusing this one", userId);
        record(EntitlementOutcome.BILLING_UNAVAILABLE);
        throw new SaveInProgressException("Another save of this page is still running");
    }

    private DatabaseUnavailableException unavailable(String step, String userId, Exception e) {
        Throwable cause = e instanceof ExecutionException && e.getCause() != null ? e.getCause() : e;
        log.error("Recipe billing {} failed for userId={}; refusing the save: {}", step, userId, cause.toString());
        record(EntitlementOutcome.BILLING_UNAVAILABLE);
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

        /**
         * When the reservation was first authorized (kept by a takeover), or null for an unmetered save. A
         * file that storage modified less than {@code RecipePageSaver.PREVIOUS_SAVE_MARGIN} (5 s) before this
         * time, or later, is treated as written under this reservation, not by a previous save.
         */
        public java.time.Instant authorizedAt() {
            return authorization == null ? null : authorization.reservation().authorizedAt();
        }

        /** Whether this save holds a reservation that it must settle. */
        public boolean holder() {
            return authorization != null;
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
                SaveEvent.current().time(SaveEvent.Step.SETTLE,
                        () -> billing.settle(userId, pageKey, authorization.reservation().opId(), type)
                                .get(timeoutMs(), TimeUnit.MILLISECONDS));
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
            if (funding == Funding.FREE) {
                RecipeSaveQuota now = released
                        ? new RecipeSaveQuota(quota.dailyLimit(), Math.max(0, quota.dailyUsed() - 1),
                        quota.monthlyLimit(), Math.max(0, quota.monthlyUsed() - 1), quota.purchasedBalance())
                        : quota;
                return new EntitlementResult(true, EntitlementOutcome.ALLOWED_FREE_QUOTA,
                        (int) now.usableFreeToday(), null, authorization.nextResetAt());
            }
            long credits = quota.purchasedBalance() + (released ? 1 : 0);
            return new EntitlementResult(true, EntitlementOutcome.ALLOWED_CREDIT,
                    (int) quota.usableFreeToday(), (int) credits, authorization.nextResetAt());
        }
    }

    @FunctionalInterface
    interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }
}
