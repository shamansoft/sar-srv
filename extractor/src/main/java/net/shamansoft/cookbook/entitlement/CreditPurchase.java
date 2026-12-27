package net.shamansoft.cookbook.entitlement;

import java.time.Instant;
import java.util.UUID;

/**
 * One attempt to buy a pack of credits. The pack's size is fixed when the purchase starts, so a later
 * change to the pack does not change what this purchase adds.
 *
 * @param provider      {@link PaymentProvider#id()} of the provider that takes the payment
 * @param transactionId the provider's ID of the payment, null until it is paid
 * @param paidAt        when the credits were added, null until then
 */
public record CreditPurchase(UUID id, String userId, String provider, CreditPack pack, Status status,
                             Instant createdAt, String transactionId, Instant paidAt) {

    public enum Status {
        /** Started; the provider has not reported a final result. */
        PENDING,
        /** Paid, and the credits are on the balance. Final. */
        PAID,
        /** The payment was refused. A later successful payment for the same purchase still counts. */
        DECLINED,
        /** The user gave up. A payment that went through anyway still counts. */
        CANCELED
    }
}
