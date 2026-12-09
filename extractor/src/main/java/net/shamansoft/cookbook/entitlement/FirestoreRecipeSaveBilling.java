package net.shamansoft.cookbook.entitlement;

import com.google.api.core.ApiFuture;
import com.google.cloud.Timestamp;
import com.google.cloud.firestore.DocumentReference;
import com.google.cloud.firestore.DocumentSnapshot;
import com.google.cloud.firestore.FieldValue;
import com.google.cloud.firestore.Firestore;
import com.google.cloud.firestore.SetOptions;
import com.google.cloud.firestore.Transaction;
import org.springframework.stereotype.Repository;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ExecutionException;

@Repository
public class FirestoreRecipeSaveBilling {
    private static final String ACCOUNTS = "billing_accounts";
    private static final String SAVES = "recipe_saves";
    private static final String BALANCE = "availableCredits";
    private static final String COUNT = "count";
    private static final DateTimeFormatter DAY_KEY = FirestoreEntitlementRepository.WINDOW_KEY_FORMAT;
    private static final DateTimeFormatter MONTH_KEY = DateTimeFormatter.ofPattern("uuuuMM").withZone(ZoneOffset.UTC);

    private final Firestore firestore;
    private final Clock clock;

    public FirestoreRecipeSaveBilling(Firestore firestore, Clock clock) {
        this.firestore = firestore;
        this.clock = clock;
    }

    /**
     * Reserves funding for one page. Tier must be resolved by the server. Only ACQUIRED
     * grants the new caller permission to start work; retries observe the existing state.
     */
    public ApiFuture<Authorization> reserve(String userId, UUID saveId, String fingerprint,
                                            UserTier tier, long dailyLimit, long monthlyLimit) {
        Objects.requireNonNull(tier, "tier");
        if (Objects.requireNonNull(fingerprint, "fingerprint").isBlank()) {
            throw new IllegalArgumentException("A page fingerprint is required");
        }
        if (tier == UserTier.FREE && (dailyLimit < 0 || monthlyLimit < 0)) {
            throw new IllegalArgumentException("Free recipe quota limits must be nonnegative");
        }
        Instant now = clock.instant();
        UtcQuotaPeriods periods = UtcQuotaPeriods.at(now);
        DocumentReference account = account(userId);
        DocumentReference save = save(account, saveId);

        return firestore.runTransaction(tx -> {
            DocumentSnapshot existing = tx.get(save).get();
            if (existing.exists()) {
                requireFingerprint(existing, fingerprint);
                return new Authorization(Disposition.REPLAY, readReservation(existing), null);
            }

            Funding funding = Funding.UNLIMITED;
            if (tier == UserTier.FREE) {
                DocumentReference day = dayWindow(userId, periods);
                DocumentReference month = monthWindow(userId, periods);
                long dayUsed = readCount(tx.get(day).get(), COUNT);
                long monthUsed = readCount(tx.get(month).get(), COUNT);
                var freeQuota = new RecipeSaveQuota(dailyLimit, dayUsed, monthlyLimit, monthUsed, 0);
                if (freeQuota.funding() == RecipeSaveQuota.Funding.FREE) {
                    writeWindow(tx, day, userId, DAY_KEY.format(periods.dayStartsAt()),
                            dayUsed + 1, dailyLimit, periods.dayResetsAt());
                    writeWindow(tx, month, userId, MONTH_KEY.format(periods.monthStartsAt()),
                            monthUsed + 1, monthlyLimit, periods.monthResetsAt());
                    funding = Funding.FREE;
                } else {
                    long balance = readCount(tx.get(account).get(), BALANCE);
                    if (balance == 0) {
                        return new Authorization(Disposition.DENIED, null, freeQuota.nextResetAt(periods));
                    }
                    tx.update(account, BALANCE, balance - 1);
                    funding = Funding.PURCHASED;
                }
            }

            tx.create(save, Map.of(
                    "fingerprint", fingerprint,
                    "funding", funding.name(),
                    "state", State.RESERVED.name(),
                    "authorizedAt", timestamp(now)));
            return new Authorization(Disposition.ACQUIRED, new Reservation(funding, State.RESERVED), null);
        });
    }

    /**
     * Settles confirmed page success or definitive failure. Ambiguous storage outcomes
     * leave the reservation in place until the save can be reconciled.
     */
    public ApiFuture<Reservation> settle(String userId, UUID saveId, State outcome) {
        if (outcome != State.COMPLETED && outcome != State.RELEASED) {
            throw new IllegalArgumentException("A terminal state is required");
        }
        DocumentReference account = account(userId);
        DocumentReference save = save(account, saveId);
        Instant now = clock.instant();

        return firestore.runTransaction(tx -> {
            DocumentSnapshot snapshot = tx.get(save).get();
            if (!snapshot.exists()) {
                throw new IllegalStateException("Recipe save reservation is missing");
            }
            Reservation reservation = readReservation(snapshot);
            if (reservation.state() == outcome) {
                return reservation;
            }
            if (reservation.state() != State.RESERVED) {
                throw new IllegalStateException("Recipe save already settled differently");
            }
            if (outcome == State.RELEASED) {
                switch (reservation.funding()) {
                    case FREE -> releaseQuota(tx, userId, snapshot.getTimestamp("authorizedAt"), now);
                    case PURCHASED -> tx.update(account, BALANCE, FieldValue.increment(1));
                    case UNLIMITED -> { }
                }
            }
            tx.update(save, "state", outcome.name(), "settledAt", timestamp(now));
            return new Reservation(reservation.funding(), outcome);
        });
    }

    private void releaseQuota(Transaction tx, String userId, Timestamp authorizedAt, Instant now)
            throws ExecutionException, InterruptedException {
        UtcQuotaPeriods original = UtcQuotaPeriods.at(
                Instant.ofEpochSecond(authorizedAt.getSeconds(), authorizedAt.getNanos()));
        DocumentReference day = dayWindow(userId, original);
        DocumentReference month = monthWindow(userId, original);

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

    private static DocumentReference save(DocumentReference account, UUID saveId) {
        return account.collection(SAVES).document(saveId.toString());
    }

    private static void requireFingerprint(DocumentSnapshot save, String fingerprint) {
        if (!fingerprint.equals(save.getString("fingerprint"))) {
            throw new IllegalArgumentException("Save ID already belongs to a different page request");
        }
    }

    private static Reservation readReservation(DocumentSnapshot save) {
        return new Reservation(Funding.valueOf(save.getString("funding")),
                State.valueOf(save.getString("state")));
    }

    private static Timestamp timestamp(Instant instant) {
        return Timestamp.ofTimeSecondsAndNanos(instant.getEpochSecond(), instant.getNano());
    }

    public record Authorization(Disposition disposition, Reservation reservation, Instant nextResetAt) { }

    public record Reservation(Funding funding, State state) { }

    public enum Disposition { ACQUIRED, REPLAY, DENIED }

    public enum Funding { FREE, PURCHASED, UNLIMITED }

    public enum State { RESERVED, COMPLETED, RELEASED }
}
