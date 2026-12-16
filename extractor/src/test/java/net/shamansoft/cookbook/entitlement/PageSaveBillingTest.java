package net.shamansoft.cookbook.entitlement;

import com.google.api.core.ApiFutures;
import com.google.api.core.SettableApiFuture;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import net.shamansoft.cookbook.entitlement.FirestoreRecipeSaveBilling.Authorization;
import net.shamansoft.cookbook.entitlement.FirestoreRecipeSaveBilling.Disposition;
import net.shamansoft.cookbook.entitlement.FirestoreRecipeSaveBilling.EntryType;
import net.shamansoft.cookbook.entitlement.FirestoreRecipeSaveBilling.Funding;
import net.shamansoft.cookbook.entitlement.FirestoreRecipeSaveBilling.Reservation;
import net.shamansoft.cookbook.entitlement.FirestoreRecipeSaveBilling.Settlement;
import net.shamansoft.cookbook.entitlement.FirestoreRecipeSaveBilling.State;
import net.shamansoft.cookbook.exception.DatabaseUnavailableException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.time.Instant;
import java.util.EnumMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PageSaveBillingTest {
    private static final String USER = "user-1";
    private static final String PAGE = "0123456789abcdef".repeat(4);
    private static final Instant RESET = Instant.parse("2026-12-16T00:00:00Z");
    private static final UUID OP = UUID.randomUUID();

    private final FirestoreRecipeSaveBilling store = mock(FirestoreRecipeSaveBilling.class);
    private final EntitlementService entitlementService = mock(EntitlementService.class);
    private PageSaveBilling billing;
    private MockHttpServletRequest request;

    @BeforeEach
    void setUp() {
        Map<UserTier, Map<Operation, EntitlementPlanConfig.PlanLimit>> plans = new EnumMap<>(UserTier.class);
        for (UserTier tier : UserTier.values()) {
            Map<Operation, EntitlementPlanConfig.PlanLimit> ops = new EnumMap<>(Operation.class);
            boolean free = tier == UserTier.FREE;
            ops.put(Operation.RECIPE_EXTRACTION, new EntitlementPlanConfig.PlanLimit(free ? 2 : -1, free ? 10 : -1));
            ops.put(Operation.YOUTUBE_EXTRACTION, new EntitlementPlanConfig.PlanLimit(free ? 1 : -1, null));
            plans.put(tier, ops);
        }
        billing = new PageSaveBilling(store, entitlementService,
                new EntitlementPlanConfig(plans, new EntitlementPlanConfig.Timeouts(500, 1000, 100)),
                new SimpleMeterRegistry());
        request = new MockHttpServletRequest();
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        when(entitlementService.resolveTier(anyString(), any())).thenReturn(UserTier.FREE);
        when(store.settle(anyString(), anyString(), any(), any()))
                .thenReturn(ApiFutures.immediateFuture(new Settlement(EntryType.SPEND, Funding.FREE, 1)));
    }

    @AfterEach
    void tearDown() {
        RequestContextHolder.resetRequestAttributes();
    }

    private static Authorization auth(Disposition disposition, Funding funding, RecipeSaveQuota quota) {
        Reservation reservation = disposition == Disposition.DENIED ? null
                : new Reservation(funding, State.RESERVED, OP, Instant.EPOCH, Instant.EPOCH);
        return new Authorization(disposition, reservation, quota == null ? null : RESET, quota);
    }

    private void reserveReturns(Authorization authorization) {
        when(store.reserve(anyString(), anyString(), any(), anyLong(), anyLong()))
                .thenReturn(ApiFutures.immediateFuture(authorization));
    }

    private EntitlementResult published() {
        return (EntitlementResult) request.getAttribute(EntitlementAspect.ENTITLEMENT_RESULT_ATTR);
    }

    @Test
    void freeSaveReservesWithTheFreeLimitsAndSpendsOnSuccess() {
        reserveReturns(auth(Disposition.ACQUIRED, Funding.FREE, new RecipeSaveQuota(2, 1, 10, 1, 0)));

        var save = billing.begin(USER, PAGE);
        save.spend();
        save.release();

        verify(store).reserve(USER, PAGE, UserTier.FREE, 2, 10);
        verify(store, times(1)).settle(USER, PAGE, OP, EntryType.SPEND);
        verify(store, never()).settle(USER, PAGE, OP, EntryType.RELEASE);
        assertThat(published()).isEqualTo(
                new EntitlementResult(true, EntitlementOutcome.ALLOWED_FREE_QUOTA, 1, null, RESET));
    }

    @Test
    void releaseReturnsTheUnitInTheHeaders() {
        reserveReturns(auth(Disposition.ACQUIRED, Funding.FREE, new RecipeSaveQuota(2, 2, 10, 2, 0)));

        var save = billing.begin(USER, PAGE);
        assertThat(published().remainingQuota()).isZero();
        save.release();

        verify(store).settle(USER, PAGE, OP, EntryType.RELEASE);
        assertThat(published().remainingQuota()).isEqualTo(1);
    }

    @Test
    void purchasedFundingReportsCreditsAndReleaseReturnsOne() {
        reserveReturns(auth(Disposition.ACQUIRED, Funding.PURCHASED, new RecipeSaveQuota(2, 2, 10, 5, 3)));

        var save = billing.begin(USER, PAGE);
        assertThat(published()).isEqualTo(
                new EntitlementResult(true, EntitlementOutcome.ALLOWED_CREDIT, 0, 3, RESET));
        save.release();
        assertThat(published().remainingCredits()).isEqualTo(4);
    }

    @Test
    void deniedRaisesTheQuotaExceededResult() {
        reserveReturns(auth(Disposition.DENIED, null, new RecipeSaveQuota(2, 2, 10, 2, 0)));

        assertThatThrownBy(() -> billing.begin(USER, PAGE))
                .isInstanceOfSatisfying(EntitlementException.class, e -> assertThat(e.getResult()).isEqualTo(
                        new EntitlementResult(false, EntitlementOutcome.DENIED_QUOTA, 0, null, RESET)));
        verify(store, never()).settle(any(), any(), any(), any());
    }

    @Test
    void joinNeverSettles() {
        reserveReturns(auth(Disposition.JOIN, Funding.FREE, new RecipeSaveQuota(2, 1, 10, 1, 0)));

        var save = billing.begin(USER, PAGE);
        assertThat(save.holder()).isFalse();
        save.spend();
        save.release();

        verify(store, never()).settle(any(), any(), any(), any());
    }

    @Test
    void takeoverSettlesWithItsOperationId() {
        reserveReturns(auth(Disposition.TAKEOVER, Funding.FREE, new RecipeSaveQuota(2, 1, 10, 1, 0)));

        var save = billing.begin(USER, PAGE);
        assertThat(save.holder()).isTrue();
        save.spend();

        verify(store).settle(USER, PAGE, OP, EntryType.SPEND);
    }

    @Test
    void paidTierFromTheClaimSkipsBillingEntirely() {
        request.setAttribute("userTier", UserTier.PRO);
        when(entitlementService.resolveTier(USER, UserTier.PRO)).thenReturn(UserTier.PRO);
        when(store.reserve(anyString(), anyString(), any(), anyLong(), anyLong()))
                .thenReturn(ApiFutures.immediateFailedFuture(new IllegalStateException("billing down")));

        var save = billing.begin(USER, PAGE);
        assertThat(save.holder()).isFalse();
        save.spend();
        save.release();

        verify(store, never()).reserve(any(), any(), any(), anyLong(), anyLong());
        verify(store, never()).settle(any(), any(), any(), any());
        assertThat(published()).isEqualTo(EntitlementResult.paid());
    }

    @Test
    void failedReservationFailsClosed() {
        when(store.reserve(anyString(), anyString(), any(), anyLong(), anyLong()))
                .thenReturn(ApiFutures.immediateFailedFuture(new IllegalStateException("firestore down")));

        assertThatThrownBy(() -> billing.begin(USER, PAGE)).isInstanceOf(DatabaseUnavailableException.class);
        assertThat(published()).isNull();
    }

    @Test
    void reservationTimeoutFailsClosed() {
        when(store.reserve(anyString(), anyString(), any(), anyLong(), anyLong()))
                .thenReturn(SettableApiFuture.create());

        assertThatThrownBy(() -> billing.begin(USER, PAGE)).isInstanceOf(DatabaseUnavailableException.class);
    }

    @Test
    void synchronousStoreErrorFailsClosed() {
        when(store.reserve(anyString(), anyString(), any(), anyLong(), anyLong()))
                .thenThrow(new IllegalStateException("no channel"));

        assertThatThrownBy(() -> billing.begin(USER, PAGE)).isInstanceOf(DatabaseUnavailableException.class);
    }

    @Test
    void settleFailureIsSwallowedAndKeepsTheHeaders() {
        reserveReturns(auth(Disposition.ACQUIRED, Funding.FREE, new RecipeSaveQuota(2, 2, 10, 2, 0)));
        when(store.settle(anyString(), anyString(), any(), any()))
                .thenReturn(ApiFutures.immediateFailedFuture(new IllegalStateException("contention")));

        var save = billing.begin(USER, PAGE);
        save.release();

        assertThat(published().remainingQuota()).isZero();
    }

    @Test
    void missingUserIsUnauthenticated() {
        assertThatThrownBy(() -> billing.begin(" ", PAGE)).isInstanceOf(EntitlementAuthException.class);
    }

    @Test
    void billingUsesItsOwnTimeoutDefaultingTo3000Ms() {
        assertThat(new EntitlementPlanConfig.Timeouts(500, 1000, null).billingTimeoutMs()).isEqualTo(3000);
        assertThat(new EntitlementPlanConfig.Timeouts(500, 1000, 250).billingTimeoutMs()).isEqualTo(250);
    }

    @Test
    void aReserveSlowerThanTheLegacyIncrementTimeoutButWithinBillingMsSucceeds() {
        Map<UserTier, Map<Operation, EntitlementPlanConfig.PlanLimit>> plans = new EnumMap<>(UserTier.class);
        for (UserTier tier : UserTier.values()) {
            plans.put(tier, new EnumMap<>(Map.of(
                    Operation.RECIPE_EXTRACTION, new EntitlementPlanConfig.PlanLimit(2, 10),
                    Operation.YOUTUBE_EXTRACTION, new EntitlementPlanConfig.PlanLimit(1, null))));
        }
        billing = new PageSaveBilling(store, entitlementService,
                new EntitlementPlanConfig(plans, new EntitlementPlanConfig.Timeouts(500, 20, 2000)),
                new SimpleMeterRegistry());
        SettableApiFuture<Authorization> slow = SettableApiFuture.create();
        when(store.reserve(anyString(), anyString(), any(), anyLong(), anyLong())).thenReturn(slow);
        new Thread(() -> {
            try {
                Thread.sleep(200);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            slow.set(auth(Disposition.ACQUIRED, Funding.FREE, new RecipeSaveQuota(2, 1, 10, 1, 0)));
        }).start();

        assertThat(billing.begin(USER, PAGE).holder()).isTrue();
    }
}
