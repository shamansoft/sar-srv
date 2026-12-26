package net.shamansoft.cookbook.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import net.shamansoft.cookbook.entitlement.UserTier;

import java.time.Instant;

/**
 * Recipe saves the user has left ({@code GET /v1/user/quota}). Every field is always present in the JSON.
 *
 * @param day     free saves today; null for unlimited tiers
 * @param month   free saves this month; null for unlimited tiers
 * @param credits purchased credits, used when free quota runs out
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record UserQuotaResponse(UserTier tier, Window day, Window month, Credits credits) {

    /** One free quota window. For the day, {@code available} is never more than what is left this month. */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Window(long available, long limit, Instant resetsAt) {
    }

    /**
     * @param total       the balance right after the last purchase; null when unknown
     * @param purchasedAt when the last purchase was made; null when unknown
     */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Credits(long available, Long total, Instant purchasedAt) {
    }
}
