package net.shamansoft.cookbook.entitlement;

/**
 * Takes payments for credit packs. This is the only part of a purchase that depends on the provider:
 * who may buy, how a payment is started and how it is verified. Purchase records, credits and the ledger belong to
 * {@link CreditPurchaseService} and {@link FirestoreCreditPurchases}.
 * <p>
 * It fits both kinds of provider: a web checkout that reports to the server later (Stripe), and a store
 * purchase whose token the app sends to the server (Google Play).
 */
public interface PaymentProvider {

    /** Short, stable name stored with every purchase, for example {@code stripe}. Never reuse or rename it. */
    String id();

    /**
     * Whether this user may buy through this provider. When several providers serve one user, the first in
     * Spring's {@code @Order} takes the purchase.
     */
    boolean availableTo(String userId);

    /**
     * Prepares a payment for a purchase that is already recorded. Pass the purchase ID and user ID to the
     * provider, so that {@link #verify} can tell which purchase a payment belongs to.
     */
    Checkout start(CreditPurchase purchase);

    /**
     * Asks the provider for the current state of the payment; it may be called many times. The
     * implementation must check that the payment is for this purchase, this user and this pack, and must not
     * trust the proof on its own: it comes from the client.
     *
     * @param proof what the client or the provider's notification sent, such as a checkout session ID or a
     *              purchase token; null when there is nothing beyond the purchase itself
     */
    PaymentResult verify(CreditPurchase purchase, String proof);

    /** @param url page where the user pays, or null when the app opens the store's own payment screen */
    record Checkout(String url) { }

    /**
     * @param transactionId the provider's ID of the payment, the same every time this payment is reported.
     *                      Required when paid, because it is what stops one payment from adding credits twice
     */
    record PaymentResult(CreditPurchase.Status status, String transactionId) {
        public PaymentResult {
            if (status == null) {
                throw new IllegalArgumentException("A payment result needs a status");
            }
            if (status == CreditPurchase.Status.PAID && (transactionId == null || transactionId.isBlank())) {
                throw new IllegalArgumentException("A paid result needs the provider's transaction ID");
            }
        }
    }
}
