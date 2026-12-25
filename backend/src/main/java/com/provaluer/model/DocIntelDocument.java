package com.provaluer.model;

import jakarta.persistence.*;
import java.time.LocalDateTime;

@Entity
@Table(name = "doc_intel_documents",
        uniqueConstraints = {
                @UniqueConstraint(name = "uq_doc_intel_documents_order_sha256", columnNames = {"order_id", "sha256_hex"}),
                @UniqueConstraint(name = "uq_doc_intel_documents_storage_path", columnNames = {"storage_rel_path"})
        })
public class DocIntelDocument {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "order_id", nullable = false)
    private Long orderId;

    @Column(name = "filename", nullable = false, length = 255)
    private String filename;

    @Column(name = "mime_type", nullable = false, length = 120)
    private String mimeType;

    @Column(name = "file_ext", nullable = false, length = 16)
    private String fileExt;

    @Column(name = "size_bytes", nullable = false)
    private Long sizeBytes;

    @Column(name = "sha256_hex", nullable = false, length = 64)
    private String sha256Hex;

    @Column(name = "page_count")
    private Integer pageCount;

    @Column(name = "storage_rel_path", nullable = false, length = 512)
    private String storageRelPath;

    @Column(name = "encrypted", nullable = false)
    private boolean encrypted = true;

    @Column(name = "encryption_version", nullable = false, length = 32)
    private String encryptionVersion = "v1-aes256-gcm";

    @Column(name = "uploaded_by")
    private Long uploadedBy;

    @Column(name = "uploaded_role", nullable = false, length = 32)
    private String uploadedRole;

    @Column(name = "status", nullable = false, length = 32)
    private String status = "STORED";

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt = LocalDateTime.now();

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt = LocalDateTime.now();

    @PrePersist
    protected void onCreate() {
        if (createdAt == null) createdAt = LocalDateTime.now();
        if (updatedAt == null) updatedAt = LocalDateTime.now();
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = LocalDateTime.now();
    }

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public Long getOrderId() { return orderId; }
    public void setOrderId(Long orderId) { this.orderId = orderId; }

    public String getFilename() { return filename; }
    public void setFilename(String filename) { this.filename = filename; }

    public String getMimeType() { return mimeType; }
    public void setMimeType(String mimeType) { this.mimeType = mimeType; }

    public String getFileExt() { return fileExt; }
    public void setFileExt(String fileExt) { this.fileExt = fileExt; }

    public Long getSizeBytes() { return sizeBytes; }
    public void setSizeBytes(Long sizeBytes) { this.sizeBytes = sizeBytes; }

    public String getSha256Hex() { return sha256Hex; }
    public void setSha256Hex(String sha256Hex) { this.sha256Hex = sha256Hex; }

    public Integer getPageCount() { return pageCount; }
    public void setPageCount(Integer pageCount) { this.pageCount = pageCount; }

    public String getStorageRelPath() { return storageRelPath; }
    public void setStorageRelPath(String storageRelPath) { this.storageRelPath = storageRelPath; }

    public boolean isEncrypted() { return encrypted; }
    public void setEncrypted(boolean encrypted) { this.encrypted = encrypted; }

    public String getEncryptionVersion() { return encryptionVersion; }
    public void setEncryptionVersion(String encryptionVersion) { this.encryptionVersion = encryptionVersion; }

    public Long getUploadedBy() { return uploadedBy; }
    public void setUploadedBy(Long uploadedBy) { this.uploadedBy = uploadedBy; }

    public String getUploadedRole() { return uploadedRole; }
    public void setUploadedRole(String uploadedRole) { this.uploadedRole = uploadedRole; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }

    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}

