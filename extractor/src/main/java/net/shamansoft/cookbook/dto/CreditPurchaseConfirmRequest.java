package net.shamansoft.cookbook.dto;

import jakarta.validation.constraints.Size;

/**
 * Asks the server to check a payment ({@code POST /v1/credits/purchases/{id}/confirm}).
 *
 * @param proof what the payment screen returned. For the fake provider: {@code pay}, {@code decline} or
 *              {@code cancel}. Null when there is nothing to send
 */
public record CreditPurchaseConfirmRequest(@Size(max = 4096) String proof) {
}
