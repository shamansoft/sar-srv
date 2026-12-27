package net.shamansoft.cookbook.dto;

import jakarta.validation.constraints.NotBlank;

/** Starts a purchase ({@code POST /v1/credits/purchases}). */
public record CreditPurchaseRequest(@NotBlank String packId) {
}
