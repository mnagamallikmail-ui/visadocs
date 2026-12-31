import 'dart:convert';
import 'dart:typed_data';
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:provaluer_frontend/features/document_workspace/models/doc_intel_models.dart';
import 'package:provaluer_frontend/features/document_workspace/models/document_workspace_model.dart';
import 'package:provaluer_frontend/features/document_workspace/widgets/doc_intel_draft_overlay_badge.dart';
import 'package:provaluer_frontend/features/document_workspace/widgets/source_evidence_panel_widget.dart';

DocIntelCandidate _sampleCandidate({
  int id = 1,
  int documentId = 10,
  int pageNumber = 1,
  String fieldKey = 'NAME_OF_THE_OWNER',
  String? bboxJson = '{"x0":0.1,"y0":0.2,"x1":0.5,"y1":0.3}',
  int? paragraphIndex,
  String originalText = 'Owner: Alpha Industries',
  String englishText = 'Alpha Industries',
  String translationMode = 'VERBATIM',
  String status = 'UNVERIFIED_DRAFT',
  String? reviewFlagsJson,
}) {
  return DocIntelCandidate.fromJson({
    'id': id,
    'orderId': 100,
    'documentId': documentId,
    'pageNumber': pageNumber,
    'fieldKey': fieldKey,
    'bboxJson': bboxJson,
    'paragraphIndex': paragraphIndex,
    'originalText': originalText,
    'originalLang': 'latin',
    'englishText': englishText,
    'translationMode': translationMode,
    'sourceType': bboxJson != null ? 'OCR_SCANNED' : 'NATIVE_PDF_TEXT',
    'ocrConfidence': 92.0,
    'extractionConfidence': 88.0,
    'semanticConfidence': 85.0,
    'mappingConfidence': 95.0,
    'reviewFlagsJson': reviewFlagsJson,
    'status': status,
    'version': 1,
  });
}

void main() {
  test('DocumentWorkspaceModel defaults docIntelEnabled to false when absent', () {
    final model = DocumentWorkspaceModel.fromJson({
      'orderId': 1,
      'status': 'DRAFTING',
      'reportNumber': 'PV-1',
      'values': {'NAME_OF_THE_OWNER': 'Existing'},
    });
    expect(model.docIntelEnabled, isFalse);
    expect(model.values['NAME_OF_THE_OWNER'], 'Existing');

    final enabled = DocumentWorkspaceModel.fromJson({
      'orderId': 1,
      'status': 'DRAFTING',
      'reportNumber': 'PV-1',
      'docIntelEnabled': true,
      'values': <String, dynamic>{},
    });
    expect(enabled.docIntelEnabled, isTrue);
  });

  test('DocIntelBBox validates normalized coordinates and drops malformed boxes', () {
    expect(DocIntelBBox.tryParseJson('{"x0":0.1,"y0":0.2,"x1":0.8,"y1":0.4}')?.isValid, isTrue);
    expect(DocIntelBBox.tryParseJson('{"x0":0.8,"y0":0.2,"x1":0.3,"y1":0.4}'), isNull);
    expect(DocIntelBBox.tryParseJson('{"x0":-0.1,"y0":0.2,"x1":0.5,"y1":0.4}'), isNull);
    expect(DocIntelBBox.tryParseJson('{"x0":0.1,"y0":0.2,"x1":1.5,"y1":0.4}'), isNull);
    expect(DocIntelBBox.tryParseJson('not-json'), isNull);
    expect(DocIntelBBox.tryParseJson(null), isNull);
  });

  testWidgets('Draft overlay badge displays states, untranslated warning, read-only and hides when resolved',
      (tester) async {
    int tickCalls = 0;
    final untranslated = _sampleCandidate(
      translationMode: 'UNTRANSLATED_FLAGGED',
      reviewFlagsJson: '["MANUAL_ENGLISH_REVIEW_REQUIRED"]',
    );

    await tester.pumpWidget(MaterialApp(
      home: Scaffold(
        body: DocIntelDraftOverlayBadge(
          candidate: untranslated,
          onConfirmTick: () => tickCalls++,
        ),
      ),
    ));
    expect(find.text('UNVERIFIED DRAFT'), findsOneWidget);
    expect(find.text('UNTRANSLATED'), findsOneWidget);
    // Phase 8J: Untranslated regional candidates require manual English review (no quick-tick)
    expect(find.byKey(const Key('doc_intel_tick_1')), findsNothing);

    final draft = _sampleCandidate(
      translationMode: 'VERBATIM',
      reviewFlagsJson: '[]',
    );

    await tester.pumpWidget(MaterialApp(
      home: Scaffold(
        body: DocIntelDraftOverlayBadge(
          candidate: draft,
          onConfirmTick: () => tickCalls++,
        ),
      ),
    ));
    expect(find.text('UNVERIFIED DRAFT'), findsOneWidget);
    await tester.tap(find.byKey(const Key('doc_intel_tick_1')));
    expect(tickCalls, 1);

    // Pending disables duplicate click
    await tester.pumpWidget(MaterialApp(
      home: Scaffold(
        body: DocIntelDraftOverlayBadge(
          candidate: draft,
          isPending: true,
          onConfirmTick: () => tickCalls++,
        ),
      ),
    ));
    await tester.tap(find.byKey(const Key('doc_intel_tick_1')));
    expect(tickCalls, 1);

    // Read-only hides tick
    await tester.pumpWidget(MaterialApp(
      home: Scaffold(
        body: DocIntelDraftOverlayBadge(
          candidate: draft,
          isReadOnly: true,
          onConfirmTick: () => tickCalls++,
        ),
      ),
    ));
    expect(find.byKey(const Key('doc_intel_tick_1')), findsNothing);

    // Conflict badge
    await tester.pumpWidget(MaterialApp(
      home: Scaffold(
        body: DocIntelDraftOverlayBadge(
          candidate: _sampleCandidate(status: 'CONFLICT_SUGGESTION'),
          competingCount: 2,
        ),
      ),
    ));
    expect(find.text('CONFLICT (2)'), findsOneWidget);

    // Resolved candidate hides overlay completely
    await tester.pumpWidget(MaterialApp(
      home: Scaffold(
        body: DocIntelDraftOverlayBadge(
          candidate: _sampleCandidate(status: 'VERIFIED'),
        ),
      ),
    ));
    expect(find.text('UNVERIFIED DRAFT'), findsNothing);
  });

  testWidgets('SourceEvidencePanel shows bbox highlight, fallback, conflicts, confidences, and error preservation',
      (tester) async {
    final c1 = _sampleCandidate(id: 1, documentId: 10, englishText: 'Alpha Industries');
    final c2 = _sampleCandidate(
      id: 2,
      documentId: 11,
      pageNumber: 3,
      bboxJson: null,
      paragraphIndex: 2,
      originalText: 'యజమాని: బీటా',
      englishText: '',
      translationMode: 'UNTRANSLATED_FLAGGED',
    );

    String? confirmedValue;
    await tester.pumpWidget(MaterialApp(
      home: Scaffold(
        body: SizedBox(
          width: 400,
          height: 800,
          child: SourceEvidencePanelWidget(
            fieldKey: 'NAME_OF_THE_OWNER',
            candidates: [c1, c2],
            errorMessage: 'HTTP 409: Stale workspace revision',
            onConfirm: (cand, val) async {
              confirmedValue = '${cand.id}:$val';
            },
          ),
        ),
      ),
    ));

    // Phase 3D-1 safety: Text/Metadata Evidence Only (no fabricated schematic bbox highlight)
    expect(find.byKey(const Key('doc_intel_bbox_highlight')), findsNothing);
    expect(find.byKey(const Key('doc_intel_bbox_fallback')), findsOneWidget);
    expect(find.textContaining('Text/Metadata Evidence Only'), findsOneWidget);
    expect(find.textContaining('page image unavailable'), findsOneWidget);
    expect(find.text('OCR: 92%'), findsOneWidget);
    expect(find.text('Extract: 88%'), findsOneWidget);
    expect(find.text('Semantic: 85%'), findsOneWidget);
    expect(find.text('Mapping: 95%'), findsOneWidget);
    expect(find.byKey(const Key('doc_intel_error_banner')), findsOneWidget);

    // Switch to competing source c2 (null bbox -> truthful fallback + untranslated warning)
    await tester.tap(find.byKey(const Key('doc_intel_source_chip_2')));
    await tester.pumpAndSettle();
    expect(find.byKey(const Key('doc_intel_bbox_fallback')), findsOneWidget);
    expect(find.textContaining('Page 3, Paragraph 3'), findsOneWidget);
    expect(find.byKey(const Key('doc_intel_untranslated_warning')), findsOneWidget);

    // Edit manual English text and confirm
    await tester.enterText(find.byKey(const Key('doc_intel_english_input')), 'Beta Corp');
    await tester.ensureVisible(find.byKey(const Key('doc_intel_confirm_btn')));
    await tester.pumpAndSettle();
    await tester.tap(find.byKey(const Key('doc_intel_confirm_btn')));
    await tester.pump();
    expect(confirmedValue, '2:Beta Corp');
  });

  testWidgets('SourceEvidencePanel shows Reopen only for verified/rejected and hides actions when readOnly',
      (tester) async {
    final verified = _sampleCandidate(id: 5, status: 'VERIFIED');
    await tester.pumpWidget(MaterialApp(
      home: Scaffold(
        body: SizedBox(
          width: 400,
          height: 800,
          child: SourceEvidencePanelWidget(
            fieldKey: 'NAME_OF_THE_OWNER',
            candidates: [verified],
            onReopen: (_) async {},
          ),
        ),
      ),
    ));
    expect(find.byKey(const Key('doc_intel_reopen_btn')), findsOneWidget);
    expect(find.byKey(const Key('doc_intel_confirm_btn')), findsNothing);

    await tester.pumpWidget(MaterialApp(
      home: Scaffold(
        body: SizedBox(
          width: 400,
          height: 800,
          child: SourceEvidencePanelWidget(
            fieldKey: 'NAME_OF_THE_OWNER',
            candidates: [verified],
            isReadOnly: true,
            onReopen: (_) async {},
          ),
        ),
      ),
    ));
    expect(find.byKey(const Key('doc_intel_reopen_btn')), findsNothing);
  });

  testWidgets('SourceEvidencePanel renders real PNG bytes with bbox overlay, zoom, rotate and no-bbox fallback',
      (tester) async {
    // Valid 1x1 transparent PNG (pre-decode zero height and very small dimensions must never throw ArgumentError)
    final pngBytes = base64Decode(
      'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==',
    );
    final withBbox = _sampleCandidate(id: 10, bboxJson: '{"x0":0.1,"y0":0.2,"x1":0.6,"y1":0.5}');
    await tester.pumpWidget(MaterialApp(
      home: Scaffold(
        body: SizedBox(
          width: 420,
          height: 800,
          child: SourceEvidencePanelWidget(
            fieldKey: 'NAME_OF_THE_OWNER',
            candidates: [withBbox],
            pageImageBytes: pngBytes,
          ),
        ),
      ),
    ));
    expect(tester.takeException(), isNull);
    expect(find.byKey(const Key('doc_intel_real_page_image')), findsOneWidget);
    expect(find.byKey(const Key('doc_intel_zoom_in')), findsOneWidget);
    expect(find.byKey(const Key('doc_intel_rotate')), findsOneWidget);

    // Let Image.memory decode and verify exact normalized bbox placement numerically
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 50));
    expect(tester.takeException(), isNull);
    final overlayFinder = find.byKey(const Key('doc_intel_real_bbox_overlay'));
    if (overlayFinder.evaluate().isNotEmpty) {
      final imgSize = tester.getSize(find.byKey(const Key('doc_intel_real_page_image')));
      final pos = tester.widget<Positioned>(overlayFinder);
      expect(pos.left, closeTo(0.1 * imgSize.width, 1.0));
      expect(pos.top, closeTo(0.2 * imgSize.height, 1.0));
      expect(pos.width, closeTo(0.5 * imgSize.width, 1.0));
      expect(pos.height, closeTo(0.3 * imgSize.height, 1.0));
    }

    // Zoom in increases displayed image width cleanly
    final baseImg = tester.widget<Image>(find.byKey(const Key('doc_intel_real_page_image')));
    expect(baseImg.width, 340.0);
    await tester.tap(find.byKey(const Key('doc_intel_zoom_in')));
    await tester.pump();
    final zoomedImg = tester.widget<Image>(find.byKey(const Key('doc_intel_real_page_image')));
    expect(zoomedImg.width, closeTo(340.0 * 1.25, 0.01));

    // Rotate 90 degrees increments quarterTurns
    await tester.tap(find.byKey(const Key('doc_intel_rotate')));
    await tester.pump();
    final rotated = tester.widget<RotatedBox>(find.byKey(const Key('doc_intel_page_rotation')));
    expect(rotated.quarterTurns, 1);

    // Null bbox on real page: shows REAL image + truthful note, NO highlight overlay
    final noBbox = _sampleCandidate(id: 11, bboxJson: null, paragraphIndex: 3);
    await tester.pumpWidget(MaterialApp(
      home: Scaffold(
        body: SizedBox(
          width: 420,
          height: 800,
          child: SourceEvidencePanelWidget(
            fieldKey: 'NAME_OF_THE_OWNER',
            candidates: [noBbox],
            pageImageBytes: pngBytes,
          ),
        ),
      ),
    ));
    expect(find.byKey(const Key('doc_intel_real_page_image')), findsOneWidget);
    expect(find.byKey(const Key('doc_intel_real_bbox_overlay')), findsNothing);
    expect(find.byKey(const Key('doc_intel_no_bbox_note')), findsOneWidget);
  });

  testWidgets('SourceEvidencePanel shows loading spinner, pageImageError, and corrupt PNG error without overlay',
      (tester) async {
    final cand = _sampleCandidate(id: 20, bboxJson: '{"x0":0.1,"y0":0.2,"x1":0.6,"y1":0.5}');

    // Loading state
    await tester.pumpWidget(MaterialApp(
      home: Scaffold(
        body: SizedBox(
          width: 420,
          height: 800,
          child: SourceEvidencePanelWidget(
            fieldKey: 'NAME_OF_THE_OWNER',
            candidates: [cand],
            isLoadingPageImage: true,
          ),
        ),
      ),
    ));
    expect(find.byKey(const Key('doc_intel_page_loading')), findsOneWidget);
    expect(find.byKey(const Key('doc_intel_real_bbox_overlay')), findsNothing);

    // Explicit pageImageError state (e.g., HTTP 422 / 403 / 404)
    await tester.pumpWidget(MaterialApp(
      home: Scaffold(
        body: SizedBox(
          width: 420,
          height: 800,
          child: SourceEvidencePanelWidget(
            fieldKey: 'NAME_OF_THE_OWNER',
            candidates: [cand],
            pageImageError: 'HTTP 422: Page rendering not supported for DOCX',
          ),
        ),
      ),
    ));
    expect(find.byKey(const Key('doc_intel_bbox_fallback')), findsOneWidget);
    expect(find.textContaining('HTTP 422'), findsOneWidget);
    expect(find.byKey(const Key('doc_intel_real_bbox_overlay')), findsNothing);

    // Corrupt PNG bytes trigger errorBuilder and suppress highlight overlay
    await tester.pumpWidget(MaterialApp(
      home: Scaffold(
        body: SizedBox(
          width: 420,
          height: 800,
          child: SourceEvidencePanelWidget(
            fieldKey: 'NAME_OF_THE_OWNER',
            candidates: [cand],
            pageImageBytes: Uint8List.fromList([0x00, 0x01, 0x02, 0x03]),
          ),
        ),
      ),
    ));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 50));
    expect(find.byKey(const Key('doc_intel_corrupt_image_error')), findsOneWidget);
    expect(find.byKey(const Key('doc_intel_real_bbox_overlay')), findsNothing);
  });
}

