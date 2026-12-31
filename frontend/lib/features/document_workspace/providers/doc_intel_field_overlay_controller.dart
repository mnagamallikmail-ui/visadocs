import 'dart:async';
import 'dart:typed_data';
import 'package:flutter/material.dart';
import '../models/doc_intel_models.dart';
import '../services/doc_intel_api_service.dart';

/// Standalone ChangeNotifier managing Document Intelligence overlays,
/// source-evidence state, and explicit confirmation calls.
///
/// STRICT ISOLATION:
/// - Never writes unverified values into DocumentWorkspaceModel.values,
///   _deltaValues, IndexedDB, or WorkspaceAutosaveQueue.
/// - All methods are safe no-ops when [enabled] is false.
class DocIntelFieldOverlayController extends ChangeNotifier {
  final int orderId;
  final DocIntelApiService _api;
  final bool enabled;
  final void Function(String fieldKey, String confirmedValue, int serverRevision)? onConfirmedServerSync;

  int _workspaceRevision;
  List<DocIntelDocumentSummary> _documents = const [];
  List<DocIntelCandidate> _candidates = const [];
  String? _selectedFieldKey;
  int? _selectedCandidateId;
  int _pageImageRequestSeq = 0;
  int? _pendingCandidateId;
  Uint8List? _pageImageBytes;
  bool _isLoadingPageImage = false;
  String? _pageImageError;
  String? _errorMessage;
  String? _statusMessage;
  bool _isLoading = false;
  bool _isUploading = false;
  int? _busyDocId;
  DocIntelJobStatus? _activeProgress;
  Timer? _progressTimer;
  int? _pollingDocId;
  bool _pollInFlight = false;
  bool _disposed = false;

  DocIntelFieldOverlayController({
    required this.orderId,
    required int workspaceRevision,
    required this.enabled,
    DocIntelApiService? apiService,
    this.onConfirmedServerSync,
  })  : _workspaceRevision = workspaceRevision,
        _api = apiService ?? DocIntelApiService();

  int get workspaceRevision => _workspaceRevision;
  List<DocIntelDocumentSummary> get documents => _documents;
  List<DocIntelCandidate> get candidates => _candidates;
  String? get selectedFieldKey => _selectedFieldKey;
  int? get selectedCandidateId => _selectedCandidateId;
  int? get pendingCandidateId => _pendingCandidateId;
  Uint8List? get pageImageBytes => _pageImageBytes;
  bool get isLoadingPageImage => _isLoadingPageImage;
  String? get pageImageError => _pageImageError;
  String? get errorMessage => _errorMessage;
  String? get statusMessage => _statusMessage;
  bool get isLoading => _isLoading;
  bool get isUploading => _isUploading;
  int? get busyDocId => _busyDocId;
  int? get pollingDocId => _pollingDocId;
  DocIntelJobStatus? get activeProgress => _activeProgress;

  @override
  void dispose() {
    _disposed = true;
    _stopProgressPolling();
    super.dispose();
  }

  void _startProgressPolling(int documentId) {
    if (_disposed || !enabled) return;
    if (_pollingDocId == documentId && _progressTimer != null) return;
    _stopProgressPolling();
    _pollingDocId = documentId;
    _progressTimer = Timer.periodic(const Duration(seconds: 2), (_) => _pollProgressOnce(documentId));
  }

  void _stopProgressPolling() {
    _progressTimer?.cancel();
    _progressTimer = null;
    _pollingDocId = null;
    _pollInFlight = false;
  }

  Future<void> _pollProgressOnce(int documentId) async {
    if (_disposed || _pollInFlight || _pollingDocId != documentId) return;
    _pollInFlight = true;
    try {
      final status = await _api.getJobStatus(orderId: orderId, documentId: documentId);
      if (_disposed || _pollingDocId != documentId) return;
      if (status.isTerminal) {
        _stopProgressPolling();
        if (status.isCompleted) {
          _activeProgress = status;
          _statusMessage = 'Doc #$documentId: COMPLETED | 100% (pages: ${status.pagesPersisted}, candidates: ${status.candidatesCreated})';
          _errorMessage = null;
          _busyDocId = null;
          await refresh();
        } else if (status.status == 'FAILED') {
          _activeProgress = null;
          _statusMessage = null;
          _errorMessage = _formatTerminalFailure(documentId, status);
          _busyDocId = null;
          await refresh(clearError: false);
        } else if (status.status == 'CANCELLED') {
          _activeProgress = null;
          _errorMessage = null;
          _statusMessage = 'Doc #$documentId: CANCELLED';
          _busyDocId = null;
          await refresh(clearError: false);
        }
        return;
      }
      _activeProgress = status;
      _safeNotify();
    } catch (_) {
      // Progress poll failure is non-fatal; keep existing authoritative status
    } finally {
      _pollInFlight = false;
    }
  }

  String _formatTerminalFailure(int documentId, DocIntelJobStatus status) {
    final code = status.errorCode?.trim();
    final msg = status.errorMessage?.trim();
    if (code != null && code.isNotEmpty && msg != null && msg.isNotEmpty) {
      return 'Doc #$documentId failed ($code): $msg';
    }
    if (msg != null && msg.isNotEmpty) {
      return 'Doc #$documentId failed: $msg';
    }
    if (code != null && code.isNotEmpty) {
      return 'Doc #$documentId failed ($code).';
    }
    return 'Doc #$documentId processing failed.';
  }

  Future<void> _reconcileAfterNetworkInterruption(int documentId) async {
    _statusMessage = 'Connection interrupted or request timed out. Checking document processing status.';
    _safeNotify();
    try {
      final status = await _api.getJobStatus(orderId: orderId, documentId: documentId);
      if (_disposed) return;
      if (status.isActive) {
        _activeProgress = status;
        _errorMessage = null;
        _statusMessage = 'Doc #$documentId is still ${status.status}. Tracking live progress.';
        _startProgressPolling(documentId);
      } else if (status.isCompleted) {
        _stopProgressPolling();
        _activeProgress = status;
        _errorMessage = null;
        _statusMessage = 'Doc #$documentId: COMPLETED | 100% (pages: ${status.pagesPersisted}, candidates: ${status.candidatesCreated})';
        await refresh();
      } else if (status.status == 'FAILED') {
        _stopProgressPolling();
        _activeProgress = null;
        _statusMessage = null;
        _errorMessage = _formatTerminalFailure(documentId, status);
        await refresh(clearError: false);
      } else {
        _stopProgressPolling();
        _activeProgress = null;
        _errorMessage = null;
        _statusMessage = 'Doc #$documentId: ${status.status}';
        await refresh(clearError: false);
      }
    } catch (_) {
      _stopProgressPolling();
      _activeProgress = null;
      _statusMessage = null;
      _errorMessage = 'Connection interrupted and current status could not be confirmed. Do not retry automatically; refresh status first.';
    }
    _safeNotify();
  }

  void _safeNotify() {
    if (!_disposed) {
      notifyListeners();
    }
  }

  static String canonicalKey(String rawKey) => rawKey.trim().toUpperCase();

  void syncWorkspaceRevision(int serverRevision) {
    if (serverRevision > _workspaceRevision) {
      _workspaceRevision = serverRevision;
    }
  }

  /// Exact canonical field-key match only (never fuzzy matching).
  List<DocIntelCandidate> candidatesForField(String fieldKey) {
    if (!enabled) return const [];
    final key = canonicalKey(fieldKey);
    if (key.isEmpty) return const [];
    return _candidates.where((c) => canonicalKey(c.fieldKey) == key).toList(growable: false);
  }

  List<DocIntelCandidate> actionableCandidatesForField(String fieldKey) {
    if (!enabled) return const [];
    return candidatesForField(fieldKey).where((c) => c.isActionable).toList(growable: false);
  }

  bool hasCandidatesForField(String fieldKey) => candidatesForField(fieldKey).isNotEmpty;

  Future<void> refresh({bool clearError = true}) async {
    if (!enabled || _isLoading) return;
    _isLoading = true;
    if (clearError) {
      _errorMessage = null;
    }
    _safeNotify();
    try {
      final results = await Future.wait([
        _api.listDocuments(orderId),
        _api.listCandidates(orderId),
      ]);
      _documents = results[0] as List<DocIntelDocumentSummary>;
      _candidates = results[1] as List<DocIntelCandidate>;
      // Resume live progress polling automatically after browser refresh if a job is active
      if (_pollingDocId == null && !_disposed) {
        for (final doc in _documents) {
          if (doc.jobStatus == 'PROCESSING' || doc.jobStatus == 'QUEUED') {
            _startProgressPolling(doc.id);
            break;
          }
        }
      }
    } catch (e) {
      _errorMessage = e.toString();
    } finally {
      _isLoading = false;
    }
    _safeNotify();
  }

  Future<bool> uploadDocument({required String filename, required Uint8List bytes}) async {
    if (!enabled || _isUploading) return false;
    _isUploading = true;
    _errorMessage = null;
    _statusMessage = null;
    _safeNotify();
    try {
      final uploaded = await _api.uploadDocument(orderId: orderId, filename: filename, bytes: bytes);
      _statusMessage = 'Uploaded ${uploaded.length} document(s) (DORMANT — click Process to run OCR).';
      _isUploading = false;
      await refresh();
      return true;
    } catch (e) {
      _errorMessage = e.toString();
      _isUploading = false;
      _safeNotify();
      return false;
    }
  }

  Future<bool> processDocument(int documentId, {String? langHint}) async {
    if (!enabled || _busyDocId != null) return false;
    _busyDocId = documentId;
    _errorMessage = null;
    _statusMessage = null;
    _activeProgress = null;
    _startProgressPolling(documentId);
    _safeNotify();
    try {
      final job = await _api.processDocument(orderId: orderId, documentId: documentId, langHint: langHint);
      if (job.isActive) {
        // HTTP 202 Accepted: keep polling live stage progress until terminal DB status
        _activeProgress = job;
        _errorMessage = null;
        _statusMessage = 'Doc #$documentId: ${job.status}. Tracking live progress.';
        _busyDocId = documentId;
        _startProgressPolling(documentId);
        await refresh(clearError: false);
        return true;
      }
      _stopProgressPolling();
      if (job.isCompleted) {
        _activeProgress = job;
        _statusMessage = 'Doc #$documentId: COMPLETED | 100% (pages: ${job.pagesPersisted}, candidates: ${job.candidatesCreated})';
        _errorMessage = null;
        _busyDocId = null;
        await refresh();
      } else if (job.status == 'FAILED') {
        _activeProgress = null;
        _statusMessage = null;
        _errorMessage = _formatTerminalFailure(documentId, job);
        _busyDocId = null;
        await refresh(clearError: false);
      } else if (job.status == 'CANCELLED') {
        _activeProgress = null;
        _errorMessage = null;
        _statusMessage = 'Doc #$documentId: CANCELLED';
        _busyDocId = null;
        await refresh(clearError: false);
      } else {
        _activeProgress = job;
        _statusMessage = 'Doc #$documentId: ${job.status} (pages: ${job.pagesPersisted}, candidates: ${job.candidatesCreated})';
        _busyDocId = null;
        await refresh();
      }
      return true;
    } on DocIntelApiException catch (e) {
      _busyDocId = null;
      if (e.isNetworkError) {
        await _reconcileAfterNetworkInterruption(documentId);
        return false;
      }
      _stopProgressPolling();
      _activeProgress = null;
      _statusMessage = null;
      _errorMessage = e.toString();
      _safeNotify();
      return false;
    } catch (e) {
      _stopProgressPolling();
      _activeProgress = null;
      _statusMessage = null;
      _errorMessage = e.toString();
      _busyDocId = null;
      _safeNotify();
      return false;
    }
  }

  Future<bool> retryDocument(int documentId, {String? langHint}) async {
    if (!enabled || _busyDocId != null) return false;
    _busyDocId = documentId;
    _errorMessage = null;
    _statusMessage = null;
    _activeProgress = null;
    _startProgressPolling(documentId);
    _safeNotify();
    try {
      final job = await _api.retryDocument(orderId: orderId, documentId: documentId, langHint: langHint);
      if (job.isActive) {
        // HTTP 202 Accepted: keep polling live stage progress until terminal DB status
        _activeProgress = job;
        _errorMessage = null;
        _statusMessage = 'Doc #$documentId retry: ${job.status}. Tracking live progress.';
        _busyDocId = documentId;
        _startProgressPolling(documentId);
        await refresh(clearError: false);
        return true;
      }
      _stopProgressPolling();
      if (job.isCompleted) {
        _activeProgress = job;
        _statusMessage = 'Doc #$documentId retry: COMPLETED | 100% (pages: ${job.pagesPersisted}, candidates: ${job.candidatesCreated})';
        _errorMessage = null;
        _busyDocId = null;
        await refresh();
      } else if (job.status == 'FAILED') {
        _activeProgress = null;
        _statusMessage = null;
        _errorMessage = _formatTerminalFailure(documentId, job);
        _busyDocId = null;
        await refresh(clearError: false);
      } else if (job.status == 'CANCELLED') {
        _activeProgress = null;
        _errorMessage = null;
        _statusMessage = 'Doc #$documentId retry: CANCELLED';
        _busyDocId = null;
        await refresh(clearError: false);
      } else {
        _activeProgress = job;
        _statusMessage = 'Doc #$documentId retry: ${job.status} (pages: ${job.pagesPersisted}, candidates: ${job.candidatesCreated})';
        _busyDocId = null;
        await refresh();
      }
      return true;
    } on DocIntelApiException catch (e) {
      _busyDocId = null;
      if (e.isNetworkError) {
        await _reconcileAfterNetworkInterruption(documentId);
        return false;
      }
      _stopProgressPolling();
      _activeProgress = null;
      _statusMessage = null;
      _errorMessage = e.toString();
      _safeNotify();
      return false;
    } catch (e) {
      _stopProgressPolling();
      _activeProgress = null;
      _statusMessage = null;
      _errorMessage = e.toString();
      _busyDocId = null;
      _safeNotify();
      return false;
    }
  }

  Future<bool> deleteDocument(int documentId) async {
    if (!enabled || _busyDocId != null) return false;
    _busyDocId = documentId;
    _errorMessage = null;
    _statusMessage = null;
    _safeNotify();
    try {
      await _api.deleteDocument(orderId: orderId, documentId: documentId);
      if (_selectedFieldKey != null) {
        final remaining = candidatesForField(_selectedFieldKey!).where((c) => c.documentId != documentId);
        if (remaining.isEmpty) {
          clearSelection();
        }
      }
      _stopProgressPolling();
      if (_activeProgress?.documentId == documentId) {
        _activeProgress = null;
      }
      _statusMessage = 'Deleted uploaded document #$documentId. Confirmed report values and audit history remain preserved.';
      _busyDocId = null;
      await refresh();
      return true;
    } catch (e) {
      _errorMessage = e.toString();
      _busyDocId = null;
      _safeNotify();
      return false;
    }
  }

  Future<DocIntelJobStatus?> fetchJobDetails(int documentId) async {
    if (!enabled) return null;
    try {
      return await _api.getJobStatus(orderId: orderId, documentId: documentId);
    } catch (e) {
      _errorMessage = e.toString();
      _safeNotify();
      return null;
    }
  }

  Future<bool> cancelDocumentJob(int documentId) async {
    if (!enabled) return false;
    _errorMessage = null;
    _safeNotify();
    try {
      final job = await _api.cancelDocumentJob(orderId: orderId, documentId: documentId);
      _stopProgressPolling();
      _activeProgress = null;
      _errorMessage = null;
      _statusMessage = 'Doc #$documentId: ${job.status}';
      if (_busyDocId == documentId) {
        _busyDocId = null;
      }
      await refresh(clearError: false);
      return true;
    } catch (e) {
      _errorMessage = e.toString();
      _safeNotify();
      return false;
    }
  }

  Future<void> selectField(String fieldKey) async {
    if (!enabled) return;
    final key = canonicalKey(fieldKey);
    final fieldCands = candidatesForField(key);
    if (fieldCands.isEmpty) return;
    await selectCandidate(fieldCands.first);
  }

  /// Phase 8J: Selects a specific candidate (including when switching competing
  /// multi-document sources) and fetches that exact document/page PNG with a
  /// monotonic request sequence guard to prevent stale image overwrites.
  Future<void> selectCandidate(DocIntelCandidate candidate) async {
    if (!enabled) return;
    final key = canonicalKey(candidate.fieldKey);
    _selectedFieldKey = key;
    _selectedCandidateId = candidate.id;
    _pageImageBytes = null;
    _pageImageError = null;
    _errorMessage = null;
    final reqId = ++_pageImageRequestSeq;
    _isLoadingPageImage = candidate.pageNumber != null;
    _safeNotify();

    if (candidate.pageNumber == null) return;
    try {
      final bytes = await _api.fetchPageImageBytes(
        orderId: orderId,
        documentId: candidate.documentId,
        pageNumber: candidate.pageNumber!,
      );
      if (_disposed || reqId != _pageImageRequestSeq || _selectedCandidateId != candidate.id) {
        return;
      }
      _pageImageBytes = bytes;
      _isLoadingPageImage = false;
    } on DocIntelApiException catch (e) {
      if (_disposed || reqId != _pageImageRequestSeq || _selectedCandidateId != candidate.id) {
        return;
      }
      _isLoadingPageImage = false;
      _pageImageError = e.isUnprocessable
          ? 'Text/Metadata Evidence Only — Page ${candidate.pageNumber}'
              '${candidate.paragraphIndex != null ? ', Paragraph ${candidate.paragraphIndex! + 1}' : ''} '
              '(DOC/DOCX page preview unavailable; no highlight drawn)'
          : e.message;
    } catch (e) {
      if (_disposed || reqId != _pageImageRequestSeq || _selectedCandidateId != candidate.id) {
        return;
      }
      _isLoadingPageImage = false;
      _pageImageError = 'Page image unavailable: $e';
    }
    _safeNotify();
  }

  void clearSelection() {
    _pageImageRequestSeq++;
    _selectedFieldKey = null;
    _selectedCandidateId = null;
    _pageImageBytes = null;
    _pageImageError = null;
    _isLoadingPageImage = false;
    _safeNotify();
  }

  Future<bool> confirmCandidate(DocIntelCandidate candidate, String adoptedEnglishValue) async {
    if (!enabled || _pendingCandidateId != null) return false;
    final trimmed = adoptedEnglishValue.trim();
    if (trimmed.isEmpty) {
      _errorMessage = candidate.isUntranslated
          ? 'Untranslated regional text — enter verified English manually in Source Evidence before confirming.'
          : 'Verified English value is required before confirming candidate.';
      _safeNotify();
      return false;
    }
    _pendingCandidateId = candidate.id;
    _errorMessage = null;
    _safeNotify();
    try {
      final resp = await _api.confirmCandidate(
        orderId: orderId,
        candidateId: candidate.id,
        expectedCandidateVersion: candidate.version,
        expectedWorkspaceRevision: _workspaceRevision,
        adoptedEnglishValue: trimmed,
      );
      _workspaceRevision = resp.workspaceRevision;
      final confirmedValue = resp.candidate.englishText.trim().isNotEmpty
          ? resp.candidate.englishText
          : trimmed;
      onConfirmedServerSync?.call(
        resp.candidate.fieldKey,
        confirmedValue,
        resp.workspaceRevision,
      );
      _statusMessage = 'Confirmed ${candidate.fieldKey} (rev ${resp.workspaceRevision}).';
      await refresh();
      return true;
    } catch (e) {
      _errorMessage = e.toString();
      _safeNotify();
      return false;
    } finally {
      _pendingCandidateId = null;
      _safeNotify();
    }
  }

  Future<bool> rejectCandidate(DocIntelCandidate candidate) async {
    if (!enabled || _pendingCandidateId != null) return false;
    _pendingCandidateId = candidate.id;
    _errorMessage = null;
    notifyListeners();
    try {
      await _api.rejectCandidate(
        orderId: orderId,
        candidateId: candidate.id,
        expectedCandidateVersion: candidate.version,
      );
      await refresh();
      return true;
    } catch (e) {
      _errorMessage = e.toString();
      notifyListeners();
      return false;
    } finally {
      _pendingCandidateId = null;
      notifyListeners();
    }
  }

  Future<bool> reopenCandidate(DocIntelCandidate candidate) async {
    if (!enabled || _pendingCandidateId != null) return false;
    _pendingCandidateId = candidate.id;
    _errorMessage = null;
    notifyListeners();
    try {
      await _api.reopenCandidate(
        orderId: orderId,
        candidateId: candidate.id,
        expectedCandidateVersion: candidate.version,
      );
      await refresh();
      return true;
    } catch (e) {
      _errorMessage = e.toString();
      notifyListeners();
      return false;
    } finally {
      _pendingCandidateId = null;
      notifyListeners();
    }
  }
}

/// Non-invasive InheritedNotifier scope mounted ONLY when `docIntelEnabled == true`.
/// When absent (`null`), inline placeholder widgets render 100% identically to baseline.
class DocIntelOverlayScope extends InheritedNotifier<DocIntelFieldOverlayController> {
  const DocIntelOverlayScope({
    super.key,
    required DocIntelFieldOverlayController controller,
    required super.child,
  }) : super(notifier: controller);

  static DocIntelFieldOverlayController? maybeOf(BuildContext context) {
    return context.dependOnInheritedWidgetOfExactType<DocIntelOverlayScope>()?.notifier;
  }
}

