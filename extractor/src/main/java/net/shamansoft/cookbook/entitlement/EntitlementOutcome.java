package net.shamansoft.cookbook.entitlement;

public enum EntitlementOutcome {
    ALLOWED_PAID,
    ALLOWED_FREE_QUOTA,
    ALLOWED_CREDIT,
    DENIED_QUOTA,
    CIRCUIT_OPEN,
    /**
     * A recipe save refused with 503 because billing state could not be read or written in time (or another
     * save of the page was still running). Recorded on the {@code entitlement.check} metric only; never a
     * header, since the request fails.
     */
    BILLING_UNAVAILABLE
}
