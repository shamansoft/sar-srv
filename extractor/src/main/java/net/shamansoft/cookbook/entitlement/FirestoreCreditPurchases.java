package net.shamansoft.cookbook.entitlement;

import com.google.api.core.ApiFuture;
import com.google.api.core.ApiFutures;
import com.google.cloud.Timestamp;
import com.google.cloud.firestore.DocumentReference;
import com.google.cloud.firestore.DocumentSnapshot;
import com.google.cloud.firestore.FieldValue;
import com.google.cloud.firestore.Firestore;
import com.google.cloud.firestore.SetOptions;
import com.google.common.util.concurrent.MoreExecutors;
import net.shamansoft.cookbook.entitlement.CreditPurchase.Status;
import net.shamansoft.cookbook.entitlement.PaymentProvider.PaymentResult;
import org.springframework.stereotype.Repository;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Credit purchases, at {@code billing_accounts/{uid}/purchases/{purchaseId}}. A paid one adds its credits,
 * the ledger entry {@code billing_accounts/{uid}/ledger/{purchaseId}}, {@code lastPurchasedAt} and a claim
 * on the payment in one transaction.
 * <p>
 * The claim, {@code billing_payments/{hash of provider and transaction ID}}, is shared by all accounts: a
 * payment adds credits once, however often it is reported and whichever purchase it is reported for.
 */
@Repository
public class FirestoreCreditPurchases {
    private static final String PURCHASES = "purchases";
    private static final String PAYMENTS = "billing_payments";
    /** Ledger entry type, next to {@link FirestoreRecipeSaveBilling.EntryType}. */
    private static final String LEDGER_PURCHASE = "PURCHASE";

    private final Firestore firestore;
    private final Clock clock;

    public FirestoreCreditPurchases(Firestore firestore, Clock clock) {
        this.firestore = firestore;
        this.clock = clock;
    }

    /** Records a new pending purchase. Nothing is added to the balance. */
    public ApiFuture<CreditPurchase> create(String userId, String provider, CreditPack pack) {
        // Firestore keeps microseconds: cut the rest, so the returned purchase equals the stored one
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        CreditPurchase purchase = new CreditPurchase(UUID.randomUUID(), userId, provider, pack,
                Status.PENDING, now, null, null);
        return ApiFutures.transform(purchase(userId, purchase.id()).create(Map.of(
                        "provider", provider,
                        "packId", pack.id(),
                        "credits", pack.credits(),
                        "status", Status.PENDING.name(),
                        "createdAt", FirestoreRecipeSaveBilling.timestamp(now),
                        "updatedAt", FirestoreRecipeSaveBilling.timestamp(now))),
                written -> purchase, MoreExecutors.directExecutor());
    }

    /** The user's own purchase; another user's purchase ID is not found. */
    public ApiFuture<Optional<CreditPurchase>> find(String userId, UUID purchaseId) {
        return ApiFutures.transform(purchase(userId, purchaseId).get(),
                doc -> doc.exists() ? Optional.of(read(userId, doc)) : Optional.<CreditPurchase>empty(),
                MoreExecutors.directExecutor());
    }

    /**
     * Applies what the provider reported and returns the purchase as it is afterwards. Safe to repeat, also
     * after a timeout that hid the outcome of an earlier call.
     * <p>
     * PAID is final and wins over DECLINED and CANCELED, because the user's money was taken. Any other
     * result changes only a pending purchase.
     *
     * @throws PaymentAlreadyUsedException in the future, when this payment paid for another purchase
     */
    public ApiFuture<CreditPurchase> apply(String userId, UUID purchaseId, PaymentResult result) {
        DocumentReference account = FirestoreRecipeSaveBilling.account(firestore, userId);
        DocumentReference reference = purchase(userId, purchaseId);

        return firestore.runTransaction(tx -> {
            DocumentSnapshot doc = tx.get(reference).get();
            if (!doc.exists()) {
                throw new IllegalStateException("Credit purchase is missing");
            }
            CreditPurchase current = read(userId, doc);
            boolean paid = result.status() == Status.PAID;
            if (current.status() == Status.PAID || result.status() == current.status()
                    || (!paid && current.status() != Status.PENDING)) {
                return current;
            }
            Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
            Timestamp at = FirestoreRecipeSaveBilling.timestamp(now);
            if (!paid) {
                tx.update(reference, "status", result.status().name(), "updatedAt", at);
                return new CreditPurchase(current.id(), userId, current.provider(), current.pack(),
                        result.status(), current.createdAt(), null, null);
            }

            DocumentReference claim = payment(current.provider(), result.transactionId());
            if (tx.get(claim).get().exists()) {
                // The claim is written together with PAID, so it belongs to a different purchase
                throw new PaymentAlreadyUsedException();
            }
            tx.create(claim, Map.of(
                    "userId", userId,
                    "purchaseId", purchaseId.toString(),
                    "provider", current.provider(),
                    "claimedAt", at));
            tx.update(reference, "status", Status.PAID.name(), "updatedAt", at,
                    "paidAt", at, "transactionId", result.transactionId());
            tx.create(account.collection(FirestoreRecipeSaveBilling.LEDGER).document(purchaseId.toString()), Map.of(
                    "type", LEDGER_PURCHASE,
                    "funding", FirestoreRecipeSaveBilling.Funding.PURCHASED.name(),
                    "amount", current.pack().credits(),
                    "settledAt", at));
            tx.set(account, Map.of(
                    FirestoreRecipeSaveBilling.BALANCE, FieldValue.increment(current.pack().credits()),
                    FirestoreRecipeSaveBilling.LAST_PURCHASED_AT, at), SetOptions.merge());
            return new CreditPurchase(current.id(), userId, current.provider(), current.pack(),
                    Status.PAID, current.createdAt(), result.transactionId(), now);
        });
    }

    private DocumentReference purchase(String userId, UUID purchaseId) {
        return FirestoreRecipeSaveBilling.account(firestore, userId)
                .collection(PURCHASES).document(purchaseId.toString());
    }

    /** Hashed, because a provider's ID may be too long for a document ID or contain a slash. */
    private DocumentReference payment(String provider, String transactionId) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest((provider + "\n" + transactionId).getBytes(StandardCharsets.UTF_8));
            return firestore.collection(PAYMENTS).document(HexFormat.of().formatHex(hash));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    private static CreditPurchase read(String userId, DocumentSnapshot doc) {
        Long credits = doc.getLong("credits");
        if (credits == null) {
            throw new IllegalStateException("Credit purchase " + doc.getId() + " has no credits");
        }
        Timestamp paidAt = doc.getTimestamp("paidAt");
        return new CreditPurchase(UUID.fromString(doc.getId()), userId, doc.getString("provider"),
                new CreditPack(doc.getString("packId"), credits),
                Status.valueOf(doc.getString("status")),
                FirestoreRecipeSaveBilling.instant(doc.getTimestamp("createdAt")),
                doc.getString("transactionId"),
                paidAt == null ? null : FirestoreRecipeSaveBilling.instant(paidAt));
    }

    /** The payment already added credits through another purchase, on this account or a different one. */
    public static class PaymentAlreadyUsedException extends CreditPurchaseException {
        public PaymentAlreadyUsedException() {
            super(Reason.PAYMENT_ALREADY_USED, "This payment was already used for another purchase");
        }
    }
}
