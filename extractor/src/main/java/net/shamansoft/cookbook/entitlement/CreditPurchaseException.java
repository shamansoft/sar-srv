package net.shamansoft.cookbook.entitlement;

/** A purchase request that cannot be served. {@code CookbookExceptionHandler} answers each reason with its status. */
public class CreditPurchaseException extends RuntimeException {

    public enum Reason {
        /** Unknown pack or a proof the provider does not understand (400). */
        INVALID_PURCHASE,
        /** No provider sells to this user (403). */
        PURCHASES_NOT_AVAILABLE,
        /** This user has no such purchase (404). */
        PURCHASE_NOT_FOUND,
        /** The payment already added credits through another purchase (409). */
        PAYMENT_ALREADY_USED
    }

    private final Reason reason;

    public CreditPurchaseException(Reason reason, String message) {
        super(message);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
