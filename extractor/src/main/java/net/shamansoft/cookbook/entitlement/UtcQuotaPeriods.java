package net.shamansoft.cookbook.entitlement;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;

/** Calendar windows whose start is inclusive and whose reset is exclusive. */
public record UtcQuotaPeriods(
        Instant dayStartsAt,
        Instant dayResetsAt,
        Instant monthStartsAt,
        Instant monthResetsAt
) {
    public static UtcQuotaPeriods at(Instant now) {
        LocalDate day = LocalDate.ofInstant(now, ZoneOffset.UTC);
        LocalDate monthStart = day.withDayOfMonth(1);
        return new UtcQuotaPeriods(
                midnight(day), midnight(day.plusDays(1)),
                midnight(monthStart), midnight(monthStart.plusMonths(1)));
    }

    private static Instant midnight(LocalDate date) {
        return date.atStartOfDay().toInstant(ZoneOffset.UTC);
    }
}
