import 'package:flutter_test/flutter_test.dart';
import 'package:provaluer_frontend/features/document_workspace/models/doc_intel_models.dart';
import 'package:provaluer_frontend/features/document_workspace/providers/doc_intel_field_overlay_controller.dart';
import 'package:provaluer_frontend/features/document_workspace/services/doc_intel_api_service.dart';

class _FakeAsyncApi extends DocIntelApiService {
  List<DocIntelDocumentSummary> docs = const [];
  int processCalls = 0;
  int pollCalls = 0;
  Future<DocIntelJobStatus> Function()? onProcess;
  DocIntelJobStatus Function()? onPoll;

  @override
  Future<List<DocIntelDocumentSummary>> listDocuments(int orderId) async => docs;

  @override
  Future<List<DocIntelCandidate>> listCandidates(int orderId) async => const [];

  @override
  Future<DocIntelJobStatus> processDocument({required int orderId, required int documentId, String? langHint}) {
    processCalls++;
    return onProcess!();
  }

  @override
  Future<DocIntelJobStatus> getJobStatus({required int orderId, required int documentId}) async {
    pollCalls++;
    return onPoll!();
  }
}

DocIntelDocumentSummary _doc(int id, String jobStatus) => DocIntelDocumentSummary(
      id: id,
      orderId: 115,
      filename: 'deed_$id.pdf',
      mimeType: 'application/pdf',
      fileExt: 'pdf',
      sizeBytes: 2048,
      pageCount: 5,
      encrypted: true,
      status: 'STORED',
      jobStatus: jobStatus,
    );

void main() {
  test('HTTP 202 PROCESSING response keeps polling active and tracks busyDocId', () async {
    final api = _FakeAsyncApi();
    api.docs = [_doc(5, 'PROCESSING')];
    api.onProcess = () async => const DocIntelJobStatus(
          jobId: 5,
          orderId: 115,
          documentId: 5,
          status: 'PROCESSING',
          attempts: 1,
          maxAttempts: 2,
          stage: 'VALIDATING',
          progressPercent: 5,
        );
    api.onPoll = () => const DocIntelJobStatus(
          jobId: 5,
          orderId: 115,
          documentId: 5,
          status: 'PROCESSING',
          attempts: 1,
          maxAttempts: 2,
          stage: 'OCR_PAGE',
          currentPage: 2,
          totalPages: 5,
          progressPercent: 36,
        );

    final ctrl = DocIntelFieldOverlayController(
      orderId: 115,
      workspaceRevision: 1,
      enabled: true,
      apiService: api,
    );

    final dispatched = await ctrl.processDocument(5);
    expect(dispatched, isTrue);
    expect(api.processCalls, equals(1));
    expect(ctrl.busyDocId, equals(5));
    expect(ctrl.activeProgress?.isActive, isTrue);
    expect(ctrl.statusMessage, contains('PROCESSING'));
    expect(ctrl.errorMessage, isNull);
    ctrl.dispose();
  });

  test('refresh() resumes live polling automatically for active PROCESSING document', () async {
    final api = _FakeAsyncApi();
    api.docs = [_doc(9, 'PROCESSING')];
    api.onPoll = () => const DocIntelJobStatus(
          jobId: 9,
          orderId: 115,
          documentId: 9,
          status: 'PROCESSING',
          attempts: 1,
          maxAttempts: 2,
        );

    final ctrl = DocIntelFieldOverlayController(
      orderId: 115,
      workspaceRevision: 1,
      enabled: true,
      apiService: api,
    );

    await ctrl.refresh();
    expect(ctrl.pollingDocId, equals(9));
    ctrl.dispose();
  });
}

