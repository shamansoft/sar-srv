package net.shamansoft.cookbook.service;

import net.shamansoft.cookbook.entitlement.PageSaveBilling;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

/** Billing doubles for RecipeService tests that are not about billing. */
final class TestBilling {
    private TestBilling() {
    }

    /** Lets every page save through; spend and release do nothing. */
    static PageSaveBilling allowAll() {
        PageSaveBilling billing = mock(PageSaveBilling.class);
        lenient().when(billing.begin(any(), any())).thenReturn(mock(PageSaveBilling.PageSave.class));
        return billing;
    }
}
