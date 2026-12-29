import 'dart:convert';
import 'dart:typed_data';
import 'package:dio/dio.dart';
import '../../../services/api_service.dart';
import '../models/doc_intel_models.dart';

/// Client for Phase 1 / Phase 3B Document Intelligence backend endpoints.
/// Strictly NEVER fabricates OCR output or writes unverified values to autosave.
class DocIntelApiService {
  final Dio _dio;

  DocIntelApiService({Dio? dio}) : _dio = dio ?? ApiService().dio;

  Future<List<DocIntelDocumentSummary>> listDocuments(int orderId) async {
    try {
      final response = await _dio.get('/api/v1/orders/$orderId/intel-documents');
      final raw = response.data is String ? jsonDecode(response.data as String) : response.data;
      if (raw is List) {
        return raw
            .whereType<Map<String, dynamic>>()
            .map(DocIntelDocumentSummary.fromJson)
            .toList(growable: false);
      }
      return const [];
    } on DioException catch (e) {
      throw _mapError(e, 'Failed to load intelligence documents');
    }
  }

  Future<List<DocIntelCandidate>> listCandidates(int orderId) async {
    try {
      final response = await _dio.get('/api/v1/orders/$orderId/intel-candidates');
      final raw = response.data is String ? jsonDecode(response.data as String) : response.data;
      if (raw is List) {
        return raw
            .whereType<Map<String, dynamic>>()
            .map(DocIntelCandidate.fromJson)
            .toList(growable: false);
      }
      return const [];
    } on DioException catch (e) {
      throw _mapError(e, 'Failed to load OCR candidates');
    }
  }

  Future<DocIntelActionResponse> confirmCandidate({
    required int orderId,
    required int candidateId,
    required int expectedCandidateVersion,
    required int expectedWorkspaceRevision,
    required String adoptedEnglishValue,
  }) async {
    try {
      final response = await _dio.post(
        '/api/v1/orders/$orderId/intel-candidates/$candidateId/confirm',
        data: {
          'expectedCandidateVersion': expectedCandidateVersion,
          'expectedWorkspaceRevision': expectedWorkspaceRevision,
          'adoptedEnglishValue': adoptedEnglishValue,
        },
      );
      final raw = response.data is String ? jsonDecode(response.data as String) : response.data;
      return DocIntelActionResponse.fromJson(raw as Map<String, dynamic>);
    } on DioException catch (e) {
      throw _mapError(e, 'Failed to confirm candidate', isDraftMutation: true);
    }
  }

  Future<DocIntelActionResponse> rejectCandidate({
    required int orderId,
    required int candidateId,
    required int expectedCandidateVersion,
    String? reasonCode,
  }) async {
    try {
      final response = await _dio.post(
        '/api/v1/orders/$orderId/intel-candidates/$candidateId/reject',
        data: {
          'expectedCandidateVersion': expectedCandidateVersion,
          if (reasonCode != null && reasonCode.isNotEmpty) 'reasonCode': reasonCode,
        },
      );
      final raw = response.data is String ? jsonDecode(response.data as String) : response.data;
      return DocIntelActionResponse.fromJson(raw as Map<String, dynamic>);
    } on DioException catch (e) {
      throw _mapError(e, 'Failed to reject candidate', isDraftMutation: true);
    }
  }

  Future<DocIntelActionResponse> reopenCandidate({
    required int orderId,
    required int candidateId,
    required int expectedCandidateVersion,
    String? reasonCode,
  }) async {
    try {
      final response = await _dio.post(
        '/api/v1/orders/$orderId/intel-candidates/$candidateId/reopen',
        data: {
          'expectedCandidateVersion': expectedCandidateVersion,
          if (reasonCode != null && reasonCode.isNotEmpty) 'reasonCode': reasonCode,
        },
      );
      final raw = response.data is String ? jsonDecode(response.data as String) : response.data;
      return DocIntelActionResponse.fromJson(raw as Map<String, dynamic>);
    } on DioException catch (e) {
      throw _mapError(e, 'Failed to reopen candidate', isDraftMutation: true);
    }
  }

  Future<List<DocIntelDocumentSummary>> uploadDocument({
    required int orderId,
    required String filename,
    required Uint8List bytes,
  }) async {
    try {
      final formData = FormData.fromMap({
        'files': MultipartFile.fromBytes(bytes, filename: filename),
      });
      final response = await _dio.post(
        '/api/v1/orders/$orderId/intel-documents',
        data: formData,
      );
      final raw = response.data is String ? jsonDecode(response.data as String) : response.data;
      if (raw is List) {
        return raw.whereType<Map<String, dynamic>>().map((entry) {
          final docJson = entry['document'] is Map<String, dynamic>
              ? entry['document'] as Map<String, dynamic>
              : entry;
          return DocIntelDocumentSummary.fromJson(docJson);
        }).toList(growable: false);
      }
      return const [];
    } on DioException catch (e) {
      throw _mapError(e, 'Failed to upload intelligence document');
    }
  }

  Future<DocIntelJobStatus> processDocument({
    required int orderId,
    required int documentId,
    String? langHint,
  }) async {
    try {
      final response = await _dio.post(
        '/api/v1/orders/$orderId/intel-documents/$documentId/process',
        queryParameters: langHint != null && langHint.isNotEmpty ? {'langHint': langHint} : null,
        options: Options(
          sendTimeout: const Duration(seconds: 260),
          receiveTimeout: const Duration(seconds: 260),
        ),
      );
      final raw = response.data is String ? jsonDecode(response.data as String) : response.data;
      return DocIntelJobStatus.fromJson(raw as Map<String, dynamic>);
    } on DioException catch (e) {
      throw _mapError(e, 'Failed to process document', isProcessing: true);
    }
  }

  Future<DocIntelJobStatus> retryDocument({
    required int orderId,
    required int documentId,
    String? langHint,
  }) async {
    try {
      final response = await _dio.post(
        '/api/v1/orders/$orderId/intel-documents/$documentId/retry',
        queryParameters: langHint != null && langHint.isNotEmpty ? {'langHint': langHint} : null,
        options: Options(
          sendTimeout: const Duration(seconds: 260),
          receiveTimeout: const Duration(seconds: 260),
        ),
      );
      final raw = response.data is String ? jsonDecode(response.data as String) : response.data;
      return DocIntelJobStatus.fromJson(raw as Map<String, dynamic>);
    } on DioException catch (e) {
      throw _mapError(e, 'Failed to retry document processing', isProcessing: true);
    }
  }

  Future<void> deleteDocument({
    required int orderId,
    required int documentId,
  }) async {
    try {
      await _dio.delete('/api/v1/orders/$orderId/intel-documents/$documentId');
    } on DioException catch (e) {
      throw _mapError(e, 'Failed to delete document');
    }
  }

  Future<DocIntelJobStatus> cancelDocumentJob({
    required int orderId,
    required int documentId,
  }) async {
    try {
      final response = await _dio.post(
        '/api/v1/orders/$orderId/intel-documents/$documentId/cancel',
      );
      final raw = response.data is String ? jsonDecode(response.data as String) : response.data;
      return DocIntelJobStatus.fromJson(raw as Map<String, dynamic>);
    } on DioException catch (e) {
      throw _mapError(e, 'Failed to cancel document job');
    }
  }

  Future<DocIntelJobStatus> getJobStatus({
    required int orderId,
    required int documentId,
  }) async {
    try {
      final response = await _dio.get(
        '/api/v1/orders/$orderId/intel-documents/$documentId/job',
      );
      final raw = response.data is String ? jsonDecode(response.data as String) : response.data;
      return DocIntelJobStatus.fromJson(raw as Map<String, dynamic>);
    } on DioException catch (e) {
      throw _mapError(e, 'Failed to load job status');
    }
  }

  /// Retrieves decrypted PNG bytes for an actual uploaded document page.
  /// Returns HTTP 422 for DOC/DOCX, 403/404/423 for unauthorized/missing/locked orders.
  Future<Uint8List> fetchPageImageBytes({
    required int orderId,
    required int documentId,
    required int pageNumber,
  }) async {
    try {
      final response = await _dio.get<List<int>>(
        '/api/v1/orders/$orderId/intel-documents/$documentId/pages/$pageNumber',
        options: Options(responseType: ResponseType.bytes),
      );
      final bytes = response.data;
      if (bytes == null || bytes.isEmpty) {
        throw const DocIntelApiException(statusCode: 500, message: 'Empty page image response');
      }
      return Uint8List.fromList(bytes);
    } on DioException catch (e) {
      throw _mapError(e, 'Failed to load rendered source page');
    }
  }

  DocIntelApiException _mapError(
    DioException e,
    String fallback, {
    bool isDraftMutation = false,
    bool isProcessing = false,
  }) {
    final code = e.response?.statusCode;
    final data = e.response?.data;
    String msg = fallback;
    if (data is Map && data['error'] != null) {
      msg = data['error'].toString();
    } else if (data is String && data.trim().isNotEmpty) {
      try {
        final decoded = jsonDecode(data);
        if (decoded is Map && decoded['error'] != null) {
          msg = decoded['error'].toString();
        } else {
          msg = data;
        }
      } catch (_) {
        msg = data;
      }
    } else if (code == null) {
      if (isDraftMutation) {
        msg = 'Network error. Your draft correction has been preserved.';
      } else if (isProcessing) {
        msg = 'Connection interrupted or request timed out. Checking document processing status.';
      } else {
        msg = 'Connection interrupted or request timed out. Please refresh and try again.';
      }
    }
    return DocIntelApiException(statusCode: code, message: msg);
  }
}

