package net.shamansoft.cookbook.entitlement;

import net.shamansoft.cookbook.entitlement.CreditPurchase.Status;
import net.shamansoft.cookbook.entitlement.CreditPurchaseException.Reason;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FakePaymentProviderTest {
    private final FakePaymentProvider provider = new FakePaymentProvider("tester");

    @ParameterizedTest
    @CsvSource({"decline,DECLINED", "cancel,CANCELED", ",PENDING"})
    void anythingButPayIsNotPaid(String proof, Status status) {
        var result = provider.verify(purchase("tester"), proof);

        assertThat(result.status()).isEqualTo(status);
        assertThat(result.transactionId()).isNull();
    }

    @Test
    void payingOnePurchaseTwiceIsOnePayment() {
        CreditPurchase purchase = purchase("tester");

        var first = provider.verify(purchase, "pay");

        assertThat(first.status()).isEqualTo(Status.PAID);
        assertThat(provider.verify(purchase, "pay")).isEqualTo(first);
        assertThat(provider.verify(purchase("tester"), "pay").transactionId()).isNotEqualTo(first.transactionId());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "PAY", "free"})
    void refusesAnUnknownProof(String proof) {
        assertRefused("tester", proof, Reason.INVALID_PURCHASE);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"pay", "cancel"})
    void aUserTakenOffTheListCannotFinishAPurchase(String proof) {
        assertRefused("former-tester", proof, Reason.PURCHASES_NOT_AVAILABLE);
    }

    @Test
    void theListIsEmptyUnlessConfiguredAndIgnoresSpaces() {
        var context = new ApplicationContextRunner().withBean(FakePaymentProvider.class);

        context.run(c -> assertThat(c.getBean(FakePaymentProvider.class).availableTo("")).isFalse());
        context.withPropertyValues("billing.fake-payments.user-ids=")
                .run(c -> assertThat(c.getBean(FakePaymentProvider.class).availableTo("")).isFalse());
        context.withPropertyValues("billing.fake-payments.user-ids=one, two,,").run(c -> {
            var listed = c.getBean(FakePaymentProvider.class);
            assertThat(listed.availableTo("one")).isTrue();
            assertThat(listed.availableTo("two")).isTrue();
            assertThat(listed.availableTo("three")).isFalse();
            assertThat(listed.availableTo("")).isFalse();
        });
    }

    private void assertRefused(String userId, String proof, Reason reason) {
        assertThatThrownBy(() -> provider.verify(purchase(userId), proof))
                .isInstanceOfSatisfying(CreditPurchaseException.class, e -> assertThat(e.reason()).isEqualTo(reason));
    }

    private static CreditPurchase purchase(String userId) {
        return new CreditPurchase(UUID.randomUUID(), userId, FakePaymentProvider.ID, new CreditPack("credits_5", 5),
                Status.PENDING, Instant.parse("2026-12-26T10:00:00Z"), null, null);
    }
}
