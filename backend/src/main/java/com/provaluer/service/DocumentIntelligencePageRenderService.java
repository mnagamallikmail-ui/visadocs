package com.provaluer.service;

import com.provaluer.model.DocIntelDocument;
import com.provaluer.model.DocIntelPage;
import com.provaluer.model.Order;
import com.provaluer.repository.DocIntelDocumentRepository;
import com.provaluer.repository.DocIntelPageRepository;
import com.provaluer.repository.OrderRepository;
import com.provaluer.security.UserDetailsImpl;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.Locale;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.concurrent.*;

/**
 * Phase 3D-2 secure, bounded, encrypted source-document page renderer.
 * - Renders actual uploaded PDF, PNG, JPEG, BMP, and multi-page TIFF pages in memory.
 * - Explicitly returns 422 for DOC/DOCX (never fabricates a page image).
 * - Encrypts cached rendered PNGs with PVENC1 AES-256-GCM under order-scoped paths.
 * - Enforces feature flag, RBAC VIEW, CLOSED/archival lock (423), cross-order isolation,
 *   page/dimension bounds (decompression-bomb guard), and symlink/path confinement.
 * - Zero temporary plaintext files written to disk; zero filesystem paths or PII in logs.
 */
@Service
public class DocumentIntelligencePageRenderService {

    private static final Logger log = LoggerFactory.getLogger(DocumentIntelligencePageRenderService.class);

    public static final float PDF_RENDER_DPI = 150f;
    public static final int MAX_RENDER_DIMENSION_PX = 2400;
    private static final int MAX_CONCURRENT_RENDERS = 2;
    private static final long RENDER_ACQUIRE_TIMEOUT_SEC = 5L;
    private static final long RENDER_EXECUTION_TIMEOUT_SEC = 15L;
    private final Semaphore renderPermits = new Semaphore(MAX_CONCURRENT_RENDERS, true);
    private final ExecutorService renderExecutor = Executors.newFixedThreadPool(MAX_CONCURRENT_RENDERS, r -> {
        Thread t = new Thread(r, "doc-intel-page-render");
        t.setDaemon(true);
        return t;
    });

    public record RenderedPageResult(
            byte[] pngBytes,
            int widthPx,
            int heightPx,
            int rotationDeg,
            boolean cacheHit
    ) {}

    private final FeatureFlagService featureFlagService;
    private final DocumentWorkspaceService documentWorkspaceService;
    private final DocumentIntelligenceService documentIntelligenceService;
    private final EncryptedFileStorageService encryptedFileStorageService;
    private final OrderRepository orderRepository;
    private final DocIntelDocumentRepository documentRepository;
    private final DocIntelPageRepository pageRepository;

    public DocumentIntelligencePageRenderService(
            FeatureFlagService featureFlagService,
            DocumentWorkspaceService documentWorkspaceService,
            DocumentIntelligenceService documentIntelligenceService,
            EncryptedFileStorageService encryptedFileStorageService,
            OrderRepository orderRepository,
            DocIntelDocumentRepository documentRepository,
            DocIntelPageRepository pageRepository) {
        this.featureFlagService = featureFlagService;
        this.documentWorkspaceService = documentWorkspaceService;
        this.documentIntelligenceService = documentIntelligenceService;
        this.encryptedFileStorageService = encryptedFileStorageService;
        this.orderRepository = orderRepository;
        this.documentRepository = documentRepository;
        this.pageRepository = pageRepository;
    }

    @Transactional
    public RenderedPageResult renderOrGetPagePng(Long orderId, Long docId, int pageNo, UserDetailsImpl principal) {
        if (principal == null || !featureFlagService.isDocIntelEnabled(principal)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Document Intelligence feature is not enabled");
        }
        if (pageNo < 1 || pageNo > DocumentIntelligenceService.MAX_PAGES) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Page number must be between 1 and " + DocumentIntelligenceService.MAX_PAGES);
        }

        Order order = orderRepository.findById(orderId)
                .orElseThrow(() -> new NoSuchElementException("Order not found with ID: " + orderId));
        documentWorkspaceService.validateOrderAccess(order, principal, "VIEW");

        if (order.isArchivalLocked() || "CLOSED".equalsIgnoreCase(order.getStatus())) {
            throw new ResponseStatusException(HttpStatus.LOCKED,
                    "Order #" + orderId + " is CLOSED/archival-locked; page rendering is disabled.");
        }

        DocIntelDocument doc = documentRepository.findByIdAndOrderId(docId, orderId)
                .orElseThrow(() -> new NoSuchElementException("Document not found for order"));

        // 1. Return encrypted cached page PNG if already present and valid
        Optional<DocIntelPage> pageOpt = pageRepository.findByDocumentIdAndPageNumber(docId, pageNo);
        if (pageOpt.isPresent() && pageOpt.get().getRenderRelPath() != null && !pageOpt.get().getRenderRelPath().isBlank()) {
            DocIntelPage cached = pageOpt.get();
            Path cachedPath = documentIntelligenceService.resolveSafeOrderPath(orderId, cached.getRenderRelPath());
            if (Files.exists(cachedPath)) {
                try {
                    if (!encryptedFileStorageService.isEncryptedFile(cachedPath)) {
                        log.error("DocIntel cached page missing encryption envelope: orderId={} docId={} page={}",
                                orderId, docId, pageNo);
                        throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Failed to retrieve page image");
                    }
                    byte[] png = encryptedFileStorageService.readDecryptedBytes(cachedPath);
                    return new RenderedPageResult(
                            png,
                            cached.getWidthPx() != null ? cached.getWidthPx() : 0,
                            cached.getHeightPx() != null ? cached.getHeightPx() : 0,
                            cached.getRotationAppliedDeg() != null ? cached.getRotationAppliedDeg() : 0,
                            true
                    );
                } catch (ResponseStatusException rse) {
                    throw rse;
                } catch (IOException | RuntimeException e) {
                    log.warn("DocIntel cached page unreadable, re-rendering: orderId={} docId={} page={}",
                            orderId, docId, pageNo);
                }
            }
        }

        // 2. Check supported in-process rendering format before decrypting source
        String ext = doc.getFileExt() != null ? doc.getFileExt().toLowerCase(Locale.ROOT) : "";
        if ("doc".equals(ext) || "docx".equals(ext)) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "Page image rendering is not supported for " + ext.toUpperCase(Locale.ROOT)
                            + " documents; use text/metadata evidence.");
        }

        // 3. Decrypt source bytes in memory (no plaintext temp files)
        Path sourcePath = documentIntelligenceService.resolveSafeOrderPath(orderId, doc.getStorageRelPath());
        byte[] sourceBytes;
        try {
            if (doc.isEncrypted() && !encryptedFileStorageService.isEncryptedFile(sourcePath)) {
                throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Failed to retrieve source document");
            }
            sourceBytes = encryptedFileStorageService.readDecryptedBytes(sourcePath);
        } catch (ResponseStatusException rse) {
            throw rse;
        } catch (IOException | RuntimeException e) {
            log.error("DocIntel source read failure during render: orderId={} docId={} err={}",
                    orderId, docId, e.getClass().getSimpleName());
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Failed to retrieve source document");
        }

        // 4. Render requested page in memory with bounded concurrency, timeout & strict dimension bounds
        boolean acquired = false;
        record RenderOutput(BufferedImage image, byte[] pngBytes) {}
        RenderOutput output;
        try {
            acquired = renderPermits.tryAcquire(RENDER_ACQUIRE_TIMEOUT_SEC, TimeUnit.SECONDS);
            if (!acquired) {
                throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                        "Page renderer busy; retry shortly.");
            }
            Future<RenderOutput> future = renderExecutor.submit(() -> {
                BufferedImage rendered = "pdf".equals(ext)
                        ? renderPdfPage(sourceBytes, pageNo)
                        : renderImageFrame(sourceBytes, pageNo);
                BufferedImage bounded = downscaleIfNeeded(rendered, MAX_RENDER_DIMENSION_PX);
                try (ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
                    if (!ImageIO.write(bounded, "png", baos)) {
                        throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Failed to encode rendered page");
                    }
                    return new RenderOutput(bounded, baos.toByteArray());
                } catch (IOException e) {
                    throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Failed to encode rendered page");
                }
            });
            try {
                output = future.get(RENDER_EXECUTION_TIMEOUT_SEC, TimeUnit.SECONDS);
            } catch (TimeoutException te) {
                future.cancel(true);
                log.warn("DocIntel page render timed out: orderId={} docId={} page={}", orderId, docId, pageNo);
                throw new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "Page render timed out");
            } catch (ExecutionException ee) {
                Throwable cause = ee.getCause();
                if (cause instanceof ResponseStatusException rse) throw rse;
                if (cause instanceof NoSuchElementException nse) throw nse;
                throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Failed to render page");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Page render interrupted");
        } finally {
            if (acquired) {
                renderPermits.release();
            }
        }
        BufferedImage bounded = output.image();
        byte[] pngBytes = output.pngBytes();

        // 5. Serialize against concurrent purge before caching encrypted PNG on disk
        if (orderRepository.findByIdForUpdate(orderId).isEmpty()
                || documentRepository.findByIdAndOrderId(docId, orderId).isEmpty()) {
            throw new NoSuchElementException("Document no longer exists for order");
        }

        String relCachePath = orderId + "/pages/" + docId + "_p" + pageNo + ".png.pvenc";
        Path cachePath = documentIntelligenceService.resolveSafeOrderPath(orderId, relCachePath);
        try {
            encryptedFileStorageService.storeEncrypted(new ByteArrayInputStream(pngBytes), cachePath);
            DocIntelPage pageEntity = pageOpt.orElseGet(() -> {
                DocIntelPage p = new DocIntelPage();
                p.setDocumentId(docId);
                p.setPageNumber(pageNo);
                return p;
            });
            pageEntity.setRenderRelPath(relCachePath);
            pageEntity.setWidthPx(bounded.getWidth());
            pageEntity.setHeightPx(bounded.getHeight());
            if (pageEntity.getRotationAppliedDeg() == null) {
                pageEntity.setRotationAppliedDeg(0);
            }
            pageRepository.saveAndFlush(pageEntity);
        } catch (Exception e) {
            try { Files.deleteIfExists(cachePath); } catch (IOException ignored) {}
            log.warn("DocIntel page cache write failed: orderId={} docId={} page={} err={}",
                    orderId, docId, pageNo, e.getClass().getSimpleName());
        }

        return new RenderedPageResult(pngBytes, bounded.getWidth(), bounded.getHeight(), 0, false);
    }

    private BufferedImage renderPdfPage(byte[] pdfBytes, int pageNo) {
        try (PDDocument pdf = Loader.loadPDF(pdfBytes)) {
            if (pdf.isEncrypted()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Password-protected PDF cannot be rendered");
            }
            int total = pdf.getNumberOfPages();
            if (pageNo > total) {
                throw new NoSuchElementException("Page " + pageNo + " does not exist (total pages: " + total + ")");
            }
            PDFRenderer renderer = new PDFRenderer(pdf);
            return renderer.renderImageWithDPI(pageNo - 1, PDF_RENDER_DPI, ImageType.RGB);
        } catch (ResponseStatusException | NoSuchElementException e) {
            throw e;
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Malformed PDF cannot be rendered");
        }
    }

    private BufferedImage renderImageFrame(byte[] imgBytes, int pageNo) {
        try (ImageInputStream iis = ImageIO.createImageInputStream(new ByteArrayInputStream(imgBytes))) {
            if (iis == null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unreadable image stream");
            }
            Iterator<ImageReader> readers = ImageIO.getImageReaders(iis);
            if (!readers.hasNext()) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "Unsupported image format for rendering");
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(iis, false, true);
                int numImages = reader.getNumImages(true);
                if (pageNo > numImages) {
                    throw new NoSuchElementException("Page " + pageNo + " does not exist (total pages: " + numImages + ")");
                }
                int w = reader.getWidth(pageNo - 1);
                int h = reader.getHeight(pageNo - 1);
                if (w <= 0 || h <= 0 || w > DocumentIntelligenceService.MAX_IMAGE_DIMENSION_PX
                        || h > DocumentIntelligenceService.MAX_IMAGE_DIMENSION_PX) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Image dimensions exceed safe rendering limit");
                }
                return reader.read(pageNo - 1);
            } finally {
                reader.dispose();
            }
        } catch (ResponseStatusException | NoSuchElementException e) {
            throw e;
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Malformed image cannot be rendered");
        }
    }

    private BufferedImage downscaleIfNeeded(BufferedImage src, int maxDim) {
        int w = src.getWidth();
        int h = src.getHeight();
        if (w <= maxDim && h <= maxDim) {
            return src;
        }
        double scale = Math.min((double) maxDim / w, (double) maxDim / h);
        int nw = Math.max(1, (int) Math.round(w * scale));
        int nh = Math.max(1, (int) Math.round(h * scale));
        BufferedImage dst = new BufferedImage(nw, nh, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = dst.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, nw, nh);
            g.drawImage(src, 0, 0, nw, nh, null);
        } finally {
            g.dispose();
        }
        return dst;
    }
}

