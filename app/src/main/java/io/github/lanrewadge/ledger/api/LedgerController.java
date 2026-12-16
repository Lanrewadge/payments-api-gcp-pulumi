package io.github.lanrewadge.ledger.api;

import io.github.lanrewadge.ledger.domain.LedgerService;
import io.github.lanrewadge.ledger.domain.Models.Account;
import io.github.lanrewadge.ledger.domain.Models.CurrencyTotals;
import io.github.lanrewadge.ledger.domain.Models.Entry;
import io.github.lanrewadge.ledger.domain.Models.Transfer;
import io.github.lanrewadge.ledger.domain.Models.TransferResult;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
public class LedgerController {

    public record CreateAccountRequest(
            @NotBlank @Size(max = 100) String name,
            @NotNull @Pattern(regexp = "[A-Z]{3}", message = "must be a 3-letter ISO 4217 code") String currency,
            boolean allowNegative) {
    }

    public record TransferRequest(
            @NotNull UUID debitAccountId,
            @NotNull UUID creditAccountId,
            @NotNull @Positive @Max(1_000_000_000_000L) Long amountMinor,
            @NotNull @Pattern(regexp = "[A-Z]{3}", message = "must be a 3-letter ISO 4217 code") String currency,
            @NotBlank @Size(max = 140) String reference) {
    }

    private final LedgerService ledger;

    public LedgerController(LedgerService ledger) {
        this.ledger = ledger;
    }

    @PostMapping("/accounts")
    public ResponseEntity<Account> createAccount(@Valid @RequestBody CreateAccountRequest request) {
        Account account = ledger.createAccount(request.name(), request.currency(), request.allowNegative());
        return ResponseEntity.created(URI.create("/api/v1/accounts/" + account.id())).body(account);
    }

    @GetMapping("/accounts/{id}")
    public Account getAccount(@PathVariable UUID id) {
        return ledger.getAccount(id);
    }

    @GetMapping("/accounts/{id}/entries")
    public List<Entry> accountEntries(@PathVariable UUID id, @RequestParam(defaultValue = "50") int limit) {
        return ledger.accountEntries(id, limit);
    }

    @PostMapping("/transfers")
    public ResponseEntity<Transfer> transfer(@RequestHeader("Idempotency-Key") String idempotencyKey,
                                             @Valid @RequestBody TransferRequest request) {
        TransferResult result = ledger.transfer(idempotencyKey, request.debitAccountId(), request.creditAccountId(),
                request.amountMinor(), request.currency(), request.reference().trim());
        if (result.created()) {
            return ResponseEntity.created(URI.create("/api/v1/transfers/" + result.transfer().id())).body(result.transfer());
        }
        return ResponseEntity.ok().header("Idempotent-Replayed", "true").body(result.transfer());
    }

    @GetMapping("/transfers/{id}")
    public Transfer getTransfer(@PathVariable UUID id) {
        return ledger.getTransfer(id);
    }

    @GetMapping("/ledger/trial-balance")
    public List<CurrencyTotals> trialBalance() {
        return ledger.trialBalance();
    }
}
