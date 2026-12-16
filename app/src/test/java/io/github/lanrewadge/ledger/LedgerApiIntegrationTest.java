package io.github.lanrewadge.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import io.github.lanrewadge.ledger.domain.LedgerException;
import io.github.lanrewadge.ledger.domain.LedgerService;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class LedgerApiIntegrationTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    LedgerService ledger;

    @Autowired
    JdbcClient jdbc;

    @Test
    void transferMovesMoneyAndWritesOneDebitAndOneCredit() throws Exception {
        String settlement = account("Settlement", "NGN", true);
        String alice = account("Alice", "NGN", false);
        String bob = account("Bob", "NGN", false);

        transfer(settlement, alice, 10_000, "NGN", key()).andExpect(status().isCreated());
        transfer(alice, bob, 2_500, "NGN", key())
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.entries.length()").value(2))
                .andExpect(jsonPath("$.entries[0].direction").value("DEBIT"))
                .andExpect(jsonPath("$.entries[0].accountId").value(alice))
                .andExpect(jsonPath("$.entries[1].direction").value("CREDIT"))
                .andExpect(jsonPath("$.entries[1].accountId").value(bob));

        assertThat(balance(alice)).isEqualTo(7_500);
        assertThat(balance(bob)).isEqualTo(2_500);
        assertThat(balance(settlement)).isEqualTo(-10_000);
        assertThat(ledger.trialBalance()).allSatisfy(totals -> assertThat(totals.balanced()).isTrue());
    }

    @Test
    void retryWithSameIdempotencyKeyReturnsOriginalTransferWithoutMovingMoneyTwice() throws Exception {
        String settlement = account("Settlement", "NGN", true);
        String alice = account("Alice", "NGN", false);
        String key = key();

        String first = transfer(settlement, alice, 5_000, "NGN", key).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        transfer(settlement, alice, 5_000, "NGN", key)
                .andExpect(status().isOk())
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andExpect(jsonPath("$.id").value((String) JsonPath.read(first, "$.id")));

        assertThat(balance(alice)).isEqualTo(5_000);
    }

    @Test
    void reusingIdempotencyKeyWithDifferentBodyIsRejected() throws Exception {
        String settlement = account("Settlement", "NGN", true);
        String alice = account("Alice", "NGN", false);
        String key = key();

        transfer(settlement, alice, 5_000, "NGN", key).andExpect(status().isCreated());
        transfer(settlement, alice, 9_999, "NGN", key)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.title").value("Idempotency key reused"));
        assertThat(balance(alice)).isEqualTo(5_000);
    }

    @Test
    void insufficientFundsIsRejectedAndNothingIsWritten() throws Exception {
        String alice = account("Alice", "NGN", false);
        String bob = account("Bob", "NGN", false);

        transfer(alice, bob, 1, "NGN", key())
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.title").value("Insufficient funds"))
                .andExpect(jsonPath("$.availableMinor").value(0));
        assertThat(jdbc.sql("SELECT count(*) FROM ledger_entries WHERE account_id IN (:a, :b)")
                .param("a", UUID.fromString(alice)).param("b", UUID.fromString(bob)).query(Long.class).single()).isZero();
    }

    @Test
    void invalidRequestsAreRejected() throws Exception {
        String settlement = account("Settlement", "NGN", true);
        String alice = account("Alice", "NGN", false);
        String dollars = account("Dollar wallet", "USD", false);

        transfer(settlement, alice, 0, "NGN", key()).andExpect(status().isBadRequest());
        transfer(settlement, dollars, 100, "NGN", key()).andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.title").value("Currency mismatch"));
        transfer(alice, alice, 100, "NGN", key()).andExpect(status().isUnprocessableContent());
        mvc.perform(post("/api/v1/transfers").header("Idempotency-Key", key()).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"debitAccountId":"%s","creditAccountId":"%s","amountMinor":10.5,"currency":"NGN","reference":"r"}"""
                                .formatted(settlement, alice)))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/transfers").contentType(MediaType.APPLICATION_JSON)
                        .content(body(settlement, alice, 100, "NGN")))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/accounts/" + UUID.randomUUID())).andExpect(status().isNotFound());
    }

    @Test
    void concurrentTransfersNeverOverdrawAnAccount() throws Exception {
        String settlement = account("Settlement", "NGN", true);
        UUID alice = UUID.fromString(account("Alice", "NGN", false));
        UUID bob = UUID.fromString(account("Bob", "NGN", false));
        transfer(settlement, alice.toString(), 5_000, "NGN", key()).andExpect(status().isCreated());

        AtomicInteger succeeded = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();
        try (var pool = Executors.newFixedThreadPool(10)) {
            pool.invokeAll(IntStream.range(0, 20).<Callable<Void>>mapToObj(i -> () -> {
                try {
                    ledger.transfer(key(), alice, bob, 1_000, "NGN", "concurrent-" + i);
                    succeeded.incrementAndGet();
                } catch (LedgerException e) {
                    rejected.incrementAndGet();
                }
                return null;
            }).toList());
        }

        assertThat(succeeded.get()).isEqualTo(5);
        assertThat(rejected.get()).isEqualTo(15);
        assertThat(balance(alice.toString())).isZero();
        assertThat(balance(bob.toString())).isEqualTo(5_000);
    }

    @Test
    void ledgerEntriesAreAppendOnly() throws Exception {
        String settlement = account("Settlement", "NGN", true);
        String alice = account("Alice", "NGN", false);
        transfer(settlement, alice, 1_000, "NGN", key()).andExpect(status().isCreated());

        assertThatThrownBy(() -> jdbc.sql("UPDATE ledger_entries SET amount_minor = 1 WHERE account_id = :a")
                .param("a", UUID.fromString(alice)).update())
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("append-only");
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM ledger_entries WHERE account_id = :a")
                .param("a", UUID.fromString(alice)).update())
                .isInstanceOf(DataAccessException.class);
    }

    @Test
    void healthEndpointsAreUp() throws Exception {
        mvc.perform(get("/actuator/health/liveness")).andExpect(status().isOk());
        mvc.perform(get("/actuator/health/readiness")).andExpect(status().isOk());
    }

    private String account(String name, String currency, boolean allowNegative) throws Exception {
        String json = mvc.perform(post("/api/v1/accounts").contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"%s","currency":"%s","allowNegative":%s}""".formatted(name, currency, allowNegative)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(json, "$.id");
    }

    private ResultActions transfer(String debit, String credit, long amount, String currency, String key) throws Exception {
        return mvc.perform(post("/api/v1/transfers").header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON)
                .content(body(debit, credit, amount, currency)));
    }

    private static String body(String debit, String credit, long amount, String currency) {
        return """
                {"debitAccountId":"%s","creditAccountId":"%s","amountMinor":%d,"currency":"%s","reference":"test transfer"}"""
                .formatted(debit, credit, amount, currency);
    }

    private long balance(String accountId) throws Exception {
        String json = mvc.perform(get("/api/v1/accounts/" + accountId)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return ((Number) JsonPath.read(json, "$.balanceMinor")).longValue();
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }
}
