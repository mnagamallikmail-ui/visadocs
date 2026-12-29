import 'dart:convert';

/// Normalized bounding box in [0.0, 1.0]. Origin (0,0) = top-left of orientation-corrected page.
class DocIntelBBox {
  final double x0;
  final double y0;
  final double x1;
  final double y1;

  const DocIntelBBox({
    required this.x0,
    required this.y0,
    required this.x1,
    required this.y1,
  });

  bool get isValid =>
      x0.isFinite &&
      y0.isFinite &&
      x1.isFinite &&
      y1.isFinite &&
      x0 >= 0.0 &&
      y0 >= 0.0 &&
      x1 <= 1.0 &&
      y1 <= 1.0 &&
      x0 <= x1 &&
      y0 <= y1;

  static DocIntelBBox? tryParseJson(String? rawJson) {
    if (rawJson == null || rawJson.trim().isEmpty) return null;
    try {
      final decoded = jsonDecode(rawJson);
      if (decoded is! Map<String, dynamic>) return null;
      final x0 = (decoded['x0'] as num?)?.toDouble();
      final y0 = (decoded['y0'] as num?)?.toDouble();
      final x1 = (decoded['x1'] as num?)?.toDouble();
      final y1 = (decoded['y1'] as num?)?.toDouble();
      if (x0 == null || y0 == null || x1 == null || y1 == null) return null;
      final box = DocIntelBBox(x0: x0, y0: y0, x1: x1, y1: y1);
      return box.isValid ? box : null;
    } catch (_) {
      return null;
    }
  }
}

/// Exact Dart mirror of backend DocIntelDtos.CandidateView.
class DocIntelCandidate {
  final int id;
  final int orderId;
  final int documentId;
  final int? jobId;
  final int? pageNumber;
  final String fieldKey;
  final String? bboxJson;
  final DocIntelBBox? bbox;
  final int? paragraphIndex;
  final String originalText;
  final String originalLang;
  final String englishText;
  final String translationMode;
  final String? sourceType;
  final String? extractionMethod;
  final String? originalUnit;
  final String? normalizedValue;
  final double? ocrConfidence;
  final double? extractionConfidence;
  final double? semanticConfidence;
  final double? mappingConfidence;
  final double? confidence;
  final List<String> reviewFlags;
  final String status;
  final int version;
  final String? confirmedRole;
  final DateTime? confirmedAt;
  final DateTime? createdAt;

  const DocIntelCandidate({
    required this.id,
    required this.orderId,
    required this.documentId,
    this.jobId,
    this.pageNumber,
    required this.fieldKey,
    this.bboxJson,
    this.bbox,
    this.paragraphIndex,
    required this.originalText,
    required this.originalLang,
    required this.englishText,
    required this.translationMode,
    this.sourceType,
    this.extractionMethod,
    this.originalUnit,
    this.normalizedValue,
    this.ocrConfidence,
    this.extractionConfidence,
    this.semanticConfidence,
    this.mappingConfidence,
    this.confidence,
    this.reviewFlags = const [],
    required this.status,
    required this.version,
    this.confirmedRole,
    this.confirmedAt,
    this.createdAt,
  });

  bool get isVerified => status.toUpperCase() == 'VERIFIED';
  bool get isRejected => status.toUpperCase() == 'REJECTED';
  bool get isSuperseded => status.toUpperCase() == 'SUPERSEDED';
  bool get isConflict => status.toUpperCase() == 'CONFLICT_SUGGESTION';
  bool get isUnverifiedDraft => status.toUpperCase() == 'UNVERIFIED_DRAFT';
  bool get isActionable => isUnverifiedDraft || isConflict;
  bool get isUntranslated =>
      translationMode.toUpperCase() == 'UNTRANSLATED_FLAGGED' ||
      reviewFlags.contains('MANUAL_ENGLISH_REVIEW_REQUIRED');
  bool get hasValidBbox => bbox != null && bbox!.isValid;

  factory DocIntelCandidate.fromJson(Map<String, dynamic> json) {
    final bboxJson = json['bboxJson'] as String?;
    List<String> flags = const [];
    final rawFlags = json['reviewFlagsJson'];
    if (rawFlags is String && rawFlags.trim().isNotEmpty) {
      try {
        final decoded = jsonDecode(rawFlags);
        if (decoded is List) {
          flags = decoded.map((e) => e.toString()).toList(growable: false);
        }
      } catch (_) {}
    }

    return DocIntelCandidate(
      id: (json['id'] as num?)?.toInt() ?? 0,
      orderId: (json['orderId'] as num?)?.toInt() ?? 0,
      documentId: (json['documentId'] as num?)?.toInt() ?? 0,
      jobId: (json['jobId'] as num?)?.toInt(),
      pageNumber: (json['pageNumber'] as num?)?.toInt(),
      fieldKey: (json['fieldKey'] as String? ?? '').toUpperCase(),
      bboxJson: bboxJson,
      bbox: DocIntelBBox.tryParseJson(bboxJson),
      paragraphIndex: (json['paragraphIndex'] as num?)?.toInt(),
      originalText: json['originalText'] as String? ?? '',
      originalLang: json['originalLang'] as String? ?? 'unknown',
      englishText: json['englishText'] as String? ?? '',
      translationMode: json['translationMode'] as String? ?? 'VERBATIM',
      sourceType: json['sourceType'] as String?,
      extractionMethod: json['extractionMethod'] as String?,
      originalUnit: json['originalUnit'] as String?,
      normalizedValue: json['normalizedValue'] as String?,
      ocrConfidence: (json['ocrConfidence'] as num?)?.toDouble(),
      extractionConfidence: (json['extractionConfidence'] as num?)?.toDouble(),
      semanticConfidence: (json['semanticConfidence'] as num?)?.toDouble(),
      mappingConfidence: (json['mappingConfidence'] as num?)?.toDouble(),
      confidence: (json['confidence'] as num?)?.toDouble(),
      reviewFlags: flags,
      status: json['status'] as String? ?? 'UNVERIFIED_DRAFT',
      version: (json['version'] as num?)?.toInt() ?? 1,
      confirmedRole: json['confirmedRole'] as String?,
      confirmedAt: json['confirmedAt'] != null ? DateTime.tryParse(json['confirmedAt'].toString()) : null,
      createdAt: json['createdAt'] != null ? DateTime.tryParse(json['createdAt'].toString()) : null,
    );
  }
}

class DocIntelDocumentSummary {
  final int id;
  final int orderId;
  final String filename;
  final String mimeType;
  final String fileExt;
  final int sizeBytes;
  final int? pageCount;
  final bool pageCountDeferred;
  final bool encrypted;
  final String status;
  final String jobStatus;

  const DocIntelDocumentSummary({
    required this.id,
    required this.orderId,
    required this.filename,
    required this.mimeType,
    required this.fileExt,
    required this.sizeBytes,
    this.pageCount,
    this.pageCountDeferred = false,
    this.encrypted = true,
    required this.status,
    required this.jobStatus,
  });

  factory DocIntelDocumentSummary.fromJson(Map<String, dynamic> json) {
    return DocIntelDocumentSummary(
      id: (json['id'] as num?)?.toInt() ?? 0,
      orderId: (json['orderId'] as num?)?.toInt() ?? 0,
      filename: json['filename'] as String? ?? 'document',
      mimeType: json['mimeType'] as String? ?? 'application/octet-stream',
      fileExt: json['fileExt'] as String? ?? '',
      sizeBytes: (json['sizeBytes'] as num?)?.toInt() ?? 0,
      pageCount: (json['pageCount'] as num?)?.toInt(),
      pageCountDeferred: json['pageCountDeferred'] as bool? ?? false,
      encrypted: json['encrypted'] as bool? ?? true,
      status: json['status'] as String? ?? 'STORED',
      jobStatus: json['jobStatus'] as String? ?? 'DORMANT',
    );
  }
}

class DocIntelActionResponse {
  final DocIntelCandidate candidate;
  final int workspaceRevision;
  final bool idempotentReplay;

  const DocIntelActionResponse({
    required this.candidate,
    required this.workspaceRevision,
    required this.idempotentReplay,
  });

  factory DocIntelActionResponse.fromJson(Map<String, dynamic> json) {
    return DocIntelActionResponse(
      candidate: DocIntelCandidate.fromJson(json['candidate'] as Map<String, dynamic>),
      workspaceRevision: (json['workspaceRevision'] as num?)?.toInt() ?? 1,
      idempotentReplay: json['idempotentReplay'] as bool? ?? false,
    );
  }
}

class DocIntelJobStatus {
  final int jobId;
  final int orderId;
  final int documentId;
  final String status;
  final int attempts;
  final int maxAttempts;
  final String? errorCode;
  final String? errorMessage;
  final int pagesPersisted;
  final int candidatesCreated;
  final bool idempotentReplay;
  final String? stage;
  final int? currentPage;
  final int? totalPages;
  final int? completedPages;
  final int? progressPercent;
  final int? updatedAtMs;

  const DocIntelJobStatus({
    required this.jobId,
    required this.orderId,
    required this.documentId,
    required this.status,
    required this.attempts,
    required this.maxAttempts,
    this.errorCode,
    this.errorMessage,
    this.pagesPersisted = 0,
    this.candidatesCreated = 0,
    this.idempotentReplay = false,
    this.stage,
    this.currentPage,
    this.totalPages,
    this.completedPages,
    this.progressPercent,
    this.updatedAtMs,
  });

  bool get isActive => status == 'QUEUED' || status == 'PROCESSING';
  bool get isCompleted => status == 'COMPLETED';
  bool get isTerminal => status == 'COMPLETED' || status == 'FAILED' || status == 'CANCELLED';

  String get stageDisplayLabel {
    switch ((stage ?? '').toUpperCase()) {
      case 'VALIDATING':
        return 'Validating document';
      case 'CONVERTING_DOC':
        return 'Converting legacy .doc';
      case 'RENDERING_PAGE':
        return 'Rendering page';
      case 'ORIENTATION_DETECT':
        return 'Detecting orientation';
      case 'OCR_PAGE':
        return 'Running OCR';
      case 'PAGE_DONE':
        return 'Processed page';
      case 'SAVING_RESULTS':
        return 'Saving results';
      case 'COMPLETED':
        return 'Completed';
      default:
        return status;
    }
  }

  String get progressSummary {
    if (isCompleted) {
      return 'Completed | 100%';
    }
    if (progressPercent == null) {
      return 'Processing — progress unavailable';
    }
    final hasPages = currentPage != null && totalPages != null && totalPages! > 0;
    final pageText = hasPages ? ': page $currentPage of $totalPages' : '';
    return '$stageDisplayLabel$pageText | $progressPercent%';
  }

  factory DocIntelJobStatus.fromJson(Map<String, dynamic> json) {
    return DocIntelJobStatus(
      jobId: (json['jobId'] as num?)?.toInt() ?? 0,
      orderId: (json['orderId'] as num?)?.toInt() ?? 0,
      documentId: (json['documentId'] as num?)?.toInt() ?? 0,
      status: json['status'] as String? ?? 'DORMANT',
      attempts: (json['attempts'] as num?)?.toInt() ?? 0,
      maxAttempts: (json['maxAttempts'] as num?)?.toInt() ?? 2,
      errorCode: json['errorCode'] as String?,
      errorMessage: json['errorMessage'] as String?,
      pagesPersisted: (json['pagesPersisted'] as num?)?.toInt() ?? 0,
      candidatesCreated: (json['candidatesCreated'] as num?)?.toInt() ?? 0,
      idempotentReplay: json['idempotentReplay'] as bool? ?? false,
      stage: json['stage'] as String?,
      currentPage: (json['currentPage'] as num?)?.toInt(),
      totalPages: (json['totalPages'] as num?)?.toInt(),
      completedPages: (json['completedPages'] as num?)?.toInt(),
      progressPercent: (json['progressPercent'] as num?)?.toInt(),
      updatedAtMs: (json['updatedAtMs'] as num?)?.toInt(),
    );
  }
}

class DocIntelApiException implements Exception {
  final int? statusCode;
  final String message;

  const DocIntelApiException({this.statusCode, required this.message});

  bool get isConflict => statusCode == 409;
  bool get isUnprocessable => statusCode == 422;
  bool get isForbidden => statusCode == 403;
  bool get isLocked => statusCode == 423;
  bool get isNetworkError => statusCode == null;

  @override
  String toString() => message;
}

