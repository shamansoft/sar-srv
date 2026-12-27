package net.shamansoft.cookbook.entitlement;

import com.google.api.core.ApiFuture;
import lombok.extern.slf4j.Slf4j;
import net.shamansoft.cookbook.entitlement.CreditPurchase.Status;
import net.shamansoft.cookbook.entitlement.FirestoreCreditPurchases.PaymentAlreadyUsedException;
import net.shamansoft.cookbook.entitlement.PaymentProvider.Checkout;
import net.shamansoft.cookbook.entitlement.PaymentProvider.PaymentResult;
import net.shamansoft.cookbook.exception.DatabaseUnavailableException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Buys credits through any {@link PaymentProvider}. The provider is always called outside the Firestore
 * transaction, which may run more than once.
 */
@Service
@Slf4j
public class CreditPurchaseService {

    private final FirestoreCreditPurchases purchases;
    private final EntitlementPlanConfig planConfig;
    private final Map<String, PaymentProvider> providers;

    /** Works with no provider at all: then nothing can be bought. Two providers with one ID stop the start. */
    public CreditPurchaseService(FirestoreCreditPurchases purchases, EntitlementPlanConfig planConfig,
                                 ObjectProvider<PaymentProvider> providers) {
        this.purchases = purchases;
        this.planConfig = planConfig;
        this.providers = providers.stream().collect(Collectors.toMap(PaymentProvider::id, Function.identity()));
    }

    /**
     * Records a pending purchase, then asks the provider for the checkout. If the provider fails, the
     * purchase stays pending: nothing was paid, and the user starts a new one.
     *
     * @throws IllegalArgumentException     when the provider is unknown
     * @throws DatabaseUnavailableException when the purchase cannot be recorded
     */
    public StartedPurchase start(String userId, CreditPack pack, String providerId) {
        PaymentProvider provider = provider(providerId);
        CreditPurchase purchase = await(purchases.create(userId, providerId, pack));
        return new StartedPurchase(purchase, provider.start(purchase));
    }

    /**
     * Asks the provider about the payment and adds the credits if it is paid. Call it when the client
     * returns from the checkout and when the provider sends a notification, in any order and any number of
     * times.
     *
     * @return the purchase after the check, or empty when this user has no such purchase
     * @throws PaymentAlreadyUsedException  when the payment paid for another purchase
     * @throws DatabaseUnavailableException when the result could not be recorded; confirming again is safe
     */
    public Optional<CreditPurchase> confirm(String userId, UUID purchaseId, String proof) {
        Optional<CreditPurchase> found = find(userId, purchaseId);
        if (found.isEmpty() || found.get().status() == Status.PAID) {
            return found;
        }
        CreditPurchase purchase = found.get();
        PaymentResult result = provider(purchase.provider()).verify(purchase, proof);
        CreditPurchase updated = await(purchases.apply(userId, purchaseId, result));
        log.info("Credit purchase {} for userId={}: provider={}, status={}",
                purchaseId, userId, updated.provider(), updated.status());
        return Optional.of(updated);
    }

    /** The user's purchase as recorded, without asking the provider. */
    public Optional<CreditPurchase> find(String userId, UUID purchaseId) {
        return await(purchases.find(userId, purchaseId));
    }

    private PaymentProvider provider(String id) {
        PaymentProvider provider = providers.get(id);
        if (provider == null) {
            throw new IllegalArgumentException("Unknown payment provider: " + id);
        }
        return provider;
    }

    private <T> T await(ApiFuture<T> future) {
        try {
            return future.get(planConfig.timeouts().billingTimeoutMs(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DatabaseUnavailableException("Purchases are temporarily unavailable", e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof PaymentAlreadyUsedException used) {
                throw used;
            }
            throw new DatabaseUnavailableException("Purchases are temporarily unavailable", e.getCause());
        } catch (TimeoutException e) {
            throw new DatabaseUnavailableException("Purchases are temporarily unavailable", e);
        }
    }

    public record StartedPurchase(CreditPurchase purchase, Checkout checkout) { }
}
