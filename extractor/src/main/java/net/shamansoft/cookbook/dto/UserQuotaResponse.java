package net.shamansoft.cookbook.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import net.shamansoft.cookbook.entitlement.UserTier;

import java.time.Instant;

/**
 * Recipe saves the user has left ({@code GET /v1/user/quota}). Every field is always present in the JSON.
 *
 * @param day     free saves today; null for unlimited tiers
 * @param month   free saves this month; null for unlimited tiers
 * @param balance purchased credits, kept apart from the free quota and used when it runs out
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record UserQuotaResponse(UserTier tier, Window day, Window month, Balance balance) {

    /** One free quota window. For the day, {@code available} is never more than what is left this month. */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Window(long available, long limit, Instant resetsAt) {
    }

    /**
     * @param credits         purchased credits left; they do not expire
     * @param lastPurchasedAt null when nothing was bought or the date is unknown
     */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Balance(long credits, Instant lastPurchasedAt) {
    }
}
