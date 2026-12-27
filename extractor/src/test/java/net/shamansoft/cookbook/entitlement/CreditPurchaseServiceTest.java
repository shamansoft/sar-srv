package net.shamansoft.cookbook.entitlement;

import com.google.api.core.ApiFutures;
import com.google.api.core.SettableApiFuture;
import net.shamansoft.cookbook.entitlement.CreditPurchase.Status;
import net.shamansoft.cookbook.entitlement.CreditPurchaseException.Reason;
import net.shamansoft.cookbook.entitlement.FirestoreCreditPurchases.PaymentAlreadyUsedException;
import net.shamansoft.cookbook.entitlement.PaymentProvider.Checkout;
import net.shamansoft.cookbook.entitlement.PaymentProvider.PaymentResult;
import net.shamansoft.cookbook.exception.DatabaseUnavailableException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class CreditPurchaseServiceTest {
    private static final String USER = "user-1";
    private static final CreditPack FIVE = new CreditPack("credits_5", 5);
    private static final Instant NOW = Instant.parse("2026-12-26T10:00:00Z");

    private final FirestoreCreditPurchases store = mock(FirestoreCreditPurchases.class);
    /** A web checkout: it has a payment page, and knows the payment by the purchase itself. */
    private final PaymentProvider web = provider("web");
    /** A store: the app opens its own payment screen and sends a token. */
    private final PaymentProvider appStore = provider("store");
    private final CreditPurchaseService service = service(web, appStore);
    private final CreditPurchase pending = purchase("web", Status.PENDING);

    @BeforeEach
    void setUp() {
        when(store.find(USER, pending.id())).thenReturn(ApiFutures.immediateFuture(Optional.of(pending)));
    }

    @Test
    void startsAWebCheckoutForTheRecordedPurchase() {
        when(web.availableTo(USER)).thenReturn(true);
        when(store.create(USER, "web", FIVE)).thenReturn(ApiFutures.immediateFuture(pending));
        when(web.start(pending)).thenReturn(new Checkout("https://pay.example/1"));

        var started = service.start(USER, "credits_5");

        assertThat(started.purchase()).isEqualTo(pending);
        assertThat(started.checkout().url()).isEqualTo("https://pay.example/1");
        verifyNoInteractionsAfterStart(appStore);
    }

    @Test
    void nothingIsOnSaleWithoutAProviderForThisUser() {
        for (CreditPurchaseService closed : List.of(service, service())) {
            assertThat(closed.packs(USER)).isEmpty();
            assertThatThrownBy(() -> closed.start(USER, "credits_5"))
                    .isInstanceOfSatisfying(CreditPurchaseException.class,
                            e -> assertThat(e.reason()).isEqualTo(Reason.PURCHASES_NOT_AVAILABLE));
        }
        verifyNoInteractions(store);
    }

    @Test
    void sellsOnePackOfFiveAndNoOther() {
        when(appStore.availableTo(USER)).thenReturn(true);

        assertThat(service.packs(USER)).containsExactly(FIVE);
        assertThatThrownBy(() -> service.start(USER, "credits_500"))
                .isInstanceOfSatisfying(CreditPurchaseException.class,
                        e -> assertThat(e.reason()).isEqualTo(Reason.INVALID_PURCHASE));
        verifyNoInteractions(store);
    }

    @Test
    void theFirstProviderInOrderTakesThePurchase() {
        when(web.availableTo(USER)).thenReturn(true);
        when(appStore.availableTo(USER)).thenReturn(true);
        when(store.create(any(), any(), any())).thenReturn(ApiFutures.immediateFuture(pending));

        service(web, appStore).start(USER, "credits_5");
        service(appStore, web).start(USER, "credits_5");

        var order = inOrder(store);
        order.verify(store).create(USER, "web", FIVE);
        order.verify(store).create(USER, "store", FIVE);
    }

    @Test
    void aPurchaseWhoseProviderIsGoneChangesNothing() {
        assertThatThrownBy(() -> service(appStore).confirm(USER, pending.id(), null))
                .isInstanceOf(IllegalStateException.class);

        verify(store, never()).apply(any(), any(), any());
    }

    @Test
    void twoProvidersWithOneIdStopTheStart() {
        assertThatThrownBy(() -> service(web, provider("web"))).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void confirmRecordsWhatThePurchasesOwnProviderReports() {
        CreditPurchase bought = purchase("store", Status.PENDING);
        CreditPurchase paid = purchase("store", Status.PAID);
        PaymentResult result = new PaymentResult(Status.PAID, "order-1");
        when(store.find(USER, bought.id())).thenReturn(ApiFutures.immediateFuture(Optional.of(bought)));
        when(appStore.verify(bought, "token")).thenReturn(result);
        when(store.apply(USER, bought.id(), result)).thenReturn(ApiFutures.immediateFuture(paid));

        assertThat(service.confirm(USER, bought.id(), "token")).contains(paid);

        verify(web, never()).verify(any(), any());
    }

    @Test
    void aPaidPurchaseIsNotCheckedAgain() {
        CreditPurchase paid = purchase("web", Status.PAID);
        when(store.find(USER, paid.id())).thenReturn(ApiFutures.immediateFuture(Optional.of(paid)));

        assertThat(service.confirm(USER, paid.id(), null)).contains(paid);

        verify(web, never()).verify(any(), any());
        verify(store, never()).apply(any(), any(), any());
    }

    @Test
    void aMissingPurchaseNeverReachesTheProvider() {
        UUID unknown = UUID.randomUUID();
        when(store.find(USER, unknown)).thenReturn(ApiFutures.immediateFuture(Optional.empty()));

        assertThat(service.confirm(USER, unknown, "token")).isEmpty();

        verify(web, never()).verify(any(), any());
    }

    @Test
    void aReusedPaymentIsReportedAsSuch() {
        reportsPaid();
        when(store.apply(any(), any(), any()))
                .thenReturn(ApiFutures.immediateFailedFuture(new PaymentAlreadyUsedException()));

        assertThatThrownBy(() -> service.confirm(USER, pending.id(), null))
                .isInstanceOf(PaymentAlreadyUsedException.class);
    }

    @Test
    void aFailedOrSlowWriteIsUnavailable() {
        reportsPaid();
        when(store.apply(any(), any(), any()))
                .thenReturn(ApiFutures.immediateFailedFuture(new IllegalStateException("firestore")))
                .thenReturn(SettableApiFuture.create());

        assertThatThrownBy(() -> service.confirm(USER, pending.id(), null))
                .isInstanceOf(DatabaseUnavailableException.class).hasRootCauseMessage("firestore");
        assertThatThrownBy(() -> service.confirm(USER, pending.id(), null))
                .isInstanceOf(DatabaseUnavailableException.class);
    }

    @Test
    void aPaidResultNeedsATransactionId() {
        assertThatThrownBy(() -> new PaymentResult(Status.PAID, " ")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PaymentResult(null, "id")).isInstanceOf(IllegalArgumentException.class);
        assertThat(new PaymentResult(Status.DECLINED, null).transactionId()).isNull();
    }

    @Test
    void aPackNeedsAnIdAndCredits() {
        assertThatThrownBy(() -> new CreditPack("", 5)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CreditPack("credits_0", 0)).isInstanceOf(IllegalArgumentException.class);
    }

    private void reportsPaid() {
        when(web.verify(pending, null)).thenReturn(new PaymentResult(Status.PAID, "pay-1"));
    }

    private static void verifyNoInteractionsAfterStart(PaymentProvider provider) {
        verify(provider, never()).start(any());
    }

    private static CreditPurchase purchase(String provider, Status status) {
        boolean paid = status == Status.PAID;
        return new CreditPurchase(UUID.randomUUID(), USER, provider, FIVE, status, NOW,
                paid ? "pay-1" : null, paid ? NOW : null);
    }

    private static PaymentProvider provider(String id) {
        PaymentProvider provider = mock(PaymentProvider.class);
        when(provider.id()).thenReturn(id);
        return provider;
    }

    /** Through a real bean factory, because the service must also start when there is no provider. */
    private CreditPurchaseService service(PaymentProvider... providers) {
        var beans = new DefaultListableBeanFactory();
        for (int i = 0; i < providers.length; i++) {
            beans.registerSingleton("provider" + i, providers[i]);
        }
        var timeouts = new EntitlementPlanConfig.Timeouts(500, 1000, 50, null, null);
        return new CreditPurchaseService(store, new EntitlementPlanConfig(Map.of(), timeouts),
                beans.getBeanProvider(PaymentProvider.class));
    }
}
