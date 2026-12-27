import 'dart:convert';
import 'dart:typed_data';
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:provaluer_frontend/features/document_workspace/models/doc_intel_models.dart';
import 'package:provaluer_frontend/features/document_workspace/services/doc_intel_api_service.dart';
import 'package:provaluer_frontend/features/document_workspace/widgets/doc_intel_workspace_bar_widget.dart';

class _FakeDocIntelApi extends DocIntelApiService {
  List<DocIntelDocumentSummary> docs;
  List<DocIntelCandidate> cands;
  int processCalls = 0;
  int cancelCalls = 0;
  int confirmCalls = 0;
  Map<String, dynamic>? lastConfirm;
  Object? pageError;
  Object? confirmError;
  Uint8List? pageBytes;

  _FakeDocIntelApi({required this.docs, required this.cands});

  @override
  Future<List<DocIntelDocumentSummary>> listDocuments(int orderId) async => docs;

  @override
  Future<List<DocIntelCandidate>> listCandidates(int orderId) async => cands;

  @override
  Future<DocIntelJobStatus> processDocument({required int orderId, required int documentId, String? langHint}) async {
    processCalls++;
    return DocIntelJobStatus(
      jobId: 1,
      orderId: orderId,
      documentId: documentId,
      status: 'COMPLETED',
      attempts: 1,
      maxAttempts: 2,
      pagesPersisted: 1,
      candidatesCreated: cands.length,
    );
  }

  @override
  Future<DocIntelJobStatus> cancelDocumentJob({required int orderId, required int documentId}) async {
    cancelCalls++;
    return DocIntelJobStatus(
      jobId: 2,
      orderId: orderId,
      documentId: documentId,
      status: 'CANCELLED',
      attempts: 1,
      maxAttempts: 2,
    );
  }

  @override
  Future<Uint8List> fetchPageImageBytes({required int orderId, required int documentId, required int pageNumber}) async {
    if (pageError != null) throw pageError!;
    return pageBytes!;
  }

  @override
  Future<DocIntelActionResponse> confirmCandidate({
    required int orderId,
    required int candidateId,
    required int expectedCandidateVersion,
    required int expectedWorkspaceRevision,
    required String adoptedEnglishValue,
  }) async {
    confirmCalls++;
    lastConfirm = {
      'candidateId': candidateId,
      'expectedCandidateVersion': expectedCandidateVersion,
      'expectedWorkspaceRevision': expectedWorkspaceRevision,
      'adoptedEnglishValue': adoptedEnglishValue,
    };
    if (confirmError != null) throw confirmError!;
    final updated = cands.firstWhere((c) => c.id == candidateId);
    cands = cands
        .map((c) => c.id == candidateId
            ? DocIntelCandidate.fromJson({
                'id': c.id,
                'orderId': c.orderId,
                'documentId': c.documentId,
                'pageNumber': c.pageNumber,
                'fieldKey': c.fieldKey,
                'originalText': c.originalText,
                'originalLang': c.originalLang,
                'englishText': adoptedEnglishValue,
                'translationMode': c.translationMode,
                'status': 'VERIFIED',
                'version': c.version + 1,
              })
            : c)
        .toList();
    return DocIntelActionResponse(
      candidate: DocIntelCandidate.fromJson({
        'id': updated.id,
        'orderId': updated.orderId,
        'documentId': updated.documentId,
        'pageNumber': updated.pageNumber,
        'fieldKey': updated.fieldKey,
        'originalText': updated.originalText,
        'originalLang': updated.originalLang,
        'englishText': adoptedEnglishValue,
        'translationMode': updated.translationMode,
        'status': 'VERIFIED',
        'version': updated.version + 1,
      }),
      workspaceRevision: expectedWorkspaceRevision + 1,
      idempotentReplay: false,
    );
  }
}

DocIntelCandidate _cand({int id = 1, String key = 'NAME_OF_THE_OWNER', String status = 'UNVERIFIED_DRAFT'}) =>
    DocIntelCandidate.fromJson({
      'id': id,
      'orderId': 100,
      'documentId': 10,
      'pageNumber': 1,
      'fieldKey': key,
      'bboxJson': '{"x0":0.1,"y0":0.2,"x1":0.5,"y1":0.3}',
      'originalText': 'Owner Name: Alpha',
      'originalLang': 'latin',
      'englishText': 'Alpha',
      'translationMode': 'VERBATIM',
      'status': status,
      'version': 3,
    });

void main() {
  testWidgets('Workspace bar never auto-processes DORMANT docs, never mutates existingValues, and confirms via tick',
      (tester) async {
    final existingValues = <String, dynamic>{'EXISTING_KEY': 'KeepMe'};
    final fake = _FakeDocIntelApi(
      docs: const [
        DocIntelDocumentSummary(
          id: 10,
          orderId: 100,
          filename: 'deed.pdf',
          mimeType: 'application/pdf',
          fileExt: 'pdf',
          sizeBytes: 1024,
          status: 'STORED',
          jobStatus: 'DORMANT',
        ),
        DocIntelDocumentSummary(
          id: 11,
          orderId: 100,
          filename: 'scan.pdf',
          mimeType: 'application/pdf',
          fileExt: 'pdf',
          sizeBytes: 2048,
          status: 'STORED',
          jobStatus: 'PROCESSING',
        ),
      ],
      cands: [_cand()],
    );

    await tester.pumpWidget(MaterialApp(
      home: Scaffold(
        body: DocIntelWorkspaceBarWidget(
          orderId: 100,
          workspaceRevision: 5,
          existingValues: existingValues,
          apiService: fake,
        ),
      ),
    ));
    await tester.pumpAndSettle();

    // Never auto-processes DORMANT docs; existingValues strictly untouched
    expect(fake.processCalls, 0);
    expect(existingValues.length, 1);
    expect(existingValues['EXISTING_KEY'], 'KeepMe');

    // Explicit Process and Cancel controls invoke backend via compact action menu
    await tester.tap(find.byKey(const Key('doc_intel_menu_10')));
    await tester.pumpAndSettle();
    await tester.tap(find.byKey(const Key('doc_intel_process_10')));
    await tester.pumpAndSettle();
    expect(fake.processCalls, 1);

    await tester.tap(find.byKey(const Key('doc_intel_menu_11')));
    await tester.pumpAndSettle();
    await tester.tap(find.byKey(const Key('doc_intel_cancel_11')));
    await tester.pumpAndSettle();
    expect(fake.cancelCalls, 1);

    // Tick confirms with exact version/revision and removes badge after refresh
    await tester.tap(find.byKey(const Key('doc_intel_tick_1')));
    await tester.pumpAndSettle();
    expect(fake.confirmCalls, 1);
    expect(fake.lastConfirm, {
      'candidateId': 1,
      'expectedCandidateVersion': 3,
      'expectedWorkspaceRevision': 5,
      'adoptedEnglishValue': 'Alpha',
    });
    expect(find.byKey(const Key('doc_intel_tick_1')), findsNothing);
  });

  testWidgets('Read-only mode hides Upload, Process, Cancel, and Tick controls', (tester) async {
    final fake = _FakeDocIntelApi(
      docs: const [
        DocIntelDocumentSummary(
          id: 10,
          orderId: 100,
          filename: 'deed.pdf',
          mimeType: 'application/pdf',
          fileExt: 'pdf',
          sizeBytes: 1024,
          status: 'STORED',
          jobStatus: 'DORMANT',
        ),
      ],
      cands: [_cand()],
    );

    await tester.pumpWidget(MaterialApp(
      home: Scaffold(
        body: DocIntelWorkspaceBarWidget(
          orderId: 100,
          workspaceRevision: 5,
          existingValues: const {},
          isReadOnly: true,
          apiService: fake,
        ),
      ),
    ));
    await tester.pumpAndSettle();

    expect(find.byKey(const Key('doc_intel_upload_btn')), findsNothing);
    expect(find.byKey(const Key('doc_intel_process_10')), findsNothing);
    expect(find.byKey(const Key('doc_intel_tick_1')), findsNothing);
    expect(find.text('UNVERIFIED DRAFT'), findsOneWidget);
  });

  testWidgets('Evidence panel shows DOC/DOCX 422 truthful fallback and preserves error on 409 confirm', (tester) async {
    final fake = _FakeDocIntelApi(
      docs: const [],
      cands: [_cand()],
    )
      ..pageError = const DocIntelApiException(statusCode: 422, message: 'DOCX unsupported')
      ..confirmError = const DocIntelApiException(statusCode: 409, message: 'Stale workspace revision');

    await tester.pumpWidget(MaterialApp(
      home: Scaffold(
        body: SingleChildScrollView(
          child: DocIntelWorkspaceBarWidget(
            orderId: 100,
            workspaceRevision: 5,
            existingValues: const {},
            apiService: fake,
          ),
        ),
      ),
    ));
    await tester.pumpAndSettle();

    // Open source evidence panel -> 422 fallback with zero fabricated highlight
    await tester.tap(find.text('UNVERIFIED DRAFT'));
    await tester.pumpAndSettle();
    expect(find.byKey(const Key('doc_intel_source_panel')), findsOneWidget);
    expect(find.byKey(const Key('doc_intel_bbox_fallback')), findsOneWidget);
    expect(find.textContaining('DOC/DOCX page preview unavailable'), findsOneWidget);
    expect(find.byKey(const Key('doc_intel_real_bbox_overlay')), findsNothing);

    // Trigger 409 confirm failure -> error displayed and tick stays visible
    await tester.tap(find.byKey(const Key('doc_intel_tick_1')));
    await tester.pumpAndSettle();
    expect(find.textContaining('Stale workspace revision'), findsWidgets);
    expect(find.byKey(const Key('doc_intel_tick_1')), findsOneWidget);
  });

  testWidgets('Evidence panel renders real PNG bytes when backend returns image/png', (tester) async {
    final pngBytes = base64Decode(
      'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==',
    );
    final fake = _FakeDocIntelApi(docs: const [], cands: [_cand()])..pageBytes = pngBytes;

    await tester.pumpWidget(MaterialApp(
      home: Scaffold(
        body: SingleChildScrollView(
          child: DocIntelWorkspaceBarWidget(
            orderId: 100,
            workspaceRevision: 5,
            existingValues: const {},
            apiService: fake,
          ),
        ),
      ),
    ));
    await tester.pumpAndSettle();

    await tester.tap(find.text('UNVERIFIED DRAFT'));
    await tester.pumpAndSettle();
    expect(find.byKey(const Key('doc_intel_real_page_image')), findsOneWidget);
  });
}

