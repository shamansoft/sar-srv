package net.shamansoft.cookbook.entitlement;

import lombok.extern.slf4j.Slf4j;
import net.shamansoft.cookbook.entitlement.CreditPurchase.Status;
import net.shamansoft.cookbook.entitlement.CreditPurchaseException.Reason;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Stands in for a payment provider and takes no money: the user picks the outcome in the app's test
 * checkout, and the app sends it as the proof. The credits it gives are real, so it serves only the user
 * IDs in {@code billing.fake-payments.user-ids}. The list is empty by default.
 * <p>
 * The list is read at run time. Do not turn this into a conditional bean: the native image decides those
 * at build time.
 */
@Component
@Slf4j
public class FakePaymentProvider implements PaymentProvider {
    public static final String ID = "fake";

    private final Set<String> userIds;

    /** @param userIds comma-separated; spaces and empty entries are ignored */
    public FakePaymentProvider(@Value("${billing.fake-payments.user-ids:}") String userIds) {
        this.userIds = Arrays.stream(userIds.split(",")).map(String::strip).filter(id -> !id.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
        if (!this.userIds.isEmpty()) {
            log.warn("Fake payments are on for {} user(s): they can add credits without paying", this.userIds.size());
        }
    }

    @Override
    public String id() {
        return ID;
    }

    @Override
    public boolean availableTo(String userId) {
        return userIds.contains(userId);
    }

    /** The app shows its own test checkout. */
    @Override
    public Checkout start(CreditPurchase purchase) {
        return new Checkout(null);
    }

    /** @param proof {@code pay}, {@code decline} or {@code cancel}; null when the user has not chosen yet */
    @Override
    public PaymentResult verify(CreditPurchase purchase, String proof) {
        if (!availableTo(purchase.userId())) {
            // Taken off the list after starting the purchase
            throw new CreditPurchaseException(Reason.PURCHASES_NOT_AVAILABLE, "Credits are not on sale");
        }
        return switch (proof) {
            case null -> new PaymentResult(Status.PENDING, null);
            case "pay" -> new PaymentResult(Status.PAID, "fake-" + purchase.id());
            case "decline" -> new PaymentResult(Status.DECLINED, null);
            case "cancel" -> new PaymentResult(Status.CANCELED, null);
            default -> throw new CreditPurchaseException(Reason.INVALID_PURCHASE,
                    "The proof must be pay, decline or cancel");
        };
    }
}
