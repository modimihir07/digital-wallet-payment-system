package com.wallet.controller;

import com.wallet.dto.TransferRequest;
import com.wallet.dto.TransferResponse;
import com.wallet.exception.ForbiddenException;
import com.wallet.model.Transaction;
import com.wallet.security.JwtAuthFilter;
import com.wallet.service.TransferService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * P2P transfer endpoints.
 */
@RestController
@RequestMapping("/api/transfer")
public class TransferController {

    private final TransferService transferService;

    /** Wires the service. */
    public TransferController(TransferService transferService) {
        this.transferService = transferService;
    }

    private static long requireUserId(HttpServletRequest req) {
        Object attr = req.getAttribute(JwtAuthFilter.ATTR_USER_ID);
        if (!(attr instanceof Long userId)) {
            throw new ForbiddenException("Authenticated user identity required");
        }
        return userId;
    }

    @SuppressWarnings("unchecked")
    private static boolean isAdmin(HttpServletRequest req) {
        Object attr = req.getAttribute(JwtAuthFilter.ATTR_ROLES);
        if (attr instanceof List<?> roles) {
            return roles.contains("ADMIN") || roles.contains("ROLE_ADMIN");
        }
        return false;
    }

    /**
     * Executes a transfer on behalf of the authenticated caller. Prefers the
     * X-Idempotency-Key header; falls back to the body field; generates a UUID
     * when both are absent.
     *
     * @param httpReq    HTTP request with authenticated user attributes
     * @param req        payload
     * @param idemHeader optional header key
     * @return transfer result
     */
    @PostMapping
    public ResponseEntity<TransferResponse> transfer(
            HttpServletRequest httpReq,
            @Valid @RequestBody TransferRequest req,
            @RequestHeader(value = "X-Idempotency-Key", required = false) String idemHeader) {
        long callerUserId = requireUserId(httpReq);
        if ((req.getIdempotencyKey() == null || req.getIdempotencyKey().isBlank()) && idemHeader != null) {
            req.setIdempotencyKey(idemHeader);
        }
        return ResponseEntity.ok(transferService.transfer(callerUserId, req));
    }

    /**
     * Fetches a transaction if the caller is a participant or an admin.
     *
     * @param httpReq HTTP request with authenticated user attributes
     * @param txnId   id
     * @return transaction
     */
    @GetMapping("/{txnId}")
    public ResponseEntity<Transaction> get(HttpServletRequest httpReq, @PathVariable("txnId") long txnId) {
        long callerUserId = requireUserId(httpReq);
        return ResponseEntity.ok(transferService.get(callerUserId, isAdmin(httpReq), txnId));
    }
}
