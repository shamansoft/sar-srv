package net.shamansoft.cookbook.entitlement;

import com.google.cloud.firestore.DocumentReference;
import com.google.cloud.firestore.Firestore;
import com.google.cloud.firestore.FirestoreOptions;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.testcontainers.containers.FirestoreEmulatorContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static net.shamansoft.cookbook.entitlement.FirestoreRecipeSaveBilling.Disposition.ACQUIRED;
import static net.shamansoft.cookbook.entitlement.FirestoreRecipeSaveBilling.Disposition.DENIED;
import static net.shamansoft.cookbook.entitlement.FirestoreRecipeSaveBilling.Disposition.REPLAY;
import static net.shamansoft.cookbook.entitlement.FirestoreRecipeSaveBilling.Funding.FREE;
import static net.shamansoft.cookbook.entitlement.FirestoreRecipeSaveBilling.Funding.PURCHASED;
import static net.shamansoft.cookbook.entitlement.FirestoreRecipeSaveBilling.Funding.UNLIMITED;
import static net.shamansoft.cookbook.entitlement.FirestoreRecipeSaveBilling.State.COMPLETED;
import static net.shamansoft.cookbook.entitlement.FirestoreRecipeSaveBilling.State.RELEASED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers
class FirestoreRecipeSaveBillingIntegrationTest {
    @Container
    static final FirestoreEmulatorContainer emulator = new FirestoreEmulatorContainer(
            DockerImageName.parse("gcr.io/google.com/cloudsdktool/google-cloud-cli:emulators"));

    private static Firestore firestore;
    private String userId;
    private FirestoreRecipeSaveBilling billing;

    @BeforeAll
    static void openFirestore() {
        firestore = FirestoreOptions.newBuilder()
                .setProjectId("recipe-save-billing-test")
                .setEmulatorHost(emulator.getEmulatorEndpoint())
                .build()
                .getService();
    }

    @AfterAll
    static void closeFirestore() throws Exception {
        if (firestore != null) {
            firestore.close();
        }
    }

    @BeforeEach
    void setUp() {
        userId = UUID.randomUUID().toString();
        billing = billingAt("2026-06-30T23:59:00Z");
    }

    @Test
    void usesFreeQuotaFirstAndReusesTheExistingDailyCounter() throws Exception {
        window("20260630").set(Map.of("count", 1L)).get();
        account().set(Map.of("availableCredits", 5L)).get();

        assertThat(reserve(UUID.randomUUID(), 2, 10).reservation().funding()).isEqualTo(FREE);
        assertThat(reserve(UUID.randomUUID(), 2, 10).reservation().funding()).isEqualTo(PURCHASED);

        assertThat(count("20260630")).isEqualTo(2);
        assertThat(count("202606")).isEqualTo(1);
        assertThat(balance()).isEqualTo(4);
    }

    @Test
    void deniesOnMonthlyExhaustionAndCanRetryAfterReset() throws Exception {
        window("202606").set(Map.of("count", 1L)).get();
        UUID saveId = UUID.randomUUID();

        var denied = reserve(saveId, 2, 1);
        assertThat(denied.disposition()).isEqualTo(DENIED);
        assertThat(denied.nextResetAt()).isEqualTo(Instant.parse("2026-07-01T00:00:00Z"));
        assertThat(count("20260630")).isNull();

        billing = billingAt("2026-07-01T00:00:00Z");
        assertThat(reserve(saveId, 2, 1).disposition()).isEqualTo(ACQUIRED);
        assertThat(count("20260701")).isEqualTo(1);
        assertThat(count("202607")).isEqualTo(1);
    }

    @Test
    void monthlyOverflowUsesPurchasedCreditWithoutChangingQuota() throws Exception {
        account().set(Map.of("availableCredits", 5L)).get();
        window("202606").set(Map.of("count", 10L)).get();

        assertThat(reserve(UUID.randomUUID(), 2, 10).reservation().funding()).isEqualTo(PURCHASED);
        assertThat(count("20260630")).isNull();
        assertThat(count("202606")).isEqualTo(10);
        assertThat(balance()).isEqualTo(4);
    }

    @Test
    void onlyOneConcurrentSaveCanReserveTheLastPurchasedCredit() throws Exception {
        account().set(Map.of("availableCredits", 1L)).get();
        var first = billing.reserve(userId, UUID.randomUUID(), "first page", UserTier.FREE, 0, 10);
        var second = billing.reserve(userId, UUID.randomUUID(), "second page", UserTier.FREE, 0, 10);

        assertThat(List.of(first.get().disposition(), second.get().disposition()))
                .containsExactlyInAnyOrder(ACQUIRED, DENIED);
        assertThat(balance()).isZero();
    }

    @Test
    void sameIdSharesOneReservationAcrossConcurrentAttempts() throws Exception {
        UUID saveId = UUID.randomUUID();
        var first = billing.reserve(userId, saveId, "page", UserTier.FREE, 2, 10);
        var second = billing.reserve(userId, saveId, "page", UserTier.FREE, 2, 10);

        assertThat(List.of(first.get().disposition(), second.get().disposition()))
                .containsExactlyInAnyOrder(ACQUIRED, REPLAY);
        assertThat(count("20260630")).isEqualTo(1);
        assertThat(count("202606")).isEqualTo(1);
        assertThatThrownBy(() -> billing.reserve(userId, saveId, "different page", UserTier.FREE, 2, 10).get())
                .hasRootCauseMessage("Save ID already belongs to a different page request");

        billing.settle(userId, saveId, COMPLETED).get();
        billing = billingAt("2026-07-01T00:01:00Z");
        assertThat(reserve(saveId, 2, 10).reservation().state()).isEqualTo(COMPLETED);
        assertThat(billing.settle(userId, saveId, COMPLETED).get().state()).isEqualTo(COMPLETED);
        assertThatThrownBy(() -> billing.settle(userId, saveId, RELEASED).get())
                .hasRootCauseMessage("Recipe save already settled differently");
        assertThat(count("202607")).isNull();
    }

    @Test
    void releaseAfterDailyResetReturnsOnlyTheStillActiveMonthlyAllowance() throws Exception {
        billing = billingAt("2026-06-29T23:59:00Z");
        UUID saveId = UUID.randomUUID();
        reserve(saveId, 2, 10);

        billing = billingAt("2026-06-30T00:01:00Z");
        billing.settle(userId, saveId, RELEASED).get();
        billing.settle(userId, saveId, RELEASED).get();
        assertThat(count("20260629")).isEqualTo(1);
        assertThat(count("20260630")).isNull();
        assertThat(count("202606")).isZero();
    }

    @Test
    void releaseAfterMonthlyResetLeavesNewQuotaWindowsIntact() throws Exception {
        UUID expired = UUID.randomUUID();
        reserve(expired, 2, 10);

        billing = billingAt("2026-07-01T00:01:00Z");
        reserve(UUID.randomUUID(), 2, 10);
        billing.settle(userId, expired, RELEASED).get();

        assertThat(count("20260701")).isEqualTo(1);
        assertThat(count("202607")).isEqualTo(1);
    }

    @Test
    void releasingPurchasedReservationTwiceRestoresOnlyOneCredit() throws Exception {
        UUID saveId = UUID.randomUUID();
        account().set(Map.of("availableCredits", 1L)).get();
        assertThat(reserve(saveId, 0, 10).reservation().funding()).isEqualTo(PURCHASED);

        billing.settle(userId, saveId, RELEASED).get();
        billing.settle(userId, saveId, RELEASED).get();

        assertThat(balance()).isEqualTo(1);
        assertThat(reserve(saveId, 0, 10).reservation().state()).isEqualTo(RELEASED);
    }

    @ParameterizedTest
    @EnumSource(value = UserTier.class, names = {"PRO", "ENTERPRISE"})
    void paidPlansKeepUnlimitedSaves(UserTier tier) throws Exception {
        account().set(Map.of("availableCredits", 5L)).get();
        UUID saveId = UUID.randomUUID();

        assertThat(billing.reserve(userId, saveId, "page", tier, -1, -1).get().reservation().funding())
                .isEqualTo(UNLIMITED);
        billing.settle(userId, saveId, COMPLETED).get();
        assertThat(balance()).isEqualTo(5);
        assertThat(count("20260630")).isNull();
        assertThat(count("202606")).isNull();
    }

    private FirestoreRecipeSaveBilling.Authorization reserve(UUID saveId, long daily, long monthly) throws Exception {
        return billing.reserve(userId, saveId, "page", UserTier.FREE, daily, monthly).get();
    }

    private static FirestoreRecipeSaveBilling billingAt(String time) {
        return new FirestoreRecipeSaveBilling(firestore, Clock.fixed(Instant.parse(time), ZoneOffset.UTC));
    }

    private DocumentReference account() {
        return firestore.collection("billing_accounts").document(userId);
    }

    private DocumentReference window(String key) {
        return firestore.collection("quota_windows").document(userId + "::RECIPE_EXTRACTION::" + key);
    }

    private Long count(String key) throws Exception {
        return window(key).get().get().getLong("count");
    }

    private Long balance() throws Exception {
        return account().get().get().getLong("availableCredits");
    }
}
