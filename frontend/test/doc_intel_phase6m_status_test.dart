import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:provaluer_frontend/features/document_workspace/models/doc_intel_models.dart';
import 'package:provaluer_frontend/features/document_workspace/providers/doc_intel_field_overlay_controller.dart';
import 'package:provaluer_frontend/features/document_workspace/services/doc_intel_api_service.dart';
import 'package:provaluer_frontend/features/document_workspace/widgets/doc_intel_workspace_bar_widget.dart';

class _FakePhase6MApi extends DocIntelApiService {
  List<DocIntelDocumentSummary> docs = const [];
  DocIntelJobStatus Function()? nextJobStatus;
  Future<DocIntelJobStatus> Function()? onProcess;
  Future<DocIntelJobStatus> Function()? onRetry;
  Future<DocIntelJobStatus> Function()? onCancel;

  @override
  Future<List<DocIntelDocumentSummary>> listDocuments(int orderId) async => docs;

  @override
  Future<List<DocIntelCandidate>> listCandidates(int orderId) async => const [];

  @override
  Future<DocIntelJobStatus> getJobStatus({required int orderId, required int documentId}) async {
    return nextJobStatus!();
  }

  @override
  Future<DocIntelJobStatus> processDocument({required int orderId, required int documentId, String? langHint}) {
    return onProcess!();
  }

  @override
  Future<DocIntelJobStatus> retryDocument({required int orderId, required int documentId, String? langHint}) {
    return onRetry!();
  }

  @override
  Future<DocIntelJobStatus> cancelDocumentJob({required int orderId, required int documentId}) {
    return onCancel!();
  }
}

DocIntelDocumentSummary _doc(int id, String jobStatus) => DocIntelDocumentSummary(
      id: id,
      orderId: 115,
      filename: 'deed_$id.pdf',
      mimeType: 'application/pdf',
      fileExt: 'pdf',
      sizeBytes: 1024,
      pageCount: 5,
      encrypted: true,
      status: 'STORED',
      jobStatus: jobStatus,
    );

DocIntelJobStatus _job(
  int docId,
  String status, {
  String? errorCode,
  String? errorMessage,
  String? stage,
  int? currentPage,
  int? totalPages,
  int? progressPercent,
}) =>
    DocIntelJobStatus(
      jobId: docId,
      orderId: 115,
      documentId: docId,
      status: status,
      attempts: 1,
      maxAttempts: 2,
      errorCode: errorCode,
      errorMessage: errorMessage,
      stage: stage,
      currentPage: currentPage,
      totalPages: totalPages,
      progressPercent: progressPercent,
    );

void main() {
  test('network interruption followed by FAILED clears green PROCESSING and preserves red error', () async {
    final api = _FakePhase6MApi();
    api.docs = [_doc(5, 'FAILED')];
    api.nextJobStatus = () => _job(
          5,
          'FAILED',
          errorCode: 'JOB_TIMEOUT',
          errorMessage: 'Processing exceeded time budget; partial output discarded.',
        );
    api.onProcess = () async => throw const DocIntelApiException(
          statusCode: null,
          message: 'Connection interrupted or request timed out.',
        );

    final ctrl = DocIntelFieldOverlayController(
      orderId: 115,
      workspaceRevision: 1,
      enabled: true,
      apiService: api,
    );

    final ok = await ctrl.processDocument(5);
    expect(ok, isFalse);
    expect(ctrl.statusMessage, isNull);
    expect(ctrl.activeProgress, isNull);
    expect(ctrl.errorMessage, contains('JOB_TIMEOUT'));
    expect(ctrl.errorMessage, contains('Processing exceeded time budget'));
    ctrl.dispose();
  });

  test('direct FAILED result clears stale progress/status and keeps error after refresh', () async {
    final api = _FakePhase6MApi()
      ..docs = [_doc(5, 'FAILED')]
      ..onProcess = () async => _job(
            5,
            'FAILED',
            errorCode: 'RENDER_TIMEOUT',
            errorMessage: 'PDF page 1 rendering exceeded time limit.',
          );

    final ctrl = DocIntelFieldOverlayController(
      orderId: 115,
      workspaceRevision: 1,
      enabled: true,
      apiService: api,
    );

    await ctrl.processDocument(5);
    expect(ctrl.statusMessage, isNull);
    expect(ctrl.activeProgress, isNull);
    expect(ctrl.errorMessage, contains('RENDER_TIMEOUT'));
    ctrl.dispose();
  });

  test('CANCELLED clears progress and error and displays CANCELLED status', () async {
    final api = _FakePhase6MApi()
      ..docs = [_doc(5, 'CANCELLED')]
      ..onCancel = () async => _job(5, 'CANCELLED');

    final ctrl = DocIntelFieldOverlayController(
      orderId: 115,
      workspaceRevision: 1,
      enabled: true,
      apiService: api,
    );

    await ctrl.cancelDocumentJob(5);
    expect(ctrl.activeProgress, isNull);
    expect(ctrl.errorMessage, isNull);
    expect(ctrl.statusMessage, equals('Doc #5: CANCELLED'));
    ctrl.dispose();
  });

  test('COMPLETED displays 100% only after confirmed completion', () async {
    final api = _FakePhase6MApi()
      ..docs = [_doc(5, 'COMPLETED')]
      ..onProcess = () async => _job(5, 'COMPLETED', totalPages: 5, progressPercent: 100);

    final ctrl = DocIntelFieldOverlayController(
      orderId: 115,
      workspaceRevision: 1,
      enabled: true,
      apiService: api,
    );

    final ok = await ctrl.processDocument(5);
    expect(ok, isTrue);
    expect(ctrl.errorMessage, isNull);
    expect(ctrl.statusMessage, contains('COMPLETED | 100%'));
    ctrl.dispose();
  });

  testWidgets('PROCESSING -> FAILED hides progress bar and shows only red failure message', (tester) async {
    final api = _FakePhase6MApi();
    api.docs = [_doc(5, 'FAILED')];
    api.nextJobStatus = () => _job(
          5,
          'FAILED',
          errorCode: 'JOB_TIMEOUT',
          errorMessage: 'Processing exceeded time budget; partial output discarded.',
        );
    api.onProcess = () async => throw const DocIntelApiException(statusCode: null, message: 'timeout');

    final ctrl = DocIntelFieldOverlayController(
      orderId: 115,
      workspaceRevision: 1,
      enabled: true,
      apiService: api,
    );

    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: DocIntelWorkspaceBarWidget(
            orderId: 115,
            workspaceRevision: 1,
            existingValues: const {},
            controller: ctrl,
            autoLoad: false,
          ),
        ),
      ),
    );

    await ctrl.processDocument(5);
    await tester.pump();

    expect(find.byKey(const Key('doc_intel_progress_bar')), findsNothing);
    expect(find.byKey(const Key('doc_intel_status_msg')), findsNothing);
    expect(find.byKey(const Key('doc_intel_bar_error')), findsOneWidget);
    expect(find.textContaining('JOB_TIMEOUT'), findsOneWidget);
    ctrl.dispose();
  });
}
