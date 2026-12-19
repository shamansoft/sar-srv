package net.shamansoft.cookbook.entitlement;

import com.google.cloud.firestore.DocumentReference;
import com.google.cloud.firestore.DocumentSnapshot;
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
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static net.shamansoft.cookbook.entitlement.FirestoreRecipeSaveBilling.Disposition.ACQUIRED;
import static net.shamansoft.cookbook.entitlement.FirestoreRecipeSaveBilling.Disposition.DENIED;
import static net.shamansoft.cookbook.entitlement.FirestoreRecipeSaveBilling.Disposition.JOIN;
import static net.shamansoft.cookbook.entitlement.FirestoreRecipeSaveBilling.Disposition.TAKEOVER;
import static net.shamansoft.cookbook.entitlement.FirestoreRecipeSaveBilling.EntryType.RELEASE;
import static net.shamansoft.cookbook.entitlement.FirestoreRecipeSaveBilling.EntryType.SPEND;
import static net.shamansoft.cookbook.entitlement.FirestoreRecipeSaveBilling.Funding.FREE;
import static net.shamansoft.cookbook.entitlement.FirestoreRecipeSaveBilling.Funding.PURCHASED;
import static net.shamansoft.cookbook.entitlement.FirestoreRecipeSaveBilling.Funding.UNLIMITED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers
class FirestoreRecipeSaveBillingIntegrationTest {
    @Container
    static final FirestoreEmulatorContainer emulator = new FirestoreEmulatorContainer(
            DockerImageName.parse("gcr.io/google.com/cloudsdktool/google-cloud-cli:emulators"));

    private static Firestore firestore;
    private String userId;
    private String page;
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
        page = newPageKey();
        billing = billingAt("2026-06-30T23:59:00Z");
    }

    @Test
    void usesFreeQuotaFirstAndReusesTheExistingDailyCounter() throws Exception {
        window("20260630").set(Map.of("count", 1L)).get();
        account().set(Map.of("availableCredits", 5L)).get();

        var free = reserve(newPageKey(), 2, 10);
        assertThat(free.reservation().funding()).isEqualTo(FREE);
        assertThat(free.quota().usableFreeToday()).isZero();
        assertThat(free.quota().remainingFreeThisMonth()).isEqualTo(9);
        assertThat(free.quota().purchasedBalance()).isEqualTo(5);
        assertThat(free.nextResetAt()).isEqualTo(Instant.parse("2026-07-01T00:00:00Z"));
        var purchased = reserve(newPageKey(), 2, 10);
        assertThat(purchased.reservation().funding()).isEqualTo(PURCHASED);
        assertThat(purchased.quota().purchasedBalance()).isEqualTo(4);

        assertThat(count("20260630")).isEqualTo(2);
        assertThat(count("202606")).isEqualTo(1);
        assertThat(balance()).isEqualTo(4);
    }

    @Test
    void deniesOnMonthlyExhaustionAndCanRetryAfterReset() throws Exception {
        window("202606").set(Map.of("count", 1L)).get();

        var denied = reserve(page, 2, 1);
        assertThat(denied.disposition()).isEqualTo(DENIED);
        assertThat(denied.nextResetAt()).isEqualTo(Instant.parse("2026-07-01T00:00:00Z"));
        assertThat(count("20260630")).isNull();
        assertThat(reservation(page).exists()).isFalse();

        billing = billingAt("2026-07-01T00:00:00Z");
        assertThat(reserve(page, 2, 1).disposition()).isEqualTo(ACQUIRED);
        assertThat(count("20260701")).isEqualTo(1);
        assertThat(count("202607")).isEqualTo(1);
    }

    @Test
    void dailyExhaustionShowsTheNextDailyResetWhileMonthlyQuotaRemains() throws Exception {
        window("20260630").set(Map.of("count", 2L)).get();

        var denied = reserve(page, 2, 10);
        assertThat(denied.disposition()).isEqualTo(DENIED);
        assertThat(denied.nextResetAt()).isEqualTo(Instant.parse("2026-07-01T00:00:00Z"));

        billing = billingAt("2026-06-29T12:00:00Z");
        window("20260629").set(Map.of("count", 2L)).get();
        assertThat(reserve(newPageKey(), 2, 10).nextResetAt()).isEqualTo(Instant.parse("2026-06-30T00:00:00Z"));
        assertThat(count("202606")).isNull();
    }

    @Test
    void monthlyOverflowUsesPurchasedCreditWithoutChangingQuota() throws Exception {
        account().set(Map.of("availableCredits", 5L)).get();
        window("202606").set(Map.of("count", 10L)).get();

        assertThat(reserve(page, 2, 10).reservation().funding()).isEqualTo(PURCHASED);
        assertThat(count("20260630")).isNull();
        assertThat(count("202606")).isEqualTo(10);
        assertThat(balance()).isEqualTo(4);
    }

    @Test
    void onlyOneConcurrentSaveCanReserveTheLastPurchasedCredit() throws Exception {
        account().set(Map.of("availableCredits", 1L)).get();
        var first = billing.reserve(userId, newPageKey(), UserTier.FREE, 0, 10);
        var second = billing.reserve(userId, newPageKey(), UserTier.FREE, 0, 10);

        assertThat(List.of(first.get().disposition(), second.get().disposition()))
                .containsExactlyInAnyOrder(ACQUIRED, DENIED);
        assertThat(balance()).isZero();
    }

    @Test
    void concurrentRequestsForTheSamePageShareOneReservation() throws Exception {
        var first = billing.reserve(userId, page, UserTier.FREE, 2, 10);
        var second = billing.reserve(userId, page, UserTier.FREE, 2, 10);

        var results = List.of(first.get(), second.get());
        assertThat(results).extracting(FirestoreRecipeSaveBilling.Authorization::disposition)
                .containsExactlyInAnyOrder(ACQUIRED, JOIN);
        assertThat(results.get(0).reservation().opId()).isEqualTo(results.get(1).reservation().opId());
        assertThat(count("20260630")).isEqualTo(1);
        assertThat(count("202606")).isEqualTo(1);
    }

    @Test
    void joinsAnOpenReservationWithoutChargingAgain() throws Exception {
        account().set(Map.of("availableCredits", 2L)).get();
        var acquired = reserve(page, 0, 10);
        assertThat(acquired.reservation().expiresAt()).isEqualTo(Instant.parse("2026-07-01T00:14:00Z"));

        billing = billingAt("2026-07-01T00:13:59Z");
        var joined = reserve(page, 0, 10);

        assertThat(joined.disposition()).isEqualTo(JOIN);
        assertThat(joined.reservation()).isEqualTo(acquired.reservation());
        assertThat(balance()).isEqualTo(1);
    }

    @Test
    void takesOverAnExpiredReservationWithTheSameFundingAndNoNewCharge() throws Exception {
        var acquired = reserve(page, 2, 10);

        billing = billingAt("2026-07-01T00:14:00Z");
        var taken = reserve(page, 2, 10);

        assertThat(taken.disposition()).isEqualTo(TAKEOVER);
        assertThat(taken.reservation().funding()).isEqualTo(FREE);
        assertThat(taken.reservation().authorizedAt()).isEqualTo(acquired.reservation().authorizedAt());
        assertThat(taken.reservation().expiresAt()).isEqualTo(Instant.parse("2026-07-01T00:29:00Z"));
        assertThat(taken.reservation().opId()).isNotEqualTo(acquired.reservation().opId());
        assertThat(count("20260630")).isEqualTo(1);
        assertThat(count("202606")).isEqualTo(1);
        assertThat(count("20260701")).isNull();
        assertThat(count("202607")).isNull();

        UUID stale = acquired.reservation().opId();
        assertThatThrownBy(() -> billing.settle(userId, page, stale, SPEND).get())
                .hasRootCauseMessage("Recipe save reservation belongs to another operation");
        assertThat(billing.settle(userId, page, taken.reservation().opId(), SPEND).get().funding())
                .isEqualTo(FREE);
    }

    @Test
    void concurrentRequestsForAnExpiredReservationGiveOneTakeover() throws Exception {
        UUID original = reserve(page, 2, 10).reservation().opId();

        billing = billingAt("2026-07-01T00:14:00Z");
        var first = billing.reserve(userId, page, UserTier.FREE, 2, 10);
        var second = billing.reserve(userId, page, UserTier.FREE, 2, 10);

        var results = List.of(first.get(), second.get());
        assertThat(results).extracting(FirestoreRecipeSaveBilling.Authorization::disposition)
                .containsExactlyInAnyOrder(TAKEOVER, JOIN);
        assertThat(results.get(0).reservation().opId())
                .isEqualTo(results.get(1).reservation().opId())
                .isNotEqualTo(original);
        assertThat(count("20260630")).isEqualTo(1);
        assertThat(count("202606")).isEqualTo(1);
        assertThat(count("20260701")).isNull();
        assertThat(count("202607")).isNull();
    }

    @Test
    void staleSettleRacingATakeoverLetsExactlyOneWin() throws Exception {
        for (int round = 0; round < 5; round++) {
            String racedPage = newPageKey();
            billing = billingAt("2026-06-30T23:59:00Z");
            UUID stale = reserve(racedPage, 100, 100).reservation().opId();

            billing = billingAt("2026-07-01T00:14:00Z");
            var settle = billing.settle(userId, racedPage, stale, SPEND);
            var takeover = billing.reserve(userId, racedPage, UserTier.FREE, 100, 100);

            boolean settled;
            try {
                settle.get();
                settled = true;
            } catch (java.util.concurrent.ExecutionException e) {
                assertThat(e).hasRootCauseMessage("Recipe save reservation belongs to another operation");
                settled = false;
            }
            var disposition = takeover.get().disposition();
            // The settle wins and the reserve starts a new save, or the takeover wins and the settle fails.
            assertThat(settled).isNotEqualTo(disposition == TAKEOVER);
            assertThat(ledger(stale).exists()).isEqualTo(settled);
            if (settled) {
                assertThat(disposition).isEqualTo(ACQUIRED);
            }
        }
    }

    @Test
    void settleWritesOneLedgerEntryDeletesTheReservationAndIsIdempotent() throws Exception {
        account().set(Map.of("availableCredits", 1L)).get();
        UUID opId = reserve(page, 0, 10).reservation().opId();

        billing = billingAt("2026-07-01T00:01:00Z");
        var settled = billing.settle(userId, page, opId, SPEND).get();
        assertThat(settled).isEqualTo(new FirestoreRecipeSaveBilling.Settlement(SPEND, PURCHASED, 1));
        assertThat(reservation(page).exists()).isFalse();

        DocumentSnapshot entry = ledger(opId);
        assertThat(entry.getData()).containsOnlyKeys("type", "funding", "amount", "authorizedAt", "settledAt");
        assertThat(entry.getString("type")).isEqualTo("SPEND");
        assertThat(entry.getTimestamp("settledAt").toDate().toInstant())
                .isEqualTo(Instant.parse("2026-07-01T00:01:00Z"));

        assertThat(billing.settle(userId, page, opId, SPEND).get()).isEqualTo(settled);
        assertThat(balance()).isZero();
        assertThatThrownBy(() -> billing.settle(userId, page, opId, RELEASE).get())
                .hasRootCauseMessage("Recipe save already settled differently");
        assertThat(balance()).isZero();
    }

    @Test
    void freeLedgerEntryKeepsTheQuotaWindowIdsAndNoPageData() throws Exception {
        var acquired = reserve(page, 2, 10);
        assertThat(reservation(page).getData())
                .containsOnlyKeys("funding", "state", "opId", "authorizedAt", "expiresAt", "dayWindow", "monthWindow");

        billing.settle(userId, page, acquired.reservation().opId(), RELEASE).get();

        assertThat(ledger(acquired.reservation().opId()).getData())
                .containsEntry("type", "RELEASE")
                .containsEntry("funding", "FREE")
                .containsEntry("amount", 1L)
                .containsEntry("dayWindow", "20260630")
                .containsEntry("monthWindow", "202606");
        assertThat(count("20260630")).isZero();
        assertThat(count("202606")).isZero();
    }

    @Test
    void aSettledPageCanBeReservedAgainUnderANewOperation() throws Exception {
        UUID first = reserve(page, 2, 10).reservation().opId();
        billing.settle(userId, page, first, SPEND).get();

        var again = reserve(page, 2, 10);
        assertThat(again.disposition()).isEqualTo(ACQUIRED);
        assertThat(again.reservation().opId()).isNotEqualTo(first);
        assertThat(count("20260630")).isEqualTo(2);
    }

    @Test
    void settlingAMissingReservationFails() {
        assertThatThrownBy(() -> billing.settle(userId, page, UUID.randomUUID(), SPEND).get())
                .hasRootCauseMessage("Recipe save reservation is missing");
    }

    @Test
    void rejectsKeysThatAreNotPageHashes() {
        assertThatThrownBy(() -> billing.reserve(userId, "https://example.com/recipe", UserTier.FREE, 2, 10))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void releaseAfterDailyResetReturnsOnlyTheStillActiveMonthlyAllowance() throws Exception {
        billing = billingAt("2026-06-29T23:59:00Z");
        UUID opId = reserve(page, 2, 10).reservation().opId();

        billing = billingAt("2026-06-30T00:01:00Z");
        billing.settle(userId, page, opId, RELEASE).get();
        billing.settle(userId, page, opId, RELEASE).get();
        assertThat(count("20260629")).isEqualTo(1);
        assertThat(count("20260630")).isNull();
        assertThat(count("202606")).isZero();
    }

    @Test
    void releaseAfterMonthlyResetLeavesNewQuotaWindowsIntact() throws Exception {
        UUID expired = reserve(page, 2, 10).reservation().opId();

        billing = billingAt("2026-07-01T00:01:00Z");
        reserve(newPageKey(), 2, 10);
        billing.settle(userId, page, expired, RELEASE).get();

        assertThat(count("20260630")).isEqualTo(1);
        assertThat(count("202606")).isEqualTo(1);
        assertThat(count("20260701")).isEqualTo(1);
        assertThat(count("202607")).isEqualTo(1);
    }

    @Test
    void releasingPurchasedReservationTwiceRestoresOnlyOneCredit() throws Exception {
        account().set(Map.of("availableCredits", 1L)).get();
        var acquired = reserve(page, 0, 10);
        assertThat(acquired.reservation().funding()).isEqualTo(PURCHASED);
        assertThat(balance()).isZero();

        UUID opId = acquired.reservation().opId();
        billing.settle(userId, page, opId, RELEASE).get();
        billing.settle(userId, page, opId, RELEASE).get();

        assertThat(balance()).isEqualTo(1);
        assertThat(reservation(page).exists()).isFalse();
    }

    @ParameterizedTest
    @EnumSource(value = UserTier.class, names = {"PRO", "ENTERPRISE"})
    void paidPlansKeepUnlimitedSaves(UserTier tier) throws Exception {
        account().set(Map.of("availableCredits", 5L)).get();

        var acquired = billing.reserve(userId, page, tier, -1, -1).get();
        assertThat(acquired.reservation().funding()).isEqualTo(UNLIMITED);
        assertThat(billing.settle(userId, page, acquired.reservation().opId(), SPEND).get().amount()).isZero();
        assertThat(balance()).isEqualTo(5);
        assertThat(count("20260630")).isNull();
        assertThat(count("202606")).isNull();
    }

    private FirestoreRecipeSaveBilling.Authorization reserve(String pageKey, long daily, long monthly)
            throws Exception {
        return billing.reserve(userId, pageKey, UserTier.FREE, daily, monthly).get();
    }

    private static String newPageKey() {
        byte[] bytes = new byte[32];
        ThreadLocalRandom.current().nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    private static FirestoreRecipeSaveBilling billingAt(String time) {
        return new FirestoreRecipeSaveBilling(firestore, Clock.fixed(Instant.parse(time), ZoneOffset.UTC));
    }

    private DocumentReference account() {
        return firestore.collection("billing_accounts").document(userId);
    }

    private DocumentSnapshot reservation(String pageKey) throws Exception {
        return account().collection("recipe_saves").document(pageKey).get().get();
    }

    private DocumentSnapshot ledger(UUID opId) throws Exception {
        return account().collection("ledger").document(opId.toString()).get().get();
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
