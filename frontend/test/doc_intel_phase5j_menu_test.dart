import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:provaluer_frontend/features/document_workspace/models/doc_intel_models.dart';
import 'package:provaluer_frontend/features/document_workspace/providers/doc_intel_field_overlay_controller.dart';
import 'package:provaluer_frontend/features/document_workspace/services/doc_intel_api_service.dart';
import 'package:provaluer_frontend/features/document_workspace/widgets/doc_intel_workspace_bar_widget.dart';

class _FakeDocIntelApi extends DocIntelApiService {
  List<DocIntelDocumentSummary> docs;
  bool retryCalled = false;
  bool deleteCalled = false;

  _FakeDocIntelApi(this.docs);

  @override
  Future<List<DocIntelDocumentSummary>> listDocuments(int orderId) async => docs;

  @override
  Future<List<DocIntelCandidate>> listCandidates(int orderId) async => const [];

  @override
  Future<DocIntelJobStatus> getJobStatus({required int orderId, required int documentId}) async =>
      const DocIntelJobStatus(
        jobId: 1,
        orderId: 110,
        documentId: 1,
        status: 'FAILED',
        attempts: 2,
        maxAttempts: 2,
        pagesPersisted: 0,
        candidatesCreated: 0,
        errorCode: 'WORKER_HTTP_400',
        errorMessage: 'OCR worker rejected document (HTTP 400)',
      );

  @override
  Future<DocIntelJobStatus> retryDocument({required int orderId, required int documentId, String? langHint}) async {
    retryCalled = true;
    return const DocIntelJobStatus(
      jobId: 1,
      orderId: 110,
      documentId: 1,
      status: 'COMPLETED',
      attempts: 1,
      maxAttempts: 2,
      pagesPersisted: 1,
      candidatesCreated: 0,
    );
  }

  @override
  Future<void> deleteDocument({required int orderId, required int documentId}) async {
    deleteCalled = true;
    docs = docs.where((d) => d.id != documentId).toList();
  }
}

void main() {
  DocIntelDocumentSummary makeDoc(int id, String name, String status) => DocIntelDocumentSummary(
        id: id,
        orderId: 110,
        filename: name,
        mimeType: 'application/pdf',
        fileExt: 'pdf',
        sizeBytes: 1024,
        status: status,
        jobStatus: status,
      );

  testWidgets('FAILED document menu shows Retry Processing, Details, and Delete with exact copy', (tester) async {
    final api = _FakeDocIntelApi([makeDoc(1, 'failed.pdf', 'FAILED')]);
    final ctrl = DocIntelFieldOverlayController(orderId: 110, workspaceRevision: 1, enabled: true, apiService: api);
    await ctrl.refresh();

    await tester.pumpWidget(MaterialApp(
      home: Scaffold(
        body: DocIntelWorkspaceBarWidget(
          orderId: 110,
          workspaceRevision: 1,
          existingValues: const {},
          controller: ctrl,
          autoLoad: false,
        ),
      ),
    ));

    await tester.tap(find.byKey(const Key('doc_intel_menu_1')));
    await tester.pumpAndSettle();

    expect(find.text('Process'), findsNothing);
    expect(find.text('Retry Processing'), findsOneWidget);
    expect(find.text('View Status / Error Details'), findsOneWidget);
    expect(find.text('Delete Document'), findsOneWidget);

    // Open Error Details dialog
    await tester.tap(find.text('View Status / Error Details'));
    await tester.pumpAndSettle();
    expect(find.text('Error Code: WORKER_HTTP_400'), findsOneWidget);
    expect(find.text('Reason: OCR worker rejected document (HTTP 400)'), findsOneWidget);
    await tester.tap(find.text('Close'));
    await tester.pumpAndSettle();

    // Open Delete Document confirmation dialog and verify exact copy
    await tester.tap(find.byKey(const Key('doc_intel_menu_1')));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Delete Document'));
    await tester.pumpAndSettle();
    expect(
      find.textContaining('Deleting this uploaded document removes its source evidence and unverified suggestions. '
          'Previously confirmed report values and audit history will remain.'),
      findsOneWidget,
    );
    await tester.tap(find.byKey(const Key('doc_intel_confirm_delete_1')));
    await tester.pumpAndSettle();
    expect(api.deleteCalled, isTrue);
  });

  testWidgets('PROCESSING document menu hides Delete Document and shows Cancel + Details only', (tester) async {
    final api = _FakeDocIntelApi([makeDoc(2, 'active.pdf', 'PROCESSING')]);
    final ctrl = DocIntelFieldOverlayController(orderId: 110, workspaceRevision: 1, enabled: true, apiService: api);
    await ctrl.refresh();

    await tester.pumpWidget(MaterialApp(
      home: Scaffold(
        body: DocIntelWorkspaceBarWidget(
          orderId: 110,
          workspaceRevision: 1,
          existingValues: const {},
          controller: ctrl,
          autoLoad: false,
        ),
      ),
    ));

    await tester.tap(find.byKey(const Key('doc_intel_menu_2')));
    await tester.pumpAndSettle();

    expect(find.text('Cancel'), findsOneWidget);
    expect(find.text('View Status / Error Details'), findsOneWidget);
    expect(find.text('Delete Document'), findsNothing);
    expect(find.text('Retry Processing'), findsNothing);
    expect(find.text('Process'), findsNothing);
    ctrl.dispose();
  });
}

