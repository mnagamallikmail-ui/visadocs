import 'dart:convert';
import 'dart:typed_data';
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:provaluer_frontend/features/document_workspace/models/doc_intel_models.dart';
import 'package:provaluer_frontend/features/document_workspace/providers/doc_intel_field_overlay_controller.dart';
import 'package:provaluer_frontend/features/document_workspace/services/doc_intel_api_service.dart';
import 'package:provaluer_frontend/features/document_workspace/widgets/doc_intel_workspace_bar_widget.dart';

class _SharedApi extends DocIntelApiService {
  List<DocIntelCandidate> cands;
  int listDocsCalls = 0;
  int listCandsCalls = 0;
  int confirmCalls = 0;
  Uint8List? pageBytes;

  _SharedApi(this.cands);

  @override
  Future<List<DocIntelDocumentSummary>> listDocuments(int orderId) async {
    listDocsCalls++;
    return const [];
  }

  @override
  Future<List<DocIntelCandidate>> listCandidates(int orderId) async {
    listCandsCalls++;
    return cands;
  }

  @override
  Future<Uint8List> fetchPageImageBytes({required int orderId, required int documentId, required int pageNumber}) async =>
      pageBytes!;

  @override
  Future<DocIntelActionResponse> confirmCandidate({
    required int orderId,
    required int candidateId,
    required int expectedCandidateVersion,
    required int expectedWorkspaceRevision,
    required String adoptedEnglishValue,
  }) async {
    confirmCalls++;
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

DocIntelCandidate _c({int id = 1, String key = 'NAME_OF_THE_OWNER', String text = 'Alpha'}) =>
    DocIntelCandidate.fromJson({
      'id': id,
      'orderId': 100,
      'documentId': 10,
      'pageNumber': 1,
      'fieldKey': key,
      'bboxJson': '{"x0":0.1,"y0":0.2,"x1":0.5,"y1":0.3}',
      'originalText': 'Owner: $text',
      'originalLang': 'latin',
      'englishText': text,
      'translationMode': 'VERBATIM',
      'status': 'UNVERIFIED_DRAFT',
      'version': 1,
    });

void main() {
  testWidgets('One shared controller synchronizes DocIntelWorkspaceBarWidget and DocIntelOverlayScope without duplicate API calls',
      (tester) async {
    final pngBytes = base64Decode(
      'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==',
    );
    final api = _SharedApi([_c()])..pageBytes = pngBytes;
    final sharedCtrl = DocIntelFieldOverlayController(
      orderId: 100,
      workspaceRevision: 3,
      enabled: true,
      apiService: api,
    );
    await sharedCtrl.refresh();
    expect(api.listDocsCalls, 1);
    expect(api.listCandsCalls, 1);

    await tester.pumpWidget(MaterialApp(
      home: Scaffold(
        body: DocIntelOverlayScope(
          controller: sharedCtrl,
          child: SingleChildScrollView(
            child: Column(
              children: [
                DocIntelWorkspaceBarWidget(
                  orderId: 100,
                  workspaceRevision: 3,
                  existingValues: const {},
                  controller: sharedCtrl,
                ),
                Builder(
                  builder: (ctx) {
                    final scope = DocIntelOverlayScope.maybeOf(ctx)!;
                    final actionable = scope.actionableCandidatesForField('NAME_OF_THE_OWNER');
                    return ElevatedButton(
                      key: const Key('inline_field_trigger'),
                      onPressed: () => scope.selectField('NAME_OF_THE_OWNER'),
                      child: Text('Inline actionable: ${actionable.length}'),
                    );
                  },
                ),
              ],
            ),
          ),
        ),
      ),
    ));
    await tester.pumpAndSettle();

    // Passing shared controller MUST NOT fire duplicate listDocuments / listCandidates calls
    expect(api.listDocsCalls, 1);
    expect(api.listCandsCalls, 1);
    expect(find.text('Inline actionable: 1'), findsOneWidget);

    // Selecting field in inline subtree opens SourceEvidencePanelWidget inside bar
    await tester.tap(find.byKey(const Key('inline_field_trigger')));
    await tester.pumpAndSettle();
    expect(find.byKey(const Key('doc_intel_source_panel')), findsOneWidget);
    expect(find.byKey(const Key('doc_intel_real_page_image')), findsOneWidget);

    // Confirming via bar tick updates shared controller AND inline subtree simultaneously
    await tester.tap(find.byKey(const Key('doc_intel_tick_1')));
    await tester.pumpAndSettle();
    expect(api.confirmCalls, 1);
    expect(sharedCtrl.workspaceRevision, 4);
    expect(find.text('Inline actionable: 0'), findsOneWidget);
    expect(find.byKey(const Key('doc_intel_tick_1')), findsNothing);

    sharedCtrl.dispose();
  });

  test('Disposed controller safely ignores late notifications', () async {
    final api = _SharedApi([_c()]);
    final ctrl = DocIntelFieldOverlayController(
      orderId: 100,
      workspaceRevision: 1,
      enabled: true,
      apiService: api,
    );
    ctrl.dispose();
    // Must not throw FlutterError / assertion after dispose
    await ctrl.refresh();
  });
}

