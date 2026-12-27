package net.shamansoft.cookbook.dto;

import java.util.List;

/**
 * Credit packs this user can buy ({@code GET /v1/credits/packs}).
 *
 * @param packs empty when nothing is on sale for this user; the app then offers no purchase
 */
public record CreditPacksResponse(List<Pack> packs) {

    /** @param credits how many credits the pack adds; one credit saves one page */
    public record Pack(String id, long credits) {
    }
}
