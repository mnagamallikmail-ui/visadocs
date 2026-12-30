package com.provaluer.controller;

import com.provaluer.dto.DocIntelDtos;
import com.provaluer.security.UserDetailsImpl;
import com.provaluer.service.DocumentIntelligencePageRenderService;
import com.provaluer.service.DocumentIntelligenceProcessingService;
import com.provaluer.service.DocumentIntelligenceService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

/**
 * Phase 1 Backend Foundation APIs for Document Intelligence.
 * Feature-flagged OFF by default via FeatureFlagService.
 * Strictly NO OCR triggers, NO rendered page endpoints, and NO candidate confirmation endpoints in Phase 1.
 */
@RestController
@RequestMapping("/api/v1/orders/{orderId}/intel-documents")
public class DocumentIntelligenceController {

    private final DocumentIntelligenceService documentIntelligenceService;
    private final DocumentIntelligencePageRenderService pageRenderService;
    private final DocumentIntelligenceProcessingService processingService;

    public DocumentIntelligenceController(
            DocumentIntelligenceService documentIntelligenceService,
            DocumentIntelligencePageRenderService pageRenderService,
            DocumentIntelligenceProcessingService processingService) {
        this.documentIntelligenceService = documentIntelligenceService;
        this.pageRenderService = pageRenderService;
        this.processingService = processingService;
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("hasAnyRole('PA', 'SPA', 'ADMIN', 'SUPER_ADMIN')")
    public ResponseEntity<?> uploadDocuments(
            @PathVariable Long orderId,
            @RequestParam("files") MultipartFile[] files) {
        try {
            UserDetailsImpl principal = getCurrentPrincipal();
            List<DocIntelDtos.UploadResponse> result = documentIntelligenceService.uploadDocuments(orderId, files, principal);
            return ResponseEntity.status(HttpStatus.CREATED).body(result);
        } catch (ResponseStatusException e) {
            return ResponseEntity.status(e.getStatusCode())
                    .body(Map.of("error", e.getReason() != null ? e.getReason() : "Request rejected"));
        } catch (AccessDeniedException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("error", e.getMessage()));
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
        }
    }

    @GetMapping
    @PreAuthorize("hasAnyRole('PA', 'SPA', 'ADMIN', 'SUPER_ADMIN')")
    public ResponseEntity<?> listDocuments(@PathVariable Long orderId) {
        try {
            UserDetailsImpl principal = getCurrentPrincipal();
            return ResponseEntity.ok(documentIntelligenceService.listDocuments(orderId, principal));
        } catch (ResponseStatusException e) {
            return ResponseEntity.status(e.getStatusCode())
                    .body(Map.of("error", e.getReason() != null ? e.getReason() : "Request rejected"));
        } catch (AccessDeniedException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("error", e.getMessage()));
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
        }
    }

    @GetMapping("/{docId}")
    @PreAuthorize("hasAnyRole('PA', 'SPA', 'ADMIN', 'SUPER_ADMIN')")
    public ResponseEntity<?> getDocumentMetadata(@PathVariable Long orderId, @PathVariable Long docId) {
        try {
            UserDetailsImpl principal = getCurrentPrincipal();
            return ResponseEntity.ok(documentIntelligenceService.getDocumentMetadata(orderId, docId, principal));
        } catch (ResponseStatusException e) {
            return ResponseEntity.status(e.getStatusCode())
                    .body(Map.of("error", e.getReason() != null ? e.getReason() : "Request rejected"));
        } catch (AccessDeniedException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("error", e.getMessage()));
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
        }
    }

    @GetMapping("/{docId}/download")
    @PreAuthorize("hasAnyRole('PA', 'SPA', 'ADMIN', 'SUPER_ADMIN')")
    public ResponseEntity<?> downloadSourceDocument(@PathVariable Long orderId, @PathVariable Long docId) {
        try {
            UserDetailsImpl principal = getCurrentPrincipal();
            DocIntelDtos.DecryptedSourceFile file = documentIntelligenceService.retrieveDecryptedDocument(orderId, docId, principal);
            return ResponseEntity.ok()
                    .contentType(MediaType.parseMediaType(file.mimeType()))
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + file.filename() + "\"")
                    .header("X-Content-Type-Options", "nosniff")
                    .header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .body(file.content());
        } catch (ResponseStatusException e) {
            return ResponseEntity.status(e.getStatusCode())
                    .body(Map.of("error", e.getReason() != null ? e.getReason() : "Request rejected"));
        } catch (AccessDeniedException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("error", e.getMessage()));
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
        }
    }

    @GetMapping("/{docId}/pages/{pageNo}")
    @PreAuthorize("hasAnyRole('PA', 'SPA', 'ADMIN', 'SUPER_ADMIN')")
    public ResponseEntity<?> getRenderedPagePng(
            @PathVariable Long orderId,
            @PathVariable Long docId,
            @PathVariable int pageNo) {
        try {
            UserDetailsImpl principal = getCurrentPrincipal();
            DocumentIntelligencePageRenderService.RenderedPageResult rendered =
                    pageRenderService.renderOrGetPagePng(orderId, docId, pageNo, principal);
            return ResponseEntity.ok()
                    .contentType(MediaType.IMAGE_PNG)
                    .header("X-Content-Type-Options", "nosniff")
                    .header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .header("X-Page-Width", String.valueOf(rendered.widthPx()))
                    .header("X-Page-Height", String.valueOf(rendered.heightPx()))
                    .header("X-Page-Rotation", String.valueOf(rendered.rotationDeg()))
                    .header("X-Page-Cache-Hit", String.valueOf(rendered.cacheHit()))
                    .body(rendered.pngBytes());
        } catch (ResponseStatusException e) {
            return ResponseEntity.status(e.getStatusCode())
                    .body(Map.of("error", e.getReason() != null ? e.getReason() : "Request rejected"));
        } catch (AccessDeniedException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("error", e.getMessage()));
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
        }
    }

    @PostMapping("/{docId}/process")
    @PreAuthorize("hasAnyRole('PA', 'SPA', 'ADMIN', 'SUPER_ADMIN')")
    public ResponseEntity<?> processDocument(
            @PathVariable Long orderId,
            @PathVariable Long docId,
            @RequestParam(value = "langHint", required = false) String langHint) {
        try {
            UserDetailsImpl principal = getCurrentPrincipal();
            var view = processingService.dispatchProcessingAsync(orderId, docId, langHint, principal);
            HttpStatus status = "COMPLETED".equals(view.status()) ? HttpStatus.OK : HttpStatus.ACCEPTED;
            return ResponseEntity.status(status).body(view);
        } catch (ResponseStatusException e) {
            return ResponseEntity.status(e.getStatusCode())
                    .body(Map.of("error", e.getReason() != null ? e.getReason() : "Request rejected"));
        } catch (AccessDeniedException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("error", e.getMessage()));
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
        }
    }

    @PostMapping("/{docId}/retry")
    @PreAuthorize("hasAnyRole('PA', 'SPA', 'ADMIN', 'SUPER_ADMIN')")
    public ResponseEntity<?> retryDocumentJob(
            @PathVariable Long orderId,
            @PathVariable Long docId,
            @RequestParam(value = "langHint", required = false) String langHint) {
        try {
            UserDetailsImpl principal = getCurrentPrincipal();
            var view = processingService.dispatchRetryAsync(orderId, docId, langHint, principal);
            HttpStatus status = "COMPLETED".equals(view.status()) ? HttpStatus.OK : HttpStatus.ACCEPTED;
            return ResponseEntity.status(status).body(view);
        } catch (ResponseStatusException e) {
            return ResponseEntity.status(e.getStatusCode())
                    .body(Map.of("error", e.getReason() != null ? e.getReason() : "Request rejected"));
        } catch (AccessDeniedException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("error", e.getMessage()));
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
        }
    }

    @DeleteMapping("/{docId}")
    @PreAuthorize("hasAnyRole('PA', 'SPA', 'ADMIN', 'SUPER_ADMIN')")
    public ResponseEntity<?> deleteDocument(
            @PathVariable Long orderId,
            @PathVariable Long docId) {
        try {
            UserDetailsImpl principal = getCurrentPrincipal();
            documentIntelligenceService.deleteDocument(orderId, docId, principal);
            return ResponseEntity.ok(Map.of("deleted", true, "documentId", docId));
        } catch (ResponseStatusException e) {
            return ResponseEntity.status(e.getStatusCode())
                    .body(Map.of("error", e.getReason() != null ? e.getReason() : "Request rejected"));
        } catch (AccessDeniedException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("error", e.getMessage()));
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
        }
    }

    @PostMapping("/{docId}/cancel")
    @PreAuthorize("hasAnyRole('PA', 'SPA', 'ADMIN', 'SUPER_ADMIN')")
    public ResponseEntity<?> cancelDocumentJob(
            @PathVariable Long orderId,
            @PathVariable Long docId) {
        try {
            UserDetailsImpl principal = getCurrentPrincipal();
            return ResponseEntity.ok(processingService.cancelJob(orderId, docId, principal));
        } catch (ResponseStatusException e) {
            return ResponseEntity.status(e.getStatusCode())
                    .body(Map.of("error", e.getReason() != null ? e.getReason() : "Request rejected"));
        } catch (AccessDeniedException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("error", e.getMessage()));
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
        }
    }

    @GetMapping("/{docId}/job")
    @PreAuthorize("hasAnyRole('PA', 'SPA', 'ADMIN', 'SUPER_ADMIN')")
    public ResponseEntity<?> getDocumentJobStatus(
            @PathVariable Long orderId,
            @PathVariable Long docId) {
        try {
            UserDetailsImpl principal = getCurrentPrincipal();
            return ResponseEntity.ok(processingService.getJobStatus(orderId, docId, principal));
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

