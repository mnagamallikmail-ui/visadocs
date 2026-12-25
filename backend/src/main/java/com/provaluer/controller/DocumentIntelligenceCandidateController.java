package com.provaluer.controller;

import com.provaluer.dto.DocIntelDtos;
import com.provaluer.security.UserDetailsImpl;
import com.provaluer.service.DocumentIntelligenceCandidateService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;
import java.util.NoSuchElementException;

/**
 * Phase 3B candidate verification APIs.
 * Feature-flagged OFF by default; enforces JWT, RBAC, order state, allowlist,
 * authority rank protection, optimistic concurrency, and PII-minimized audit logs.
 */
@RestController
@RequestMapping("/api/v1/orders/{orderId}/intel-candidates")
public class DocumentIntelligenceCandidateController {

    private final DocumentIntelligenceCandidateService candidateService;

    public DocumentIntelligenceCandidateController(DocumentIntelligenceCandidateService candidateService) {
        this.candidateService = candidateService;
    }

    @GetMapping
    @PreAuthorize("hasAnyRole('PA', 'SPA', 'ADMIN', 'SUPER_ADMIN')")
    public ResponseEntity<?> listCandidates(@PathVariable Long orderId) {
        try {
            return ResponseEntity.ok(candidateService.listCandidates(orderId, getCurrentPrincipal()));
        } catch (ResponseStatusException e) {
            return ResponseEntity.status(e.getStatusCode())
                    .body(Map.of("error", e.getReason() != null ? e.getReason() : "Request rejected"));
        } catch (AccessDeniedException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("error", e.getMessage()));
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
        }
    }

    @PostMapping("/{cid}/confirm")
    @PreAuthorize("hasAnyRole('PA', 'SPA', 'ADMIN', 'SUPER_ADMIN')")
    public ResponseEntity<?> confirmCandidate(
            @PathVariable Long orderId,
            @PathVariable Long cid,
            @RequestBody DocIntelDtos.ConfirmCandidateRequest request) {
        try {
            return ResponseEntity.ok(candidateService.confirmCandidate(orderId, cid, request, getCurrentPrincipal()));
        } catch (ResponseStatusException e) {
            return ResponseEntity.status(e.getStatusCode())
                    .body(Map.of("error", e.getReason() != null ? e.getReason() : "Request rejected"));
        } catch (AccessDeniedException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("error", e.getMessage()));
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
        }
    }

    @PostMapping("/{cid}/reject")
    @PreAuthorize("hasAnyRole('PA', 'SPA', 'ADMIN', 'SUPER_ADMIN')")
    public ResponseEntity<?> rejectCandidate(
            @PathVariable Long orderId,
            @PathVariable Long cid,
            @RequestBody DocIntelDtos.RejectCandidateRequest request) {
        try {
            return ResponseEntity.ok(candidateService.rejectCandidate(orderId, cid, request, getCurrentPrincipal()));
        } catch (ResponseStatusException e) {
            return ResponseEntity.status(e.getStatusCode())
                    .body(Map.of("error", e.getReason() != null ? e.getReason() : "Request rejected"));
        } catch (AccessDeniedException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("error", e.getMessage()));
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
        }
    }

    @PostMapping("/{cid}/reopen")
    @PreAuthorize("hasAnyRole('PA', 'SPA', 'ADMIN', 'SUPER_ADMIN')")
    public ResponseEntity<?> reopenCandidate(
            @PathVariable Long orderId,
            @PathVariable Long cid,
            @RequestBody DocIntelDtos.ReopenCandidateRequest request) {
        try {
            return ResponseEntity.ok(candidateService.reopenCandidate(orderId, cid, request, getCurrentPrincipal()));
        } catch (ResponseStatusException e) {
            return ResponseEntity.status(e.getStatusCode())
                    .body(Map.of("error", e.getReason() != null ? e.getReason() : "Request rejected"));
        } catch (AccessDeniedException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("error", e.getMessage()));
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
        }
    }

    private UserDetailsImpl getCurrentPrincipal() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof UserDetailsImpl principal) {
            return principal;
        }
        return null;
    }
}

