package net.shamansoft.cookbook.entitlement;

/** A pack of credits on sale. One credit saves one page. */
public record CreditPack(String id, long credits) {
    public CreditPack {
        if (id == null || id.isBlank() || credits <= 0) {
            throw new IllegalArgumentException("A credit pack needs an ID and a positive number of credits");
        }
    }
}
