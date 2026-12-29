package com.provaluer.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

/**
 * Authenticated HTTP client for the isolated doc_intel_worker container.
 * - Connects strictly over private internal Docker network (DOC_INTEL_WORKER_URL).
 * - Fails closed when DOC_INTEL_WORKER_URL or DOC_INTEL_WORKER_TOKEN is missing.
 * - Never logs tokens, decrypted bytes, raw OCR text, or personal data.
 * - Strictly validates worker schema_version 1.0 response, document_id, job_id, and bbox bounds.
 */
@Service
public class DocumentIntelligenceWorkerClient {

    private static final Logger log = LoggerFactory.getLogger(DocumentIntelligenceWorkerClient.class);

    public static final String EXPECTED_SCHEMA_VERSION = "1.0";
    public static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    public static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(250);
    public static final Duration CANCEL_TIMEOUT = Duration.ofSeconds(3);
    public static final Duration PROGRESS_TIMEOUT = Duration.ofMillis(1500);

    public record WorkerProgress(
            String stage,
            Integer currentPage,
            Integer totalPages,
            Integer completedPages,
            Integer progressPercent,
            Long updatedAtMs
    ) {}

    public static class WorkerClientException extends RuntimeException {
        private final String errorCode;
        private final boolean retryable;

        public WorkerClientException(String errorCode, String message, boolean retryable) {
            super(message);
            this.errorCode = errorCode;
            this.retryable = retryable;
        }

        public String getErrorCode() { return errorCode; }
        public boolean isRetryable() { return retryable; }
    }

    public record WorkerPageOutput(
            int pageNumber,
            Integer widthPx,
            Integer heightPx,
            int rotationAppliedDeg,
            String extractionMethod,
            List<String> detectedScripts,
            String tesseractLangsUsed,
            String originalText,
            String englishDictText,
            String translationStatus,
            Double avgConfidence,
            boolean handwritingSuspected,
            List<DocumentIntelligenceExtractor.TextBlockPayload> blocks,
            List<String> warnings
    ) {}

    public record WorkerResponse(
            String schemaVersion,
            Long documentId,
            Long jobId,
            String status,
            int totalPages,
            int pagesProcessed,
            boolean retryable,
            String errorCode,
            String errorMessage,
            List<WorkerPageOutput> pages
    ) {}

    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    @Value("${app.doc-intel.worker-url:${DOC_INTEL_WORKER_URL:}}")
    private String workerUrl;

    @Value("${app.doc-intel.worker-token:${DOC_INTEL_WORKER_TOKEN:}}")
    private String workerToken;

    public DocumentIntelligenceWorkerClient(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(CONNECT_TIMEOUT)
                .build();
    }

    void configureForTest(String url, String token) {
        this.workerUrl = url;
        this.workerToken = token;
    }

    public boolean isConfigured() {
        return workerUrl != null && !workerUrl.isBlank()
                && workerToken != null && !workerToken.isBlank();
    }

    /**
     * Best-effort cooperative cancellation for the currently running worker job.
     * Never throws; returns true only if the worker acknowledged cancelling the matching jobId.
     */
    public boolean cancelActiveJob(Long jobId) {
        if (!isConfigured() || jobId == null) {
            return false;
        }
        try {
            String targetUrl = workerUrl.replaceAll("/+$", "") + "/internal/v1/cancel/" + jobId;
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(targetUrl))
                    .timeout(CANCEL_TIMEOUT)
                    .header("X-Worker-Token", workerToken.trim())
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .build();
            HttpResponse<String> resp = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() == 200 && resp.body() != null) {
                JsonNode root = objectMapper.readTree(resp.body());
                return root.path("cancelled").asBoolean(false);
            }
        } catch (Exception e) {
            log.warn("DocIntel worker cancel signal failed for jobId={}: {}", jobId, e.getClass().getSimpleName());
        }
        return false;
    }

    /**
     * Best-effort, short-timeout read of active worker stage progress.
     * Never throws; returns null when idle, mismatched, or temporarily unreachable.
     */
    public WorkerProgress fetchActiveProgress(Long jobId) {
        if (!isConfigured() || jobId == null) {
            return null;
        }
        try {
            String targetUrl = workerUrl.replaceAll("/+$", "") + "/internal/v1/progress/" + jobId;
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(targetUrl))
                    .timeout(PROGRESS_TIMEOUT)
                    .header("X-Worker-Token", workerToken.trim())
                    .GET()
                    .build();
            HttpResponse<String> resp = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() == 200 && resp.body() != null) {
                JsonNode root = objectMapper.readTree(resp.body());
                if (!root.path("active").asBoolean(false)) {
                    return null;
                }
                if (!String.valueOf(jobId).equals(root.path("job_id").asText(""))) {
                    return null;
                }
                return new WorkerProgress(
                        root.path("stage").isMissingNode() || root.path("stage").isNull() ? null : root.path("stage").asText(),
                        root.path("current_page").isInt() ? root.path("current_page").asInt() : null,
                        root.path("total_pages").isInt() ? root.path("total_pages").asInt() : null,
                        root.path("completed_pages").isInt() ? root.path("completed_pages").asInt() : null,
                        root.path("percent").isInt() ? Math.max(0, Math.min(97, root.path("percent").asInt())) : null,
                        root.path("updated_at_ms").isIntegralNumber() ? root.path("updated_at_ms").asLong() : null
                );
            }
        } catch (Exception ignored) {
            // Best-effort only: never fail authoritative /job status lookup
        }
        return null;
    }

    public WorkerResponse processDocument(
            byte[] decryptedBytes,
            String filename,
            Long documentId,
            Long jobId,
            String langHint) {

        if (!isConfigured()) {
            throw new WorkerClientException("WORKER_NOT_CONFIGURED",
                    "Document Intelligence worker URL or token is not configured", false);
        }
        if (decryptedBytes == null || decryptedBytes.length == 0) {
            throw new WorkerClientException("EMPTY_DOCUMENT", "Document content is empty", false);
        }
        if (decryptedBytes.length > DocumentIntelligenceService.MAX_FILE_BYTES) {
            throw new WorkerClientException("FILE_TOO_LARGE", "File exceeds 20 MB provisional limit", false);
        }

        String safeName = sanitizeMultipartFilename(filename);
        String boundary = "----DocIntelBoundary" + UUID.randomUUID().toString().replace("-", "");
        byte[] body = buildMultipartBody(boundary, decryptedBytes, safeName, documentId, jobId, langHint);
        String targetUrl = workerUrl.replaceAll("/+$", "") + "/internal/v1/process";

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(targetUrl))
                .timeout(REQUEST_TIMEOUT)
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .header("X-Worker-Token", workerToken.trim())
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();

        HttpResponse<String> response;
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (HttpTimeoutException e) {
            log.warn("DocIntel worker request timed out: docId={} jobId={}", documentId, jobId);
            throw new WorkerClientException("WORKER_TIMEOUT", "OCR worker request timed out", true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new WorkerClientException("WORKER_INTERRUPTED", "OCR worker request interrupted", true);
        } catch (IOException e) {
            log.warn("DocIntel worker unreachable: docId={} jobId={} err={}",
                    documentId, jobId, e.getClass().getSimpleName());
            throw new WorkerClientException("WORKER_UNREACHABLE", "OCR worker unreachable", true);
        }

        int statusCode = response.statusCode();
        if (statusCode == 429) {
            throw new WorkerClientException("WORKER_BUSY", "OCR worker busy (concurrency limit 1)", true);
        }
        if (statusCode == 502 || statusCode == 503 || statusCode == 504) {
            throw new WorkerClientException("WORKER_UNAVAILABLE", "OCR worker temporarily unavailable (HTTP " + statusCode + ")", true);
        }
        if (statusCode == 401 || statusCode == 403) {
            log.error("DocIntel worker rejected internal authentication: HTTP {}", statusCode);
            throw new WorkerClientException("WORKER_AUTH_FAILED", "OCR worker rejected internal authentication", false);
        }
        if (statusCode < 200 || statusCode >= 300) {
            throw new WorkerClientException("WORKER_HTTP_" + statusCode,
                    "OCR worker rejected document (HTTP " + statusCode + ")", false);
        }

        return parseAndValidateResponse(response.body(), documentId, jobId);
    }

    WorkerResponse parseAndValidateResponse(String json, Long expectedDocId, Long expectedJobId) {
        if (json == null || json.isBlank()) {
            throw new WorkerClientException("WORKER_EMPTY_RESPONSE", "OCR worker returned empty body", false);
        }
        JsonNode root;
        try {
            root = objectMapper.readTree(json);
        } catch (Exception e) {
            throw new WorkerClientException("WORKER_MALFORMED_JSON", "OCR worker returned invalid JSON", false);
        }

        String schema = root.path("schema_version").asText("");
        if (!EXPECTED_SCHEMA_VERSION.equals(schema)) {
            throw new WorkerClientException("WORKER_SCHEMA_MISMATCH",
                    "Unexpected worker schema_version: " + schema, false);
        }

        String respDocIdStr = root.path("document_id").asText("");
        String respJobIdStr = root.path("job_id").asText("");
        Long respDocId = parseLongOrNull(respDocIdStr);
        Long respJobId = parseLongOrNull(respJobIdStr);
        if (!Objects.equals(expectedDocId, respDocId) || !Objects.equals(expectedJobId, respJobId)) {
            throw new WorkerClientException("WORKER_IDENTITY_MISMATCH",
                    "Worker response document_id/job_id mismatch", false);
        }

        String status = root.path("status").asText("");
        boolean retryable = root.path("retryable").asBoolean(false);
        String errorCode = root.path("error_code").isMissingNode() || root.path("error_code").isNull()
                ? null : root.path("error_code").asText();
        String errorMessage = root.path("error_message").isMissingNode() || root.path("error_message").isNull()
                ? null : root.path("error_message").asText();

        if (!"COMPLETED".equals(status)) {
            throw new WorkerClientException(
                    errorCode != null && !errorCode.isBlank() ? errorCode : "WORKER_JOB_" + status,
                    errorMessage != null && !errorMessage.isBlank() ? errorMessage : "Worker returned status " + status,
                    retryable);
        }

        JsonNode pagesNode = root.path("pages");
        if (!pagesNode.isArray() || pagesNode.isEmpty()) {
            throw new WorkerClientException("WORKER_NO_PAGES", "Worker completed with no pages", false);
        }
        if (pagesNode.size() > DocumentIntelligenceService.MAX_PAGES) {
            throw new WorkerClientException("WORKER_TOO_MANY_PAGES", "Worker returned more than 40 pages", false);
        }

        List<WorkerPageOutput> pages = new ArrayList<>(pagesNode.size());
        Set<Integer> seenPageNumbers = new HashSet<>();
        for (JsonNode p : pagesNode) {
            int pageNo = p.path("page_number").asInt(0);
            if (pageNo < 1 || pageNo > DocumentIntelligenceService.MAX_PAGES || !seenPageNumbers.add(pageNo)) {
                throw new WorkerClientException("WORKER_INVALID_PAGE_NUMBER",
                        "Invalid or duplicate page_number in worker response", false);
            }
            Integer widthPx = p.hasNonNull("width_px") ? p.path("width_px").asInt() : null;
            Integer heightPx = p.hasNonNull("height_px") ? p.path("height_px").asInt() : null;
            int rot = p.path("rotation_applied_deg").asInt(0);
            String method = p.path("extraction_method").asText("UNAVAILABLE");
            List<String> scripts = readStringList(p.path("detected_scripts"));
            String tessLangs = p.hasNonNull("tesseract_langs_used") ? p.path("tesseract_langs_used").asText() : null;
            String origText = p.path("original_text").asText("");
            String engDictText = p.hasNonNull("english_dict_text") ? p.path("english_dict_text").asText() : null;
            String transStatus = p.path("translation_status").asText("NOT_APPLICABLE");
            Double avgConf = p.hasNonNull("avg_confidence") ? p.path("avg_confidence").asDouble() : null;
            boolean handwriting = p.path("is_handwriting_suspected").asBoolean(false);
            List<String> warnings = readStringList(p.path("warnings"));

            List<DocumentIntelligenceExtractor.TextBlockPayload> blocks = new ArrayList<>();
            JsonNode blocksNode = p.path("blocks");
            if (blocksNode.isArray()) {
                for (JsonNode b : blocksNode) {
                    JsonNode bb = b.path("bbox");
                    if (bb.isObject()
                            && bb.hasNonNull("x0") && bb.hasNonNull("y0")
                            && bb.hasNonNull("x1") && bb.hasNonNull("y1")) {
                        double x0 = bb.path("x0").asDouble(-1);
                        double y0 = bb.path("y0").asDouble(-1);
                        double x1 = bb.path("x1").asDouble(-1);
                        double y1 = bb.path("y1").asDouble(-1);
                        if (x0 >= 0.0 && y0 >= 0.0 && x1 <= 1.0 && y1 <= 1.0 && x0 <= x1 && y0 <= y1) {
                            blocks.add(new DocumentIntelligenceExtractor.TextBlockPayload(
                                    b.path("text").asText(""),
                                    b.hasNonNull("confidence") ? b.path("confidence").asDouble() : null,
                                    new DocumentIntelligenceExtractor.BBoxPayload(x0, y0, x1, y1),
                                    b.path("script").asText("unknown")
                            ));
                        }
                    }
                }
            }

            pages.add(new WorkerPageOutput(
                    pageNo, widthPx, heightPx, rot, method, scripts, tessLangs,
                    origText, engDictText, transStatus, avgConf, handwriting, blocks, warnings
            ));
        }

        return new WorkerResponse(
                schema, respDocId, respJobId, status,
                root.path("total_pages").asInt(pages.size()),
                root.path("pages_processed").asInt(pages.size()),
                false, null, null, pages
        );
    }

    private byte[] buildMultipartBody(
            String boundary,
            byte[] fileBytes,
            String filename,
            Long documentId,
            Long jobId,
            String langHint) {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream(fileBytes.length + 1024);
            writeFormField(out, boundary, "document_id", String.valueOf(documentId));
            writeFormField(out, boundary, "job_id", String.valueOf(jobId));
            if (langHint != null && !langHint.isBlank()) {
                writeFormField(out, boundary, "lang_hint", langHint.trim());
            }
            out.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
            out.write(("Content-Disposition: form-data; name=\"file\"; filename=\"" + filename + "\"\r\n")
                    .getBytes(StandardCharsets.UTF_8));
            out.write("Content-Type: application/octet-stream\r\n\r\n".getBytes(StandardCharsets.UTF_8));
            out.write(fileBytes);
            out.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
            return out.toByteArray();
        } catch (IOException e) {
            throw new WorkerClientException("MULTIPART_BUILD_ERROR", "Failed to build worker request", false);
        }
    }

    private void writeFormField(ByteArrayOutputStream out, String boundary, String name, String value) throws IOException {
        out.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
        out.write(("Content-Disposition: form-data; name=\"" + name + "\"\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        out.write((value + "\r\n").getBytes(StandardCharsets.UTF_8));
    }

    private List<String> readStringList(JsonNode node) {
        if (!node.isArray() || node.isEmpty()) return Collections.emptyList();
        List<String> list = new ArrayList<>(node.size());
        for (JsonNode item : node) {
            if (item.isTextual()) list.add(item.asText());
        }
        return list;
    }

    private Long parseLongOrNull(String s) {
        if (s == null || s.isBlank()) return null;
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private String sanitizeMultipartFilename(String raw) {
        if (raw == null || raw.isBlank()) return "document";
        String base = raw.replace("\\", "/");
        int idx = base.lastIndexOf('/');
        if (idx >= 0) base = base.substring(idx + 1);
        return base.replaceAll("[^a-zA-Z0-9._-]", "_");
    }
}

