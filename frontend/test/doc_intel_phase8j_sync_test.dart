import 'dart:async';
import 'dart:typed_data';
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:provaluer_frontend/features/document_workspace/models/doc_intel_models.dart';
import 'package:provaluer_frontend/features/document_workspace/providers/doc_intel_field_overlay_controller.dart';
import 'package:provaluer_frontend/features/document_workspace/services/doc_intel_api_service.dart';
import 'package:provaluer_frontend/features/document_workspace/widgets/doc_intel_draft_overlay_badge.dart';
import 'package:provaluer_frontend/features/document_workspace/widgets/source_evidence_panel_widget.dart';

class _FakePhase8JApi extends DocIntelApiService {
  final Map<String, Completer<Uint8List>> pendingImageLoads = {};
  final List<String> imageRequests = [];
  int confirmCalls = 0;
  int nextRevision = 2;
  DocIntelApiException? confirmError;
  List<DocIntelCandidate> candidatesToReturn = const [];

  @override
  Future<List<DocIntelDocumentSummary>> listDocuments(int orderId) async => const [];

  @override
  Future<List<DocIntelCandidate>> listCandidates(int orderId) async => candidatesToReturn;

  @override
  Future<Uint8List> fetchPageImageBytes({
    required int orderId,
    required int documentId,
    required int pageNumber,
  }) {
    final key = '$documentId:$pageNumber';
    imageRequests.add(key);
    final c = Completer<Uint8List>();
    pendingImageLoads[key] = c;
    return c.future;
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
    if (confirmError != null) throw confirmError!;
    return DocIntelActionResponse(
      candidate: DocIntelCandidate(
        id: candidateId,
        orderId: orderId,
        documentId: 7,
        pageNumber: 1,
        fieldKey: 'NAME_OF_THE_OWNER',
        originalText: 'Purchaser: Ananya Sharma',
        originalLang: 'latin',
        englishText: adoptedEnglishValue,
        translationMode: 'VERBATIM',
        status: 'VERIFIED',
        version: expectedCandidateVersion + 1,
      ),
      workspaceRevision: nextRevision,
      idempotentReplay: false,
    );
  }
}

DocIntelCandidate _cand({
  required int id,
  required int docId,
  int page = 1,
  String fieldKey = 'NAME_OF_THE_OWNER',
  String originalText = 'Purchaser: Ananya Sharma',
  String englishText = 'Ananya Sharma',
  String translationMode = 'VERBATIM',
  List<String> flags = const [],
  String status = 'UNVERIFIED_DRAFT',
}) {
  return DocIntelCandidate(
    id: id,
    orderId: 9058,
    documentId: docId,
    pageNumber: page,
    fieldKey: fieldKey,
    originalText: originalText,
    originalLang: translationMode == 'UNTRANSLATED_FLAGGED' ? 'telugu' : 'latin',
    englishText: englishText,
    translationMode: translationMode,
    reviewFlags: flags,
    status: status,
    version: 0,
  );
}

void main() {
  test('confirmCandidate invokes onConfirmedServerSync with authoritative server revision', () async {
    final api = _FakePhase8JApi()..nextRevision = 5;
    final synced = <String>[];
    final ctrl = DocIntelFieldOverlayController(
      orderId: 9058,
      workspaceRevision: 4,
      enabled: true,
      apiService: api,
      onConfirmedServerSync: (k, v, rev) => synced.add('$k=$v@$rev'),
    );
    addTearDown(ctrl.dispose);

    final ok = await ctrl.confirmCandidate(_cand(id: 1, docId: 7), 'Ananya Sharma');
    expect(ok, isTrue);
    expect(api.confirmCalls, 1);
    expect(ctrl.workspaceRevision, 5);
    expect(synced, ['NAME_OF_THE_OWNER=Ananya Sharma@5']);
  });

  test('confirmCandidate surfaces 409 conflict without syncing stale value', () async {
    final api = _FakePhase8JApi()
      ..confirmError = const DocIntelApiException(statusCode: 409, message: 'Stale workspace revision');
    final synced = <String>[];
    final ctrl = DocIntelFieldOverlayController(
      orderId: 9058,
      workspaceRevision: 4,
      enabled: true,
      apiService: api,
      onConfirmedServerSync: (k, v, rev) => synced.add('$k=$v@$rev'),
    );
    addTearDown(ctrl.dispose);

    final ok = await ctrl.confirmCandidate(_cand(id: 1, docId: 7), 'Ananya Sharma');
    expect(ok, isFalse);
    expect(ctrl.workspaceRevision, 4);
    expect(synced, isEmpty);
    expect(ctrl.errorMessage, contains('Stale workspace revision'));
  });

  test('confirmCandidate blocks blank English value for untranslated Telugu candidate without API call', () async {
    final api = _FakePhase8JApi();
    final ctrl = DocIntelFieldOverlayController(
      orderId: 9058,
      workspaceRevision: 1,
      enabled: true,
      apiService: api,
    );
    addTearDown(ctrl.dispose);

    final te = _cand(
      id: 2,
      docId: 8,
      fieldKey: 'NORTH_1',
      originalText: 'ఉత్తరం: 30 అడుగుల రోడ్డు',
      englishText: '',
      translationMode: 'UNTRANSLATED_FLAGGED',
      flags: ['MANUAL_ENGLISH_REVIEW_REQUIRED'],
    );
    final ok = await ctrl.confirmCandidate(te, '   ');
    expect(ok, isFalse);
    expect(api.confirmCalls, 0);
    expect(ctrl.errorMessage, contains('Untranslated regional text'));
  });

  test('selectCandidate switches page image and drops stale async image responses', () async {
    final api = _FakePhase8JApi();
    final ctrl = DocIntelFieldOverlayController(
      orderId: 9058,
      workspaceRevision: 1,
      enabled: true,
      apiService: api,
    );
    addTearDown(ctrl.dispose);

    final c1 = _cand(id: 10, docId: 7, page: 1);
    final c2 = _cand(id: 11, docId: 8, page: 2);

    final f1 = ctrl.selectCandidate(c1);
    expect(api.imageRequests, ['7:1']);

    final f2 = ctrl.selectCandidate(c2);
    expect(api.imageRequests, ['7:1', '8:2']);
    expect(ctrl.selectedCandidateId, 11);

    final bytesDoc8 = Uint8List.fromList([8, 8, 8]);
    final bytesDoc7Stale = Uint8List.fromList([7, 7, 7]);

    api.pendingImageLoads['8:2']!.complete(bytesDoc8);
    await f2;
    expect(ctrl.pageImageBytes, bytesDoc8);

    // Late response from Doc #7 must NOT overwrite Doc #8!
    api.pendingImageLoads['7:1']!.complete(bytesDoc7Stale);
    await f1;
    expect(ctrl.pageImageBytes, bytesDoc8);
    expect(ctrl.selectedCandidateId, 11);
  });

  testWidgets('DocIntelDraftOverlayBadge hides quick-confirm tick for UNTRANSLATED candidate', (tester) async {
    var inspected = false;
    var ticked = false;
    final te = _cand(
      id: 99,
      docId: 8,
      fieldKey: 'EAST_1',
      originalText: 'తూర్పు: ఖాళీ స్థలం',
      englishText: '',
      translationMode: 'UNTRANSLATED_FLAGGED',
      flags: ['MANUAL_ENGLISH_REVIEW_REQUIRED'],
    );
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: DocIntelDraftOverlayBadge(
            candidate: te,
            onInspect: () => inspected = true,
            onConfirmTick: () => ticked = true,
          ),
        ),
      ),
    );
    expect(find.byKey(const Key('doc_intel_tick_99')), findsNothing);
    expect(find.text('UNTRANSLATED'), findsOneWidget);
    await tester.tap(find.text('UNVERIFIED DRAFT'));
    expect(inspected, isTrue);
    expect(ticked, isFalse);
  });

  testWidgets('SourceEvidencePanelWidget fires onSelectCandidate when switching conflict chips', (tester) async {
    DocIntelCandidate? selected;
    final c1 = _cand(id: 21, docId: 7, page: 1, englishText: 'Ananya Sharma');
    final c2 = _cand(id: 22, docId: 8, page: 2, englishText: 'Kiran Reddy');
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: SourceEvidencePanelWidget(
            fieldKey: 'NAME_OF_THE_OWNER',
            candidates: [c1, c2],
            onSelectCandidate: (c) => selected = c,
          ),
        ),
      ),
    );
    await tester.tap(find.byKey(const Key('doc_intel_source_chip_22')));
    await tester.pump();
    expect(selected?.id, 22);
    expect(selected?.documentId, 8);
    expect(selected?.pageNumber, 2);
  });
}

