package com.wallet.service;

import com.wallet.dao.LedgerDAO;
import com.wallet.dao.TransactionDAO;
import com.wallet.dao.WalletDAO;
import com.wallet.dto.TransferRequest;
import com.wallet.dto.TransferResponse;
import com.wallet.exception.DuplicateTransactionException;
import com.wallet.exception.ForbiddenException;
import com.wallet.exception.InsufficientBalanceException;
import com.wallet.exception.ResourceNotFoundException;
import com.wallet.exception.WalletFrozenException;
import com.wallet.model.LedgerEntry;
import com.wallet.model.Transaction;
import com.wallet.model.Wallet;
import com.wallet.util.IdempotencyKeyGenerator;
import com.wallet.util.TxManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.util.Optional;

/**
 * CORE service: concurrency-safe, atomic, idempotent P2P transfers.
 *
 * <p>Correctness strategy (defence in depth):
 * <ol>
 *   <li>Single DB transaction owned by {@link TxManager}.</li>
 *   <li>{@code SELECT ... FOR UPDATE} on both wallets serialises
 *       concurrent transfers on the same rows (row-level locking).</li>
 *   <li>Balance re-checked AFTER the lock (no TOCTOU).</li>
 *   <li>Idempotency key checked in code AND enforced by the UNIQUE
 *       constraint in the DB (last line of defence against races).</li>
 *   <li>{@code CHECK (balance >= 0)} in DDL guards even buggy code.</li>
 *   <li>Two ledger rows per transfer give an auditable statement.</li>
 * </ol>
 */
@Service
public class TransferService {

    private static final Logger log = LoggerFactory.getLogger(TransferService.class);

    private final DataSource dataSource;
    private final TxManager txManager;
    private final WalletDAO walletDAO;
    private final TransactionDAO transactionDAO;
    private final LedgerDAO ledgerDAO;

    /** Wires dependencies (tests construct this directly with an H2 pool). */
    public TransferService(DataSource dataSource, TxManager txManager,
                           WalletDAO walletDAO, TransactionDAO transactionDAO, LedgerDAO ledgerDAO) {
        this.dataSource = dataSource;
        this.txManager = txManager;
        this.walletDAO = walletDAO;
        this.transactionDAO = transactionDAO;
        this.ledgerDAO = ledgerDAO;
    }

    /**
     * Executes an atomic P2P transfer (internal/test entry point without caller ownership check).
     *
     * @param req transfer payload
     * @return response with txn id and replay flag
     */
    public TransferResponse transfer(TransferRequest req) {
        return transferInternal(null, req);
    }

    /**
     * Executes an atomic P2P transfer after verifying the authenticated caller owns the source wallet.
     *
     * @param callerUserId authenticated user id
     * @param req          transfer payload
     * @return response with txn id and replay flag
     */
    public TransferResponse transfer(long callerUserId, TransferRequest req) {
        return transferInternal(callerUserId, req);
    }

    private TransferResponse transferInternal(Long callerUserId, TransferRequest req) {
        if (req.getAmount() == null || req.getAmount().compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("Amount must be > 0");
        }
        if (req.getFromWalletId() == null || req.getToWalletId() == null) {
            throw new IllegalArgumentException("Both wallet ids are required");
        }
        if (req.getFromWalletId().equals(req.getToWalletId())) {
            throw new IllegalArgumentException("Source and destination wallets must differ");
        }
        String key = IdempotencyKeyGenerator.resolve(req.getIdempotencyKey());

        return txManager.execute(conn -> {
            try {
                // 0. Ownership check (prevents IDOR before idempotency replay or locking).
                if (callerUserId != null) {
                    Wallet ownerCheck = walletDAO.findById(conn, req.getFromWalletId())
                            .orElseThrow(() -> new ResourceNotFoundException("Source wallet not found"));
                    if (ownerCheck.getUserId() != callerUserId) {
                        throw new ForbiddenException("Access denied: you do not own the source wallet");
                    }
                }

                // 1. Idempotency: a SUCCESS txn with the same key is replayed, never duplicated.
                Optional<Transaction> existing = transactionDAO.findByIdempotencyKey(conn, key);
                if (existing.isPresent()) {
                    Transaction t = existing.get();
                    if ("SUCCESS".equals(t.getStatus())) {
                        log.info("Idempotent replay key={} txn={}", key, t.getTxnId());
                        return new TransferResponse(t.getTxnId(), t.getStatus(), t.getAmount(), true);
                    }
                    throw new DuplicateTransactionException(
                            "Idempotency key already used with status: " + t.getStatus());
                }

                // 2. BEGIN (handled by TxManager) + row-level locks.
                //    Lock ordering by wallet id avoids deadlocks when A->B and B->A race.
                long first = Math.min(req.getFromWalletId(), req.getToWalletId());
                long second = Math.max(req.getFromWalletId(), req.getToWalletId());
                Optional<Wallet> firstWallet = walletDAO.findByIdForUpdate(conn, first);
                Optional<Wallet> secondWallet = walletDAO.findByIdForUpdate(conn, second);

                Wallet from = (first == req.getFromWalletId() ? firstWallet : secondWallet)
                        .orElseThrow(() -> new ResourceNotFoundException("Source wallet not found"));
                Wallet to = (first == req.getToWalletId() ? firstWallet : secondWallet)
                        .orElseThrow(() -> new ResourceNotFoundException("Destination wallet not found"));

                // 3. Validate AFTER locking (balances/ownership/status cannot change under us now).
                if (callerUserId != null && from.getUserId() != callerUserId) {
                    throw new ForbiddenException("Access denied: you do not own the source wallet");
                }
                if (!"ACTIVE".equals(from.getStatus())) {
                    throw new WalletFrozenException("Source wallet is " + from.getStatus());
                }
                if (!"ACTIVE".equals(to.getStatus())) {
                    throw new WalletFrozenException("Destination wallet is " + to.getStatus());
                }
                if (from.getBalance().compareTo(req.getAmount()) < 0) {
                    throw new InsufficientBalanceException(
                            "Insufficient balance: have " + from.getBalance() + ", need " + req.getAmount());
                }

                // 4. Record the transaction BEFORE mutating balances so concurrent duplicate-key
                //    requests cannot adjust balances and then commit on constraint conflict.
                Transaction tx = new Transaction();
                tx.setFromWallet(from.getWalletId());
                tx.setToWallet(to.getWalletId());
                tx.setAmount(req.getAmount());
                tx.setType("P2P");
                tx.setStatus("SUCCESS");
                tx.setIdempotencyKey(key);
                tx.setRemarks(req.getRemarks());
                long txnId;
                try {
                    txnId = transactionDAO.insert(conn, tx);
                } catch (SQLIntegrityConstraintViolationException dup) {
                    conn.rollback();
                    Transaction winner = transactionDAO.findByIdempotencyKey(conn, key)
                            .orElseThrow(() -> new DuplicateTransactionException(
                                    "Idempotency conflict for key: " + key));
                    if (!"SUCCESS".equals(winner.getStatus())) {
                        throw new DuplicateTransactionException(
                                "Idempotency conflict with status: " + winner.getStatus());
                    }
                    log.info("Concurrent idempotent replay key={} txn={}", key, winner.getTxnId());
                    return new TransferResponse(winner.getTxnId(), winner.getStatus(), winner.getAmount(), true);
                }

                // 5. Move money (only reached by the single transaction that won the idempotency insert).
                walletDAO.adjustBalance(conn, from.getWalletId(), req.getAmount().negate());
                walletDAO.adjustBalance(conn, to.getWalletId(), req.getAmount());

                // 6. Append the two ledger lines with post-tx balances.
                Wallet fromAfter = walletDAO.findById(conn, from.getWalletId()).orElseThrow();
                Wallet toAfter = walletDAO.findById(conn, to.getWalletId()).orElseThrow();

                LedgerEntry debit = new LedgerEntry();
                debit.setTxnId(txnId);
                debit.setWalletId(from.getWalletId());
                debit.setEntryType("DEBIT");
                debit.setAmount(req.getAmount());
                debit.setBalanceAfter(fromAfter.getBalance());
                ledgerDAO.insert(conn, debit);

                LedgerEntry credit = new LedgerEntry();
                credit.setTxnId(txnId);
                credit.setWalletId(to.getWalletId());
                credit.setEntryType("CREDIT");
                credit.setAmount(req.getAmount());
                credit.setBalanceAfter(toAfter.getBalance());
                ledgerDAO.insert(conn, credit);

                log.info("Transfer {} -> {} amount={} txn={}",
                        from.getWalletId(), to.getWalletId(), req.getAmount(), txnId);
                // 7. COMMIT (handled by TxManager).
                return new TransferResponse(txnId, "SUCCESS", req.getAmount(), false);
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        });
    }

    /**
     * Fetches a transaction by id (internal/unscoped).
     *
     * @param txnId id
     * @return transaction
     */
    public Transaction get(long txnId) {
        try (Connection conn = dataSource.getConnection()) {
            return transactionDAO.findById(conn, txnId)
                    .orElseThrow(() -> new ResourceNotFoundException("Transaction not found: " + txnId));
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * Fetches a transaction by id after verifying caller is a party to it or an admin.
     *
     * @param callerUserId authenticated user id
     * @param isAdmin      whether caller has ADMIN role
     * @param txnId        transaction id
     * @return transaction
     */
    public Transaction get(long callerUserId, boolean isAdmin, long txnId) {
        try (Connection conn = dataSource.getConnection()) {
            Transaction txn = transactionDAO.findById(conn, txnId)
                    .orElseThrow(() -> new ResourceNotFoundException("Transaction not found: " + txnId));
            if (isAdmin) {
                return txn;
            }
            boolean ownsFrom = txn.getFromWallet() != null && walletDAO.findById(conn, txn.getFromWallet())
                    .map(w -> w.getUserId() == callerUserId).orElse(false);
            boolean ownsTo = txn.getToWallet() != null && walletDAO.findById(conn, txn.getToWallet())
                    .map(w -> w.getUserId() == callerUserId).orElse(false);
            if (!ownsFrom && !ownsTo) {
                throw new ForbiddenException("Access denied to transaction " + txnId);
            }
            return txn;
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
    }
}
