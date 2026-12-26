package net.shamansoft.cookbook.entitlement;

import com.google.api.core.ApiFutures;
import com.google.api.core.SettableApiFuture;
import net.shamansoft.cookbook.dto.UserQuotaResponse;
import net.shamansoft.cookbook.entitlement.FirestoreRecipeSaveBilling.AccountUsage;
import net.shamansoft.cookbook.exception.DatabaseUnavailableException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.EnumMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class UserQuotaServiceTest {
    private static final String USER = "user-1";
    private static final UtcQuotaPeriods PERIODS = UtcQuotaPeriods.at(Instant.parse("2026-12-31T12:00:00Z"));
    private static final Instant NEW_YEAR = Instant.parse("2027-01-01T00:00:00Z");
    private static final Instant BOUGHT = Instant.parse("2026-12-20T18:04:00Z");

    private final FirestoreRecipeSaveBilling billing = mock(FirestoreRecipeSaveBilling.class);
    private final EntitlementService entitlementService = mock(EntitlementService.class);
    private UserQuotaService service;

    @BeforeEach
    void setUp() {
        Map<UserTier, Map<Operation, EntitlementPlanConfig.PlanLimit>> plans = new EnumMap<>(UserTier.class);
        for (UserTier tier : UserTier.values()) {
            int daily = tier == UserTier.FREE ? 2 : -1;
            int monthly = tier == UserTier.FREE ? 10 : -1;
            plans.put(tier, Map.of(Operation.RECIPE_EXTRACTION, new EntitlementPlanConfig.PlanLimit(daily, monthly)));
        }
        service = new UserQuotaService(billing, entitlementService,
                new EntitlementPlanConfig(plans, new EntitlementPlanConfig.Timeouts(500, 1000, 50, null, null)));
        when(entitlementService.resolveTier(anyString(), any())).thenReturn(UserTier.FREE);
    }

    private void usage(RecipeSaveQuota quota, Long total, Instant purchasedAt) {
        when(billing.readUsage(anyString(), anyLong(), anyLong())).thenReturn(
                ApiFutures.immediateFuture(new AccountUsage(quota, PERIODS, total, purchasedAt)));
    }

    @Test
    void showsWhatIsLeftOfEachFreeWindowAndTheCredits() {
        usage(new RecipeSaveQuota(2, 1, 10, 4, 3), 5L, BOUGHT);

        assertThat(service.quota(USER, null)).isEqualTo(new UserQuotaResponse(UserTier.FREE,
                new UserQuotaResponse.Window(1, 2, NEW_YEAR),
                new UserQuotaResponse.Window(6, 10, NEW_YEAR),
                new UserQuotaResponse.Credits(3, 5L, BOUGHT)));
    }

    @Test
    void todayNeverShowsMoreThanIsLeftThisMonth() {
        usage(new RecipeSaveQuota(2, 0, 10, 9, 0), null, null);
        assertThat(service.quota(USER, null).day().available()).isEqualTo(1);

        usage(new RecipeSaveQuota(2, 0, 10, 10, 0), null, null);
        assertThat(service.quota(USER, null).day().available()).isZero();
    }

    @Test
    void unlimitedTiersHaveNoWindowsButKeepTheirCredits() {
        when(entitlementService.resolveTier(USER, UserTier.PRO)).thenReturn(UserTier.PRO);
        usage(new RecipeSaveQuota(0, 0, 0, 0, 3), 5L, BOUGHT);

        assertThat(service.quota(USER, UserTier.PRO)).isEqualTo(new UserQuotaResponse(UserTier.PRO, null, null,
                new UserQuotaResponse.Credits(3, 5L, BOUGHT)));
    }

    @Test
    void aFailedOrSlowReadIsReportedAsUnavailable() {
        when(billing.readUsage(anyString(), anyLong(), anyLong()))
                .thenReturn(ApiFutures.immediateFailedFuture(new IllegalStateException("down")));
        assertThatThrownBy(() -> service.quota(USER, null)).isInstanceOf(DatabaseUnavailableException.class);

        when(billing.readUsage(anyString(), anyLong(), anyLong())).thenReturn(SettableApiFuture.create());
        assertThatThrownBy(() -> service.quota(USER, null)).isInstanceOf(DatabaseUnavailableException.class);
    }
}
