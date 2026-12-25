package com.provaluer.dto;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.Serializable;
import java.util.Map;

public class DocumentWorkspaceResponse implements Serializable {
    private static final long serialVersionUID = 1L;

    private Long orderId;
    private String status;
    private String reportNumber;
    private VisualPreviewResponse visualPreview;
    private Map<String, String> values;
    private boolean readOnly;
    private JsonNode documentDom;
    private Integer workspaceRevision = 1;
    private Map<String, String> fieldAuthorities;
    private boolean docIntelEnabled = false;

    public DocumentWorkspaceResponse() {}

    public DocumentWorkspaceResponse(Long orderId, String status, String reportNumber,
                                     VisualPreviewResponse visualPreview, Map<String, String> values, boolean readOnly) {
        this(orderId, status, reportNumber, visualPreview, values, readOnly, null, 1);
    }

    public DocumentWorkspaceResponse(Long orderId, String status, String reportNumber,
                                     VisualPreviewResponse visualPreview, Map<String, String> values, boolean readOnly,
                                     JsonNode documentDom) {
        this(orderId, status, reportNumber, visualPreview, values, readOnly, documentDom, 1);
    }

    public DocumentWorkspaceResponse(Long orderId, String status, String reportNumber,
                                     VisualPreviewResponse visualPreview, Map<String, String> values, boolean readOnly,
                                     JsonNode documentDom, Integer workspaceRevision) {
        this.orderId = orderId;
        this.status = status;
        this.reportNumber = reportNumber;
        this.visualPreview = visualPreview;
        this.values = values;
        this.readOnly = readOnly;
        this.documentDom = documentDom;
        this.workspaceRevision = workspaceRevision != null ? workspaceRevision : 1;
    }

    public Long getOrderId() { return orderId; }
    public void setOrderId(Long orderId) { this.orderId = orderId; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public String getReportNumber() { return reportNumber; }
    public void setReportNumber(String reportNumber) { this.reportNumber = reportNumber; }

    public VisualPreviewResponse getVisualPreview() { return visualPreview; }
    public void setVisualPreview(VisualPreviewResponse visualPreview) { this.visualPreview = visualPreview; }

    public Map<String, String> getValues() { return values; }
    public void setValues(Map<String, String> values) { this.values = values; }

    public boolean isReadOnly() { return readOnly; }
    public void setReadOnly(boolean readOnly) { this.readOnly = readOnly; }

    public JsonNode getDocumentDom() { return documentDom; }
    public void setDocumentDom(JsonNode documentDom) { this.documentDom = documentDom; }

    public Integer getWorkspaceRevision() { return workspaceRevision; }
    public void setWorkspaceRevision(Integer workspaceRevision) { this.workspaceRevision = workspaceRevision; }

    public Map<String, String> getFieldAuthorities() { return fieldAuthorities; }
    public void setFieldAuthorities(Map<String, String> fieldAuthorities) { this.fieldAuthorities = fieldAuthorities; }

    public boolean isDocIntelEnabled() { return docIntelEnabled; }
    public void setDocIntelEnabled(boolean docIntelEnabled) { this.docIntelEnabled = docIntelEnabled; }
}
