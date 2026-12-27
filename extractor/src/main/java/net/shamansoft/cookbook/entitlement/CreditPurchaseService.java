package net.shamansoft.cookbook.entitlement;

import com.google.api.core.ApiFuture;
import lombok.extern.slf4j.Slf4j;
import net.shamansoft.cookbook.entitlement.CreditPurchase.Status;
import net.shamansoft.cookbook.entitlement.CreditPurchaseException.Reason;
import net.shamansoft.cookbook.entitlement.FirestoreCreditPurchases.PaymentAlreadyUsedException;
import net.shamansoft.cookbook.entitlement.PaymentProvider.Checkout;
import net.shamansoft.cookbook.entitlement.PaymentProvider.PaymentResult;
import net.shamansoft.cookbook.exception.DatabaseUnavailableException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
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

    private static final List<CreditPack> PACKS = List.of(new CreditPack("credits_5", 5));

    private final FirestoreCreditPurchases purchases;
    private final EntitlementPlanConfig planConfig;
    private final Map<String, PaymentProvider> providers;

    /** Works with no provider at all: then nothing can be bought. Two providers with one ID stop the start. */
    public CreditPurchaseService(FirestoreCreditPurchases purchases, EntitlementPlanConfig planConfig,
                                 ObjectProvider<PaymentProvider> providers) {
        this.purchases = purchases;
        this.planConfig = planConfig;
        this.providers = providers.orderedStream().collect(Collectors.toMap(PaymentProvider::id, Function.identity(),
                (one, two) -> {
                    throw new IllegalStateException("Two payment providers with the ID " + one.id());
                }, LinkedHashMap::new));
    }

    /** Packs this user can buy; empty when no provider sells to them. */
    public List<CreditPack> packs(String userId) {
        return providerFor(userId).isPresent() ? PACKS : List.of();
    }

    /**
     * Records a pending purchase, then asks the provider for the checkout. If the provider fails, the
     * purchase stays pending: nothing was paid, and the user starts a new one.
     *
     * @throws CreditPurchaseException      when the pack is unknown or no provider sells to this user
     * @throws DatabaseUnavailableException when the purchase cannot be recorded
     */
    public StartedPurchase start(String userId, String packId) {
        PaymentProvider provider = providerFor(userId).orElseThrow(() ->
                new CreditPurchaseException(Reason.PURCHASES_NOT_AVAILABLE, "Credits are not on sale"));
        CreditPack pack = PACKS.stream().filter(p -> p.id().equals(packId)).findFirst().orElseThrow(() ->
                new CreditPurchaseException(Reason.INVALID_PURCHASE, "Unknown credit pack"));
        CreditPurchase purchase = await(purchases.create(userId, provider.id(), pack));
        return new StartedPurchase(purchase, provider.start(purchase));
    }

    /**
     * Asks the provider about the payment and adds the credits if it is paid. Call it when the client
     * returns from the checkout and when the provider sends a notification, in any order and any number of
     * times.
     *
     * @return the purchase after the check, or empty when this user has no such purchase
     * @throws CreditPurchaseException      when the provider refuses the proof or no longer serves this user
     * @throws PaymentAlreadyUsedException  when the payment paid for another purchase
     * @throws DatabaseUnavailableException when the result could not be recorded; confirming again is safe
     */
    public Optional<CreditPurchase> confirm(String userId, UUID purchaseId, String proof) {
        Optional<CreditPurchase> found = find(userId, purchaseId);
        if (found.isEmpty() || found.get().status() == Status.PAID) {
            return found;
        }
        CreditPurchase purchase = found.get();
        PaymentProvider provider = providers.get(purchase.provider());
        if (provider == null) {
            throw new IllegalStateException("No payment provider " + purchase.provider());
        }
        PaymentResult result = provider.verify(purchase, proof);
        CreditPurchase updated = await(purchases.apply(userId, purchaseId, result));
        log.info("Credit purchase {} for userId={}: provider={}, status={}",
                purchaseId, userId, updated.provider(), updated.status());
        return Optional.of(updated);
    }

    /** The user's purchase as recorded, without asking the provider. */
    public Optional<CreditPurchase> find(String userId, UUID purchaseId) {
        return await(purchases.find(userId, purchaseId));
    }

    private Optional<PaymentProvider> providerFor(String userId) {
        return providers.values().stream().filter(provider -> provider.availableTo(userId)).findFirst();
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
