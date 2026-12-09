package net.shamansoft.cookbook.entitlement;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Instant;
import java.time.OffsetDateTime;

import static org.assertj.core.api.Assertions.assertThat;

class RecipeSaveQuotaTest {

    @ParameterizedTest
    @CsvSource({
            "2026-04-30T23:59:59.999999999Z, 2026-04-30, 2026-05-01, 2026-04-01, 2026-05-01",
            "2026-05-01T00:00:00Z,           2026-05-01, 2026-05-02, 2026-05-01, 2026-06-01",
            "2028-02-28T23:59:59Z,           2028-02-28, 2028-02-29, 2028-02-01, 2028-03-01",
            "2028-02-29T00:00:00Z,           2028-02-29, 2028-03-01, 2028-02-01, 2028-03-01",
            "2027-02-28T23:59:59Z,           2027-02-28, 2027-03-01, 2027-02-01, 2027-03-01",
            "2026-12-31T23:59:59Z,           2026-12-31, 2027-01-01, 2026-12-01, 2027-01-01"
    })
    void findsUtcCalendarBoundaries(
            String now, String dayStart, String dayReset, String monthStart, String monthReset) {
        UtcQuotaPeriods periods = UtcQuotaPeriods.at(Instant.parse(now));

        assertThat(periods.dayStartsAt()).isEqualTo(midnight(dayStart));
        assertThat(periods.dayResetsAt()).isEqualTo(midnight(dayReset));
        assertThat(periods.monthStartsAt()).isEqualTo(midnight(monthStart));
        assertThat(periods.monthResetsAt()).isEqualTo(midnight(monthReset));
    }

    @Test
    void usesUtcWhenTheLocalDateIsInThePreviousMonth() {
        Instant now = OffsetDateTime.parse("2026-04-30T17:00:00-07:00").toInstant();

        UtcQuotaPeriods periods = UtcQuotaPeriods.at(now);

        assertThat(periods.dayStartsAt()).isEqualTo(midnight("2026-05-01"));
        assertThat(periods.monthStartsAt()).isEqualTo(midnight("2026-05-01"));
    }

    @ParameterizedTest
    @CsvSource({
            "5, 0, 10, 9, 3, 1, 1, FREE,      2026-06-20",
            "5, 4, 10, 4, 0, 1, 6, FREE,      2026-06-20",
            "5, 5, 10, 9, 3, 0, 1, PURCHASED, 2026-06-20",
            "5, 5, 10, 9, 0, 0, 1, DENIED,    2026-06-20",
            "5, 2, 10,10, 3, 0, 0, PURCHASED, 2026-07-01",
            "5, 2, 10,10, 0, 0, 0, DENIED,    2026-07-01",
            "5, 6, 10,11, 0, 0, 0, DENIED,    2026-07-01",
            "0, 0, 10, 0, 1, 0,10, PURCHASED, 2026-06-20",
            "5, 0,  0, 0, 1, 0, 0, PURCHASED, 2026-07-01"
    })
    void choosesFundingAndReset(
            long dailyLimit, long dailyUsed, long monthlyLimit, long monthlyUsed, long purchasedBalance,
            long usableFreeToday, long remainingFreeThisMonth, RecipeSaveQuota.Funding funding, String reset) {
        var quota = new RecipeSaveQuota(dailyLimit, dailyUsed, monthlyLimit, monthlyUsed, purchasedBalance);
        var periods = UtcQuotaPeriods.at(Instant.parse("2026-06-19T13:00:00Z"));

        assertThat(quota.usableFreeToday()).isEqualTo(usableFreeToday);
        assertThat(quota.remainingFreeThisMonth()).isEqualTo(remainingFreeThisMonth);
        assertThat(quota.funding()).isEqualTo(funding);
        assertThat(quota.nextResetAt(periods)).isEqualTo(midnight(reset));
    }

    private static Instant midnight(String date) {
        return Instant.parse(date + "T00:00:00Z");
    }
}
