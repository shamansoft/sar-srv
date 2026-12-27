package net.shamansoft.cookbook.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import net.shamansoft.cookbook.entitlement.CreditPurchase;

import java.time.Instant;
import java.util.UUID;

/**
 * A credit purchase. Every field is always present in the JSON.
 *
 * @param provider    who takes the payment; it tells the app which payment screen to show. {@code fake}
 *                    takes no money, and the app must say so
 * @param checkoutUrl page where the user pays. Sent only when the purchase starts, and null when the app
 *                    shows its own payment screen
 * @param paidAt      when the credits were added; null until then
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record CreditPurchaseResponse(UUID id, CreditPurchase.Status status, String packId, long credits,
                                     String provider, String checkoutUrl, Instant createdAt, Instant paidAt) {

    public static CreditPurchaseResponse of(CreditPurchase purchase, String checkoutUrl) {
        return new CreditPurchaseResponse(purchase.id(), purchase.status(), purchase.pack().id(),
                purchase.pack().credits(), purchase.provider(), checkoutUrl, purchase.createdAt(), purchase.paidAt());
    }
}
