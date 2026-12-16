package io.github.lanrewadge.ledger.domain;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Read models returned by the API. Amounts are always integer minor units (e.g. kobo, cents). */
public final class Models {

    private Models() {
    }

    public enum Direction { DEBIT, CREDIT }

    public record Account(UUID id, String name, String currency, boolean allowNegative, long balanceMinor, Instant createdAt) {
    }

    public record Entry(long id, UUID transferId, UUID accountId, Direction direction, long amountMinor, String currency, Instant createdAt) {
    }

    public record Transfer(UUID id, UUID debitAccountId, UUID creditAccountId, long amountMinor, String currency,
                           String reference, Instant createdAt, List<Entry> entries) {
    }

    public record TransferResult(Transfer transfer, boolean created) {
    }

    public record CurrencyTotals(String currency, long totalDebitsMinor, long totalCreditsMinor, boolean balanced) {
    }
}
