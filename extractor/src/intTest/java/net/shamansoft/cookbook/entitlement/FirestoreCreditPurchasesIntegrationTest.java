package net.shamansoft.cookbook.entitlement;

import com.google.api.core.ApiFuture;
import com.google.cloud.firestore.DocumentReference;
import com.google.cloud.firestore.Firestore;
import com.google.cloud.firestore.QueryDocumentSnapshot;
import net.shamansoft.cookbook.entitlement.CreditPurchase.Status;
import net.shamansoft.cookbook.entitlement.FirestoreCreditPurchases.PaymentAlreadyUsedException;
import net.shamansoft.cookbook.entitlement.PaymentProvider.PaymentResult;
import net.shamansoft.cookbook.support.FirestoreEmulator;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FirestoreCreditPurchasesIntegrationTest {
    private static final CreditPack FIVE = new CreditPack("credits_5", 5);
    private static final Instant STARTED = Instant.parse("2026-06-30T10:00:00Z");
    private static final Instant PAID_AT = Instant.parse("2026-06-30T10:05:00.123456Z");

    private static Firestore firestore;
    private final FirestoreCreditPurchases atStart = purchasesAt(STARTED);
    private final FirestoreCreditPurchases atPayment = purchasesAt(PAID_AT);
    private String userId;
    private String payment;

    @BeforeAll
    static void openFirestore() {
        firestore = FirestoreEmulator.client(FirestoreCreditPurchasesIntegrationTest.class);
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
        // A slash and a long value, as in some providers' tokens: neither may reach a document ID
        payment = "pay/" + UUID.randomUUID() + "x".repeat(1600);
    }

    @Test
    void aStartedPurchaseIsPendingAndAddsNothing() throws Exception {
        CreditPurchase started = start();

        assertThat(started).isEqualTo(new CreditPurchase(started.id(), userId, "test", FIVE,
                Status.PENDING, STARTED, null, null));
        assertThat(atStart.find(userId, started.id()).get()).contains(started);
        assertThat(account().get().get().exists()).isFalse();
        assertThat(ledger(userId)).isEmpty();
    }

    @Test
    void aPaidPurchaseAddsTheCreditsTheLedgerEntryAndTheDate() throws Exception {
        account().set(Map.of("availableCredits", 2L)).get();
        CreditPurchase started = start();

        CreditPurchase paid = pay(started);

        assertThat(paid).isEqualTo(new CreditPurchase(started.id(), userId, "test", FIVE,
                Status.PAID, STARTED, payment, PAID_AT));
        assertThat(atStart.find(userId, started.id()).get()).contains(paid);
        assertThat(balance(userId)).isEqualTo(7);
        assertThat(ledger(userId)).singleElement().satisfies(entry -> {
            assertThat(entry.getId()).isEqualTo(started.id().toString());
            assertThat(entry.getData()).containsOnlyKeys("type", "funding", "amount", "settledAt")
                    .containsEntry("type", "PURCHASE")
                    .containsEntry("funding", "PURCHASED")
                    .containsEntry("amount", 5L);
        });
        var usage = new FirestoreRecipeSaveBilling(firestore, Clock.systemUTC()).readUsage(userId, 2, 10).get();
        assertThat(usage.quota().purchasedBalance()).isEqualTo(7);
        assertThat(usage.lastPurchasedAt()).isEqualTo(PAID_AT);
    }

    @Test
    void aFirstPurchaseCreatesTheAccountAndItsCreditsPayForSaves() throws Exception {
        pay(start());
        var saves = new FirestoreRecipeSaveBilling(firestore, Clock.fixed(PAID_AT, ZoneOffset.UTC));

        var save = saves.reserve(userId, "a".repeat(64), UserTier.FREE, 0, 0).get();

        assertThat(save.reservation().funding()).isEqualTo(FirestoreRecipeSaveBilling.Funding.PURCHASED);
        assertThat(balance(userId)).isEqualTo(4);
    }

    @Test
    void thePaymentReportedAgainAddsNothing() throws Exception {
        CreditPurchase started = start();
        CreditPurchase paid = pay(started);

        assertThat(purchasesAt(PAID_AT.plusSeconds(60)).apply(userId, started.id(), paid(payment)).get())
                .isEqualTo(paid);

        assertThat(balance(userId)).isEqualTo(5);
        assertThat(ledger(userId)).hasSize(1);
    }

    @Test
    void concurrentReportsOfOnePaymentAddTheCreditsOnce() throws Exception {
        CreditPurchase started = start();

        List<ApiFuture<CreditPurchase>> reports = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            reports.add(atPayment.apply(userId, started.id(), paid(payment)));
        }

        for (ApiFuture<CreditPurchase> report : reports) {
            assertThat(report.get().status()).isEqualTo(Status.PAID);
        }
        assertThat(balance(userId)).isEqualTo(5);
        assertThat(ledger(userId)).hasSize(1);
    }

    @Test
    void onePaymentCannotPayForAnotherPurchaseOrAnotherUser() throws Exception {
        pay(start());
        CreditPurchase second = start();
        String stranger = UUID.randomUUID().toString();
        CreditPurchase theirs = atStart.create(stranger, "test", FIVE).get();

        assertThatThrownBy(() -> pay(second)).isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(PaymentAlreadyUsedException.class);
        assertThatThrownBy(() -> atPayment.apply(stranger, theirs.id(), paid(payment)).get())
                .isInstanceOf(ExecutionException.class).hasCauseInstanceOf(PaymentAlreadyUsedException.class);

        assertThat(balance(userId)).isEqualTo(5);
        assertThat(atStart.find(userId, second.id()).get()).contains(second);
        assertThat(firestore.collection("billing_accounts").document(stranger).get().get().exists()).isFalse();
        assertThat(ledger(stranger)).isEmpty();
    }

    @Test
    void twoPurchasesRacingForOnePaymentAddTheCreditsOnce() throws Exception {
        CreditPurchase first = start();
        CreditPurchase second = start();

        List<ApiFuture<CreditPurchase>> reports = List.of(
                atPayment.apply(userId, first.id(), paid(payment)),
                atPayment.apply(userId, second.id(), paid(payment)));

        int refused = 0;
        for (ApiFuture<CreditPurchase> report : reports) {
            try {
                assertThat(report.get().status()).isEqualTo(Status.PAID);
            } catch (ExecutionException e) {
                assertThat(e).hasCauseInstanceOf(PaymentAlreadyUsedException.class);
                refused++;
            }
        }
        assertThat(refused).isEqualTo(1);
        assertThat(balance(userId)).isEqualTo(5);
        assertThat(ledger(userId)).hasSize(1);
    }

    @Test
    void aPurchaseDuringSavesLosesNoCredits() throws Exception {
        account().set(Map.of("availableCredits", 3L)).get();
        CreditPurchase started = start();
        var saves = new FirestoreRecipeSaveBilling(firestore, Clock.fixed(PAID_AT, ZoneOffset.UTC));

        List<ApiFuture<FirestoreRecipeSaveBilling.Authorization>> reserved = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            reserved.add(saves.reserve(userId, String.valueOf(i).repeat(64), UserTier.FREE, 0, 0));
        }
        ApiFuture<CreditPurchase> purchase = atPayment.apply(userId, started.id(), paid(payment));
        reserved.add(saves.reserve(userId, "2".repeat(64), UserTier.FREE, 0, 0));

        assertThat(purchase.get().status()).isEqualTo(Status.PAID);
        for (var save : reserved) {
            assertThat(save.get().reservation().funding()).isEqualTo(FirestoreRecipeSaveBilling.Funding.PURCHASED);
        }
        assertThat(balance(userId)).isEqualTo(3 + 5 - 3);
    }

    @Test
    void theSameTransactionIdFromAnotherProviderIsAnotherPayment() throws Exception {
        pay(start());
        CreditPurchase other = atStart.create(userId, "other", FIVE).get();

        assertThat(pay(other).status()).isEqualTo(Status.PAID);

        assertThat(balance(userId)).isEqualTo(10);
    }

    @ParameterizedTest
    @EnumSource(value = Status.class, names = {"DECLINED", "CANCELED"})
    void anUnpaidPurchaseAddsNothingButALatePaymentStillCounts(Status unpaid) throws Exception {
        CreditPurchase started = start();

        assertThat(report(started, unpaid).status()).isEqualTo(unpaid);
        assertThat(report(started, Status.PENDING).status()).isEqualTo(unpaid);
        assertThat(atStart.find(userId, started.id()).get().orElseThrow().status()).isEqualTo(unpaid);
        assertThat(account().get().get().exists()).isFalse();

        assertThat(pay(started).status()).isEqualTo(Status.PAID);
        assertThat(balance(userId)).isEqualTo(5);
    }

    @ParameterizedTest
    @EnumSource(value = Status.class, names = {"PENDING", "DECLINED", "CANCELED"})
    void aPaidPurchaseStaysPaid(Status late) throws Exception {
        CreditPurchase started = start();
        CreditPurchase paid = pay(started);

        assertThat(report(started, late)).isEqualTo(paid);

        assertThat(atStart.find(userId, started.id()).get()).contains(paid);
        assertThat(balance(userId)).isEqualTo(5);
    }

    @Test
    void anotherUsersPurchaseIsNotFound() throws Exception {
        CreditPurchase started = start();
        String stranger = UUID.randomUUID().toString();

        assertThat(atStart.find(stranger, started.id()).get()).isEmpty();
        assertThatThrownBy(() -> atPayment.apply(stranger, started.id(), paid(payment)).get())
                .hasCauseInstanceOf(IllegalStateException.class);
        assertThat(ledger(stranger)).isEmpty();
    }

    private static FirestoreCreditPurchases purchasesAt(Instant time) {
        return new FirestoreCreditPurchases(firestore, Clock.fixed(time, ZoneOffset.UTC));
    }

    private static PaymentResult paid(String transactionId) {
        return new PaymentResult(Status.PAID, transactionId);
    }

    private CreditPurchase start() throws Exception {
        return atStart.create(userId, "test", FIVE).get();
    }

    private CreditPurchase pay(CreditPurchase purchase) throws Exception {
        return atPayment.apply(userId, purchase.id(), paid(payment)).get();
    }

    private CreditPurchase report(CreditPurchase purchase, Status status) throws Exception {
        return atPayment.apply(userId, purchase.id(), new PaymentResult(status, null)).get();
    }

    private DocumentReference account() {
        return firestore.collection("billing_accounts").document(userId);
    }

    private static Long balance(String user) throws Exception {
        return firestore.collection("billing_accounts").document(user).get().get().getLong("availableCredits");
    }

    private static List<QueryDocumentSnapshot> ledger(String user) throws Exception {
        return firestore.collection("billing_accounts").document(user).collection("ledger").get().get().getDocuments();
    }
}
