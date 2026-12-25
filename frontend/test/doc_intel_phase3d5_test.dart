import 'dart:convert';
import 'dart:typed_data';
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:provaluer_frontend/features/document_workspace/models/doc_intel_models.dart';
import 'package:provaluer_frontend/features/document_workspace/providers/doc_intel_field_overlay_controller.dart';
import 'package:provaluer_frontend/features/document_workspace/services/doc_intel_api_service.dart';
import 'package:provaluer_frontend/features/document_workspace/widgets/doc_intel_draft_overlay_badge.dart';
import 'package:provaluer_frontend/features/document_workspace/widgets/source_evidence_panel_widget.dart';

class _FakeControllerApi extends DocIntelApiService {
  List<DocIntelCandidate> cands;
  int listCalls = 0;
  int pageCalls = 0;
  int confirmCalls = 0;
  Map<String, dynamic>? lastConfirm;
  Object? pageError;
  Object? confirmError;
  Uint8List? pageBytes;

  _FakeControllerApi(this.cands);

  @override
  Future<List<DocIntelDocumentSummary>> listDocuments(int orderId) async => const [];

  @override
  Future<List<DocIntelCandidate>> listCandidates(int orderId) async {
    listCalls++;
    return cands;
  }

  @override
  Future<Uint8List> fetchPageImageBytes({required int orderId, required int documentId, required int pageNumber}) async {
    pageCalls++;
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
      candidate: cands.firstWhere((c) => c.id == candidateId),
      workspaceRevision: expectedWorkspaceRevision + 1,
      idempotentReplay: false,
    );
  }
}

DocIntelCandidate _mkCand({
  int id = 1,
  int docId = 10,
  String key = 'NAME_OF_THE_OWNER',
  String english = 'Alpha Corp',
  String status = 'UNVERIFIED_DRAFT',
  int version = 2,
}) {
  return DocIntelCandidate.fromJson({
    'id': id,
    'orderId': 100,
    'documentId': docId,
    'pageNumber': 1,
    'fieldKey': key,
    'bboxJson': '{"x0":0.1,"y0":0.2,"x1":0.5,"y1":0.3}',
    'originalText': 'Owner: $english',
    'originalLang': 'latin',
    'englishText': english,
    'translationMode': 'VERBATIM',
    'status': status,
    'version': version,
  });
}

void main() {
  test('Disabled controller is a strict no-op with zero API calls', () async {
    final api = _FakeControllerApi([_mkCand()]);
    final ctrl = DocIntelFieldOverlayController(
      orderId: 100,
      workspaceRevision: 4,
      enabled: false,
      apiService: api,
    );
    await ctrl.refresh();
    await ctrl.selectField('NAME_OF_THE_OWNER');
    final ok = await ctrl.confirmCandidate(_mkCand(), 'Alpha');
    expect(ok, isFalse);
    expect(api.listCalls, 0);
    expect(api.pageCalls, 0);
    expect(api.confirmCalls, 0);
    expect(ctrl.candidatesForField('NAME_OF_THE_OWNER'), isEmpty);
  });

  test('Exact canonical field matching rejects fuzzy keys and preserves conflicts', () async {
    final api = _FakeControllerApi([
      _mkCand(id: 1, docId: 10, key: 'NAME_OF_THE_OWNER', english: 'Alpha'),
      _mkCand(id: 2, docId: 11, key: 'NAME_OF_THE_OWNER', english: 'Beta'),
    ]);
    final ctrl = DocIntelFieldOverlayController(
      orderId: 100,
      workspaceRevision: 4,
      enabled: true,
      apiService: api,
    );
    await ctrl.refresh();

    expect(ctrl.actionableCandidatesForField('name_of_the_owner').length, 2);
    expect(ctrl.actionableCandidatesForField('NAME_OF_OWNER'), isEmpty); // no fuzzy match
    expect(ctrl.actionableCandidatesForField('OWNER_NAME'), isEmpty); // no fuzzy match
  });

  test('Confirm updates revision, clears actionable badge, and preserves error on 409', () async {
    final api = _FakeControllerApi([_mkCand(id: 5, version: 3)]);
    final ctrl = DocIntelFieldOverlayController(
      orderId: 100,
      workspaceRevision: 7,
      enabled: true,
      apiService: api,
    );
    await ctrl.refresh();

    // 409 failure leaves candidate actionable and records error
    api.confirmError = const DocIntelApiException(statusCode: 409, message: 'Stale workspace revision');
    final failed = await ctrl.confirmCandidate(ctrl.candidates.first, 'Corrected Name');
    expect(failed, isFalse);
    expect(ctrl.errorMessage, contains('Stale workspace revision'));
    expect(ctrl.actionableCandidatesForField('NAME_OF_THE_OWNER').length, 1);
    expect(ctrl.workspaceRevision, 7);

    // Success advances revision and removes actionable overlay
    api.confirmError = null;
    final succeeded = await ctrl.confirmCandidate(ctrl.candidates.first, 'Corrected Name');
    expect(succeeded, isTrue);
    expect(ctrl.workspaceRevision, 8);
    expect(ctrl.actionableCandidatesForField('NAME_OF_THE_OWNER'), isEmpty);
    expect(api.lastConfirm, {
      'candidateId': 5,
      'expectedCandidateVersion': 3,
      'expectedWorkspaceRevision': 7,
      'adoptedEnglishValue': 'Corrected Name',
    });
  });

  testWidgets('DocIntelOverlayScope displays conflict badge beside field and opens real PNG or 422 fallback',
      (tester) async {
    final pngBytes = base64Decode(
      'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==',
    );
    final api = _FakeControllerApi([
      _mkCand(id: 1, docId: 10, english: 'Alpha'),
      _mkCand(id: 2, docId: 11, english: 'Beta'),
    ])
      ..pageBytes = pngBytes;

    final ctrl = DocIntelFieldOverlayController(
      orderId: 100,
      workspaceRevision: 2,
      enabled: true,
      apiService: api,
    );
    await ctrl.refresh();

    await tester.pumpWidget(MaterialApp(
      home: Scaffold(
        body: DocIntelOverlayScope(
          controller: ctrl,
          child: Builder(
            builder: (context) {
              final scope = DocIntelOverlayScope.maybeOf(context)!;
              final cands = scope.actionableCandidatesForField('NAME_OF_THE_OWNER');
              return SingleChildScrollView(
                child: Column(
                  children: [
                    if (cands.isNotEmpty)
                      DocIntelDraftOverlayBadge(
                        candidate: cands.first,
                        competingCount: cands.length,
                        hasExistingValue: true,
                        onInspect: () => scope.selectField('NAME_OF_THE_OWNER'),
                      ),
                    if (scope.selectedFieldKey != null)
                      SourceEvidencePanelWidget(
                        fieldKey: scope.selectedFieldKey!,
                        candidates: scope.candidatesForField(scope.selectedFieldKey!),
                        pageImageBytes: scope.pageImageBytes,
                        isLoadingPageImage: scope.isLoadingPageImage,
                        pageImageError: scope.pageImageError,
                      ),
                  ],
                ),
              );
            },
          ),
        ),
      ),
    ));

    expect(find.text('CONFLICT (2)'), findsOneWidget);
    await tester.tap(find.text('CONFLICT (2)'));
    await tester.pumpAndSettle();
    expect(find.byKey(const Key('doc_intel_source_panel')), findsOneWidget);
    expect(find.byKey(const Key('doc_intel_real_page_image')), findsOneWidget);

    // Simulate 422 DOC/DOCX fallback
    api.pageError = const DocIntelApiException(statusCode: 422, message: 'DOCX unsupported');
    await ctrl.selectField('NAME_OF_THE_OWNER');
    await tester.pumpAndSettle();
    expect(find.byKey(const Key('doc_intel_bbox_fallback')), findsOneWidget);
    expect(find.textContaining('DOC/DOCX page preview unavailable'), findsOneWidget);
  });
}

