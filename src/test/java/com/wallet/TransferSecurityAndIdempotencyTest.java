package com.wallet;

import com.wallet.controller.TransferController;
import com.wallet.dao.LedgerDAO;
import com.wallet.dao.TransactionDAO;
import com.wallet.dao.WalletDAO;
import com.wallet.dto.TransferRequest;
import com.wallet.dto.TransferResponse;
import com.wallet.exception.GlobalExceptionHandler;
import com.wallet.security.JwtAuthFilter;
import com.wallet.service.TransferService;
import com.wallet.util.TxManager;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Regression tests for:
 * 1. TransferController IDOR protection (403 Forbidden on cross-user wallet/txn access).
 * 2. Concurrent same-idempotency-key transfers (never double-debit or commit duplicate mutations).
 */
class TransferSecurityAndIdempotencyTest {

    private DataSource dataSource;
    private WalletDAO walletDAO;
    private TransactionDAO transactionDAO;
    private TransferService transferService;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:sec_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1;MODE=MySQL;LOCK_TIMEOUT=60000");
        ds.setUser("sa");
        ds.setPassword("");
        this.dataSource = ds;
        TransferServiceTest.createSchema(ds);

        walletDAO = new WalletDAO();
        transactionDAO = new TransactionDAO();
        LedgerDAO ledgerDAO = new LedgerDAO();
        transferService = new TransferService(ds, new TxManager(ds), walletDAO, transactionDAO, ledgerDAO);

        mockMvc = MockMvcBuilders
                .standaloneSetup(new TransferController(transferService))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            s.execute("INSERT INTO users (name, email, password_hash) VALUES "
                    + "('Alice','alice@t.com','x'),"
                    + "('Bob','bob@t.com','x'),"
                    + "('Charlie','charlie@t.com','x'),"
                    + "('Dave','dave@t.com','x')");
            s.execute("INSERT INTO wallets (user_id, balance) VALUES "
                    + "(1, 1000.00), (2, 500.00), (3, 1000.00), (4, 500.00)");
        }
    }

    private BigDecimal balance(long walletId) throws SQLException {
        try (Connection c = dataSource.getConnection()) {
            return walletDAO.findById(c, walletId).orElseThrow().getBalance();
        }
    }

    /** Caller authenticated as User 2 cannot transfer funds out of User 1's wallet (403 Forbidden). */
    @Test
    void crossUserTransferBlockedWith403() throws Exception {
        String body = "{\"fromWalletId\":1,\"toWalletId\":2,\"amount\":250.00,\"remarks\":\"steal\"}";

        mockMvc.perform(post("/api/transfer")
                        .requestAttr(JwtAuthFilter.ATTR_USER_ID, 2L)
                        .requestAttr(JwtAuthFilter.ATTR_ROLES, List.of("USER"))
                        .header("X-Idempotency-Key", "idor-attempt-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403));

        assertEquals(0, new BigDecimal("1000.00").compareTo(balance(1)));
        assertEquals(0, new BigDecimal("500.00").compareTo(balance(2)));
    }

    /** Owner of source wallet can transfer normally and non-participant cannot read txn (403). */
    @Test
    void ownerTransferSucceedsAndThirdPartyCannotReadTxn() throws Exception {
        String body = "{\"fromWalletId\":1,\"toWalletId\":2,\"amount\":100.00,\"remarks\":\"ok\"}";

        mockMvc.perform(post("/api/transfer")
                        .requestAttr(JwtAuthFilter.ATTR_USER_ID, 1L)
                        .requestAttr(JwtAuthFilter.ATTR_ROLES, List.of("USER"))
                        .header("X-Idempotency-Key", "owner-ok-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.idempotentReplay").value(false));

        long txnId;
        try (Connection c = dataSource.getConnection()) {
            txnId = transactionDAO.findByIdempotencyKey(c, "owner-ok-1").orElseThrow().getTxnId();
        }

        // Participant (sender=1, receiver=2) and ADMIN can read; unrelated user=3 gets 403.
        mockMvc.perform(get("/api/transfer/" + txnId)
                        .requestAttr(JwtAuthFilter.ATTR_USER_ID, 1L)
                        .requestAttr(JwtAuthFilter.ATTR_ROLES, List.of("USER")))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/transfer/" + txnId)
                        .requestAttr(JwtAuthFilter.ATTR_USER_ID, 2L)
                        .requestAttr(JwtAuthFilter.ATTR_ROLES, List.of("USER")))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/transfer/" + txnId)
                        .requestAttr(JwtAuthFilter.ATTR_USER_ID, 3L)
                        .requestAttr(JwtAuthFilter.ATTR_ROLES, List.of("USER")))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/api/transfer/" + txnId)
                        .requestAttr(JwtAuthFilter.ATTR_USER_ID, 3L)
                        .requestAttr(JwtAuthFilter.ATTR_ROLES, List.of("ADMIN")))
                .andExpect(status().isOk());
    }

    /**
     * Replaying the exact same idempotency key concurrently across DIFFERENT wallet pairs
     * (where FOR UPDATE locks do not serialize threads) must commit only ONE transaction
     * and conserve total balances across all wallets.
     */
    @Test
    void concurrentDuplicateIdempotencyAcrossDifferentWalletsDoesNotDoubleCommit() throws Exception {
        int threads = 10;
        String sharedKey = "shared-race-key-1";
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<TransferResponse>> futures = new ArrayList<>();

        for (int i = 0; i < threads; i++) {
            final long fromId = (i % 2 == 0) ? 1L : 3L;
            final long toId = (i % 2 == 0) ? 2L : 4L;
            futures.add(pool.submit(() -> {
                ready.countDown();
                start.await(15, TimeUnit.SECONDS);
                TransferRequest r = new TransferRequest();
                r.setFromWalletId(fromId);
                r.setToWalletId(toId);
                r.setAmount(new BigDecimal("100.00"));
                r.setIdempotencyKey(sharedKey);
                r.setRemarks("concurrent replay");
                return transferService.transfer(r);
            }));
        }

        assertTrue(ready.await(15, TimeUnit.SECONDS));
        start.countDown();

        List<TransferResponse> responses = new ArrayList<>();
        for (Future<TransferResponse> f : futures) {
            responses.add(f.get(30, TimeUnit.SECONDS));
        }
        pool.shutdown();
        assertTrue(pool.awaitTermination(15, TimeUnit.SECONDS));

        long winningTxnId = responses.get(0).getTxnId();
        int freshCount = 0;
        int replayCount = 0;
        for (TransferResponse resp : responses) {
            assertEquals(winningTxnId, resp.getTxnId());
            assertEquals("SUCCESS", resp.getStatus());
            if (resp.isIdempotentReplay()) {
                replayCount++;
            } else {
                freshCount++;
            }
        }
        assertEquals(1, freshCount, "exactly one request must execute the transfer");
        assertEquals(threads - 1, replayCount, "all concurrent duplicates must replay");

        try (Connection c = dataSource.getConnection()) {
            assertEquals(1, transactionDAO.countByIdempotencyKey(c, sharedKey));
        }

        // Only ONE of (1->2) or (3->4) moved 100.00; total across wallets 1+2 is 1500 and 3+4 is 1500,
        // and total debited across wallets 1 and 3 combined must be exactly 100.00.
        BigDecimal debited = new BigDecimal("2000.00").subtract(balance(1).add(balance(3)));
        BigDecimal credited = balance(2).add(balance(4)).subtract(new BigDecimal("1000.00"));
        assertEquals(0, new BigDecimal("100.00").compareTo(debited), "must debit exactly once");
        assertEquals(0, new BigDecimal("100.00").compareTo(credited), "must credit exactly once");
    }
}
