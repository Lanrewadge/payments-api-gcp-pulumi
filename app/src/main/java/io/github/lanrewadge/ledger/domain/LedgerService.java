package io.github.lanrewadge.ledger.domain;

import io.github.lanrewadge.ledger.domain.Models.Account;
import io.github.lanrewadge.ledger.domain.Models.CurrencyTotals;
import io.github.lanrewadge.ledger.domain.Models.Direction;
import io.github.lanrewadge.ledger.domain.Models.Entry;
import io.github.lanrewadge.ledger.domain.Models.Transfer;
import io.github.lanrewadge.ledger.domain.Models.TransferResult;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Double-entry ledger: balance = credits - debits, so the debit side pays; only allow_negative accounts may go below zero. */
@Service
public class LedgerService {

    private static final String BALANCE_SQL =
            "COALESCE(SUM(CASE e.direction WHEN 'CREDIT' THEN e.amount_minor ELSE -e.amount_minor END), 0)";

    private final JdbcClient jdbc;

    public LedgerService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public Account createAccount(String name, String currency, boolean allowNegative) {
        UUID id = UUID.randomUUID();
        jdbc.sql("INSERT INTO accounts (id, name, currency, allow_negative) VALUES (:id, :name, :currency, :allowNegative)")
                .param("id", id).param("name", name.trim()).param("currency", currency).param("allowNegative", allowNegative)
                .update();
        return getAccount(id);
    }

    @Transactional(readOnly = true)
    public Account getAccount(UUID id) {
        return jdbc.sql("""
                        SELECT a.id, a.name, a.currency, a.allow_negative, a.created_at, %s AS balance
                          FROM accounts a LEFT JOIN ledger_entries e ON e.account_id = a.id
                         WHERE a.id = :id
                         GROUP BY a.id""".formatted(BALANCE_SQL))
                .param("id", id)
                .query((rs, n) -> new Account(rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("currency"),
                        rs.getBoolean("allow_negative"), rs.getLong("balance"), rs.getTimestamp("created_at").toInstant()))
                .optional()
                .orElseThrow(() -> LedgerException.notFound("account " + id + " does not exist"));
    }

    @Transactional(readOnly = true)
    public List<Entry> accountEntries(UUID accountId, int limit) {
        getAccount(accountId);
        return jdbc.sql("SELECT * FROM ledger_entries WHERE account_id = :id ORDER BY id DESC LIMIT :limit")
                .param("id", accountId).param("limit", Math.clamp(limit, 1, 200))
                .query(LedgerService::mapEntry)
                .list();
    }

    /** Moves money debit -> credit; the same Idempotency-Key and body replays the original, a different body is rejected. */
    @Transactional
    public TransferResult transfer(String idempotencyKey, UUID debitId, UUID creditId, long amountMinor, String currency,
                                   String reference) {
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 255) {
            throw LedgerException.badRequest("Idempotency-Key header must be 1-255 characters");
        }
        String hash = requestHash(debitId, creditId, amountMinor, currency, reference);

        Optional<TransferResult> replay = replayIfSeen(idempotencyKey, hash);
        if (replay.isPresent()) {
            return replay.get();
        }
        if (debitId.equals(creditId)) {
            throw LedgerException.rejected("Invalid transfer", "debit and credit accounts must be different", Map.of());
        }

        // Lock both accounts in a fixed order so concurrent transfers serialise without deadlocks
        List<LockedAccount> locked = jdbc.sql("SELECT id, currency, allow_negative FROM accounts WHERE id IN (:a, :b) ORDER BY id FOR UPDATE")
                .param("a", debitId).param("b", creditId)
                .query((rs, n) -> new LockedAccount(rs.getObject("id", UUID.class), rs.getString("currency"), rs.getBoolean("allow_negative")))
                .list();
        if (locked.size() != 2) {
            throw LedgerException.notFound("debit or credit account does not exist");
        }

        // A concurrent request with the same key may have committed while we waited for the locks
        replay = replayIfSeen(idempotencyKey, hash);
        if (replay.isPresent()) {
            return replay.get();
        }

        for (LockedAccount account : locked) {
            if (!account.currency().equals(currency)) {
                throw LedgerException.rejected("Currency mismatch",
                        "account " + account.id() + " holds " + account.currency() + ", not " + currency,
                        Map.of("accountId", account.id(), "accountCurrency", account.currency()));
            }
        }
        LockedAccount debit = locked.stream().filter(a -> a.id().equals(debitId)).findFirst().orElseThrow();
        if (!debit.allowNegative()) {
            long available = balanceOf(debitId);
            if (available < amountMinor) {
                throw LedgerException.rejected("Insufficient funds", "the debit account cannot cover this transfer",
                        Map.of("availableMinor", available, "requestedMinor", amountMinor));
            }
        }

        UUID transferId = UUID.randomUUID();
        int inserted = jdbc.sql("""
                        INSERT INTO transfers (id, idempotency_key, request_hash, debit_account_id, credit_account_id, amount_minor, currency, reference)
                        VALUES (:id, :key, :hash, :debit, :credit, :amount, :currency, :reference)
                        ON CONFLICT (idempotency_key) DO NOTHING""")
                .param("id", transferId).param("key", idempotencyKey).param("hash", hash).param("debit", debitId)
                .param("credit", creditId).param("amount", amountMinor).param("currency", currency).param("reference", reference)
                .update();
        if (inserted == 0) {
            return replayIfSeen(idempotencyKey, hash).orElseThrow();
        }

        insertEntry(transferId, debitId, Direction.DEBIT, amountMinor, currency);
        insertEntry(transferId, creditId, Direction.CREDIT, amountMinor, currency);
        return new TransferResult(getTransfer(transferId), true);
    }

    @Transactional(readOnly = true)
    public Transfer getTransfer(UUID id) {
        List<Entry> entries = jdbc.sql("SELECT * FROM ledger_entries WHERE transfer_id = :id ORDER BY id")
                .param("id", id).query(LedgerService::mapEntry).list();
        return jdbc.sql("SELECT * FROM transfers WHERE id = :id")
                .param("id", id)
                .query((rs, n) -> new Transfer(rs.getObject("id", UUID.class), rs.getObject("debit_account_id", UUID.class),
                        rs.getObject("credit_account_id", UUID.class), rs.getLong("amount_minor"), rs.getString("currency"),
                        rs.getString("reference"), rs.getTimestamp("created_at").toInstant(), entries))
                .optional()
                .orElseThrow(() -> LedgerException.notFound("transfer " + id + " does not exist"));
    }

    /** Sum of all debits and credits per currency; a correct double-entry ledger is always balanced. */
    @Transactional(readOnly = true)
    public List<CurrencyTotals> trialBalance() {
        return jdbc.sql("""
                        SELECT currency,
                               COALESCE(SUM(amount_minor) FILTER (WHERE direction = 'DEBIT'), 0)  AS debits,
                               COALESCE(SUM(amount_minor) FILTER (WHERE direction = 'CREDIT'), 0) AS credits
                          FROM ledger_entries GROUP BY currency ORDER BY currency""")
                .query((rs, n) -> new CurrencyTotals(rs.getString("currency"), rs.getLong("debits"), rs.getLong("credits"),
                        rs.getLong("debits") == rs.getLong("credits")))
                .list();
    }

    private Optional<TransferResult> replayIfSeen(String idempotencyKey, String hash) {
        return jdbc.sql("SELECT id, request_hash FROM transfers WHERE idempotency_key = :key")
                .param("key", idempotencyKey)
                .query((rs, n) -> {
                    if (!rs.getString("request_hash").equals(hash)) {
                        throw LedgerException.idempotencyConflict();
                    }
                    return rs.getObject("id", UUID.class);
                })
                .optional()
                .map(id -> new TransferResult(getTransfer(id), false));
    }

    private long balanceOf(UUID accountId) {
        return jdbc.sql("SELECT " + BALANCE_SQL + " FROM ledger_entries e WHERE e.account_id = :id")
                .param("id", accountId).query(Long.class).single();
    }

    private void insertEntry(UUID transferId, UUID accountId, Direction direction, long amountMinor, String currency) {
        jdbc.sql("INSERT INTO ledger_entries (transfer_id, account_id, direction, amount_minor, currency) VALUES (:t, :a, :d, :amount, :c)")
                .param("t", transferId).param("a", accountId).param("d", direction.name()).param("amount", amountMinor).param("c", currency)
                .update();
    }

    private static Entry mapEntry(ResultSet rs, int rowNum) throws SQLException {
        return new Entry(rs.getLong("id"), rs.getObject("transfer_id", UUID.class), rs.getObject("account_id", UUID.class),
                Direction.valueOf(rs.getString("direction")), rs.getLong("amount_minor"), rs.getString("currency"),
                rs.getTimestamp("created_at").toInstant());
    }

    private static String requestHash(UUID debitId, UUID creditId, long amountMinor, String currency, String reference) {
        try {
            String canonical = String.join("|", debitId.toString(), creditId.toString(), Long.toString(amountMinor), currency, reference);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private record LockedAccount(UUID id, String currency, boolean allowNegative) {
    }
}
