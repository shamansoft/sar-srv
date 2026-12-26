package net.shamansoft.cookbook.entitlement;

import com.google.api.core.ApiFuture;
import com.google.cloud.Timestamp;
import com.google.cloud.firestore.DocumentReference;
import com.google.cloud.firestore.DocumentSnapshot;
import com.google.cloud.firestore.FieldValue;
import com.google.cloud.firestore.Firestore;
import com.google.cloud.firestore.SetOptions;
import com.google.cloud.firestore.Transaction;
import net.shamansoft.cookbook.service.PageKey;
import org.springframework.stereotype.Repository;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ExecutionException;

/**
 * Page-level recipe save billing. A reservation lives at
 * {@code billing_accounts/{uid}/recipe_saves/{pageKey}} only while the save runs; settling it appends
 * {@code billing_accounts/{uid}/ledger/{opId}} and deletes the reservation in one transaction.
 * Neither record holds the page URL, title or content.
 */
@Repository
public class FirestoreRecipeSaveBilling {
    /** How long a reservation is held before another request for the same page may take it over. */
    public static final Duration RESERVATION_TTL = Duration.ofMinutes(15);

    private static final String ACCOUNTS = "billing_accounts";
    private static final String SAVES = "recipe_saves";
    private static final String LEDGER = "ledger";
    private static final String BALANCE = "availableCredits";
    /** The balance right after the last purchase and when it was made; absent until a purchase writes them. */
    private static final String CREDITS_TOTAL = "creditsTotal";
    private static final String LAST_PURCHASED_AT = "lastPurchasedAt";
    private static final String COUNT = "count";
    private static final String DAY_WINDOW = "dayWindow";
    private static final String MONTH_WINDOW = "monthWindow";
    private static final DateTimeFormatter DAY_KEY = FirestoreEntitlementRepository.WINDOW_KEY_FORMAT;
    private static final DateTimeFormatter MONTH_KEY = DateTimeFormatter.ofPattern("uuuuMM").withZone(ZoneOffset.UTC);

    private final Firestore firestore;
    private final Clock clock;

    public FirestoreRecipeSaveBilling(Firestore firestore, Clock clock) {
        this.firestore = firestore;
        this.clock = clock;
    }

    /**
     * Reserves funding for one page. Tier must be resolved by the server. ACQUIRED and TAKEOVER give the
     * caller the returned operation ID and the right to run the save; JOIN means another request for the
     * same page holds an open reservation, and nothing is charged: the caller must not save, but wait for
     * that reservation to settle or expire and reserve again.
     */
    public ApiFuture<Authorization> reserve(String userId, String pageKey,
                                            UserTier tier, long dailyLimit, long monthlyLimit) {
        Objects.requireNonNull(tier, "tier");
        if (tier == UserTier.FREE && (dailyLimit < 0 || monthlyLimit < 0)) {
            throw new IllegalArgumentException("Free recipe quota limits must be nonnegative");
        }
        Instant now = clock.instant();
        UtcQuotaPeriods periods = UtcQuotaPeriods.at(now);
        DocumentReference account = account(userId);
        DocumentReference save = save(account, pageKey);

        return firestore.runTransaction(tx -> {
            DocumentSnapshot existing = tx.get(save).get();
            boolean free = tier == UserTier.FREE;
            DocumentReference day = dayWindow(userId, periods);
            DocumentReference month = monthWindow(userId, periods);
            // A FREE caller reads both windows and the balance up front, so every disposition can report the
            // quota left; all reads precede the writes below.
            long dayUsed = free ? readCount(tx.get(day).get(), COUNT) : 0;
            long monthUsed = free ? readCount(tx.get(month).get(), COUNT) : 0;
            long balance = free ? readCount(tx.get(account).get(), BALANCE) : 0;
            if (existing.exists()) {
                Reservation open = readReservation(existing);
                RecipeSaveQuota unchanged = free
                        ? new RecipeSaveQuota(dailyLimit, dayUsed, monthlyLimit, monthUsed, balance) : null;
                if (open.expiresAt().isAfter(now)) {
                    return authorization(Disposition.JOIN, open, unchanged, periods);
                }
                // The previous holder is presumed gone: keep its funding, fence it out with a new operation ID.
                Reservation taken = new Reservation(open.funding(), State.RESERVED, UUID.randomUUID(),
                        open.authorizedAt(), now.plus(RESERVATION_TTL));
                tx.update(save, "opId", taken.opId().toString(), "expiresAt", timestamp(taken.expiresAt()));
                return authorization(Disposition.TAKEOVER, taken, unchanged, periods);
            }

            Funding funding = Funding.UNLIMITED;
            RecipeSaveQuota after = null;
            String dayKey = null;
            String monthKey = null;
            if (free) {
                var freeQuota = new RecipeSaveQuota(dailyLimit, dayUsed, monthlyLimit, monthUsed, balance);
                switch (freeQuota.funding()) {
                    case FREE -> {
                        dayKey = DAY_KEY.format(periods.dayStartsAt());
                        monthKey = MONTH_KEY.format(periods.monthStartsAt());
                        writeWindow(tx, day, userId, dayKey, dayUsed + 1, dailyLimit, periods.dayResetsAt());
                        writeWindow(tx, month, userId, monthKey, monthUsed + 1, monthlyLimit, periods.monthResetsAt());
                        funding = Funding.FREE;
                        after = new RecipeSaveQuota(dailyLimit, dayUsed + 1, monthlyLimit, monthUsed + 1, balance);
                    }
                    case PURCHASED -> {
                        tx.update(account, BALANCE, balance - 1);
                        funding = Funding.PURCHASED;
                        after = new RecipeSaveQuota(dailyLimit, dayUsed, monthlyLimit, monthUsed, balance - 1);
                    }
                    case DENIED -> {
                        return authorization(Disposition.DENIED, null, freeQuota, periods);
                    }
                }
            }

            Reservation reservation = new Reservation(funding, State.RESERVED, UUID.randomUUID(),
                    now, now.plus(RESERVATION_TTL));
            Map<String, Object> doc = new HashMap<>();
            doc.put("funding", funding.name());
            doc.put("state", State.RESERVED.name());
            doc.put("opId", reservation.opId().toString());
            doc.put("authorizedAt", timestamp(now));
            doc.put("expiresAt", timestamp(reservation.expiresAt()));
            if (dayKey != null) {
                doc.put(DAY_WINDOW, dayKey);
                doc.put(MONTH_WINDOW, monthKey);
            }
            tx.create(save, doc);
            return authorization(Disposition.ACQUIRED, reservation, after, periods);
        });
    }

    private static Authorization authorization(Disposition disposition, Reservation reservation,
                                               RecipeSaveQuota quota, UtcQuotaPeriods periods) {
        return new Authorization(disposition, reservation, quota == null ? null : quota.nextResetAt(periods), quota);
    }

    /** Reads the account's current windows and credits in one request, without charging or writing anything. */
    public ApiFuture<AccountUsage> readUsage(String userId, long dailyLimit, long monthlyLimit) {
        UtcQuotaPeriods periods = UtcQuotaPeriods.at(clock.instant());
        return com.google.api.core.ApiFutures.transform(
                firestore.getAll(dayWindow(userId, periods), monthWindow(userId, periods), account(userId)),
                docs -> {
                    // getAll returns the documents in the order they were asked for
                    DocumentSnapshot account = docs.get(2);
                    Timestamp purchasedAt = account.getTimestamp(LAST_PURCHASED_AT);
                    return new AccountUsage(
                            new RecipeSaveQuota(dailyLimit, readCount(docs.get(0), COUNT),
                                    monthlyLimit, readCount(docs.get(1), COUNT), readCount(account, BALANCE)),
                            periods, account.getLong(CREDITS_TOTAL),
                            purchasedAt == null ? null : instant(purchasedAt));
                },
                com.google.common.util.concurrent.MoreExecutors.directExecutor());
    }

    /**
     * The open reservation for this page, if any (expired ones included). Used by a request that found the
     * page reserved to wait for the holder to settle.
     */
    public ApiFuture<java.util.Optional<Reservation>> findReservation(String userId, String pageKey) {
        DocumentReference save = save(account(userId), pageKey);
        return com.google.api.core.ApiFutures.transform(save.get(),
                snapshot -> snapshot.exists()
                        ? java.util.Optional.of(readReservation(snapshot))
                        : java.util.Optional.<Reservation>empty(),
                com.google.common.util.concurrent.MoreExecutors.directExecutor());
    }

    /**
     * Settles confirmed page success (SPEND) or definitive failure (RELEASE) under the operation ID the
     * caller received from {@link #reserve}. Settling again with the same operation ID returns the
     * recorded outcome; a different outcome fails. Ambiguous storage outcomes must leave the reservation
     * in place until the save can be reconciled.
     */
    public ApiFuture<Settlement> settle(String userId, String pageKey, UUID opId, EntryType outcome) {
        Objects.requireNonNull(opId, "opId");
        Objects.requireNonNull(outcome, "outcome");
        DocumentReference account = account(userId);
        DocumentReference save = save(account, pageKey);
        DocumentReference entry = account.collection(LEDGER).document(opId.toString());
        Instant now = clock.instant();

        return firestore.runTransaction(tx -> {
            DocumentSnapshot recorded = tx.get(entry).get();
            if (recorded.exists()) {
                Settlement settlement = readSettlement(recorded);
                if (settlement.type() != outcome) {
                    throw new IllegalStateException("Recipe save already settled differently");
                }
                return settlement;
            }
            DocumentSnapshot snapshot = tx.get(save).get();
            if (!snapshot.exists()) {
                throw new IllegalStateException("Recipe save reservation is missing");
            }
            Reservation reservation = readReservation(snapshot);
            if (!reservation.opId().equals(opId)) {
                throw new IllegalStateException("Recipe save reservation belongs to another operation");
            }
            String dayKey = snapshot.getString(DAY_WINDOW);
            String monthKey = snapshot.getString(MONTH_WINDOW);
            if (outcome == EntryType.RELEASE) {
                switch (reservation.funding()) {
                    case FREE -> releaseQuota(tx, userId, reservation.authorizedAt(), dayKey, monthKey, now);
                    case PURCHASED -> tx.update(account, BALANCE, FieldValue.increment(1));
                    case UNLIMITED -> { }
                }
            }
            Settlement settlement = new Settlement(outcome, reservation.funding(),
                    reservation.funding() == Funding.UNLIMITED ? 0 : 1);
            Map<String, Object> doc = new HashMap<>();
            doc.put("type", outcome.name());
            doc.put("funding", settlement.funding().name());
            doc.put("amount", settlement.amount());
            doc.put("authorizedAt", timestamp(reservation.authorizedAt()));
            doc.put("settledAt", timestamp(now));
            if (dayKey != null) {
                doc.put(DAY_WINDOW, dayKey);
                doc.put(MONTH_WINDOW, monthKey);
            }
            tx.create(entry, doc);
            tx.delete(save);
            return settlement;
        });
    }

    /** Restores only the windows that are still active; a reset window keeps its new allowance. */
    private void releaseQuota(Transaction tx, String userId, Instant authorizedAt,
                              String dayKey, String monthKey, Instant now)
            throws ExecutionException, InterruptedException {
        UtcQuotaPeriods original = UtcQuotaPeriods.at(authorizedAt);
        DocumentReference day = FirestoreEntitlementRepository.quotaWindow(
                firestore, userId, Operation.RECIPE_EXTRACTION, dayKey);
        DocumentReference month = FirestoreEntitlementRepository.quotaWindow(
                firestore, userId, Operation.RECIPE_EXTRACTION, monthKey);

        // Read both active windows before issuing any transaction writes.
        boolean releaseDay = now.isBefore(original.dayResetsAt());
        boolean releaseMonth = now.isBefore(original.monthResetsAt());
        long dayCount = releaseDay ? reservedCount(tx, day) : 0;
        long monthCount = releaseMonth ? reservedCount(tx, month) : 0;
        if (releaseDay) {
            tx.update(day, COUNT, dayCount - 1);
        }
        if (releaseMonth) {
            tx.update(month, COUNT, monthCount - 1);
        }
    }

    private static long reservedCount(Transaction tx, DocumentReference window)
            throws ExecutionException, InterruptedException {
        long count = readCount(tx.get(window).get(), COUNT);
        if (count == 0) {
            throw new IllegalStateException("Reserved recipe quota is missing");
        }
        return count;
    }

    private static long readCount(DocumentSnapshot snapshot, String field) {
        Long count = snapshot.getLong(field);
        if (count != null && count < 0) {
            throw new IllegalStateException("Invalid recipe billing count");
        }
        return count == null ? 0 : count;
    }

    private static void writeWindow(Transaction tx, DocumentReference window, String userId, String windowKey,
                                    long count, long limit, Instant resetsAt) {
        tx.set(window, Map.of(
                "userId", userId,
                "operation", Operation.RECIPE_EXTRACTION.name(),
                "windowKey", windowKey,
                COUNT, count,
                "limit", limit,
                "resetAt", timestamp(resetsAt),
                "expireAt", timestamp(resetsAt.plus(Duration.ofDays(2)))), SetOptions.merge());
    }

    private DocumentReference dayWindow(String userId, UtcQuotaPeriods periods) {
        return FirestoreEntitlementRepository.quotaWindow(firestore, userId, Operation.RECIPE_EXTRACTION,
                DAY_KEY.format(periods.dayStartsAt()));
    }

    private DocumentReference monthWindow(String userId, UtcQuotaPeriods periods) {
        return FirestoreEntitlementRepository.quotaWindow(firestore, userId, Operation.RECIPE_EXTRACTION,
                MONTH_KEY.format(periods.monthStartsAt()));
    }

    private DocumentReference account(String userId) {
        if (userId == null || userId.isBlank() || userId.contains("/")
                || userId.equals(".") || userId.equals("..")) {
            throw new IllegalArgumentException("Invalid user ID");
        }
        return firestore.collection(ACCOUNTS).document(userId);
    }

    private static DocumentReference save(DocumentReference account, String pageKey) {
        return account.collection(SAVES).document(PageKey.requireValid(pageKey));
    }

    private static Reservation readReservation(DocumentSnapshot save) {
        return new Reservation(Funding.valueOf(save.getString("funding")),
                State.valueOf(save.getString("state")),
                UUID.fromString(save.getString("opId")),
                instant(save.getTimestamp("authorizedAt")),
                instant(save.getTimestamp("expiresAt")));
    }

    private static Settlement readSettlement(DocumentSnapshot entry) {
        Long amount = entry.getLong("amount");
        return new Settlement(EntryType.valueOf(entry.getString("type")),
                Funding.valueOf(entry.getString("funding")),
                amount == null ? 0 : amount);
    }

    private static Instant instant(Timestamp timestamp) {
        return Instant.ofEpochSecond(timestamp.getSeconds(), timestamp.getNanos());
    }

    private static Timestamp timestamp(Instant instant) {
        return Timestamp.ofTimeSecondsAndNanos(instant.getEpochSecond(), instant.getNano());
    }

    /**
     * @param nextResetAt the next daily reset while monthly free quota remains, else the monthly reset
     *                    (null for paid tiers)
     * @param quota       the FREE caller's quota after this call (null for paid tiers)
     */
    public record Authorization(Disposition disposition, Reservation reservation, Instant nextResetAt,
                                RecipeSaveQuota quota) { }

    /**
     * @param creditsTotal    the balance right after the last purchase, null when unknown
     * @param lastPurchasedAt null when unknown
     */
    public record AccountUsage(RecipeSaveQuota quota, UtcQuotaPeriods periods, Long creditsTotal,
                               Instant lastPurchasedAt) { }

    public record Reservation(Funding funding, State state, UUID opId, Instant authorizedAt, Instant expiresAt) { }

    /** Outcome recorded in the ledger. {@code amount} is the number of units spent or released. */
    public record Settlement(EntryType type, Funding funding, long amount) { }

    public enum Disposition { ACQUIRED, JOIN, TAKEOVER, DENIED }

    public enum Funding { FREE, PURCHASED, UNLIMITED }

    /** A reservation document exists only while the save runs. */
    public enum State { RESERVED }

    public enum EntryType { SPEND, RELEASE }
}
