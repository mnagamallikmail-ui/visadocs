import 'dart:typed_data';
import 'package:flutter/material.dart';
import '../models/doc_intel_models.dart';

/// Source evidence viewer & field-level verification panel.
/// Renders strictly when docIntelEnabled is true.
/// Displays real authenticated PNG page bytes via Image.memory when available,
/// with normalized {x0,y0,x1,y1} highlight overlay aligned to the displayed image.
/// Never auto-selects among conflicting sources and never fabricates a page or highlight.
class SourceEvidencePanelWidget extends StatefulWidget {
  final String fieldKey;
  final List<DocIntelCandidate> candidates;
  final bool isReadOnly;
  final bool isPending;
  final String? errorMessage;
  final Uint8List? pageImageBytes;
  final bool isLoadingPageImage;
  final String? pageImageError;
  final VoidCallback? onClose;
  final ValueChanged<DocIntelCandidate>? onSelectCandidate;
  final Future<void> Function(DocIntelCandidate candidate, String adoptedEnglishValue)? onConfirm;
  final Future<void> Function(DocIntelCandidate candidate)? onReject;
  final Future<void> Function(DocIntelCandidate candidate)? onReopen;

  const SourceEvidencePanelWidget({
    super.key,
    required this.fieldKey,
    required this.candidates,
    this.isReadOnly = false,
    this.isPending = false,
    this.errorMessage,
    this.pageImageBytes,
    this.isLoadingPageImage = false,
    this.pageImageError,
    this.onClose,
    this.onSelectCandidate,
    this.onConfirm,
    this.onReject,
    this.onReopen,
  });

  @override
  State<SourceEvidencePanelWidget> createState() => _SourceEvidencePanelWidgetState();
}

class _SourceEvidencePanelWidgetState extends State<SourceEvidencePanelWidget> {
  int _selectedIndex = 0;
  double _zoom = 1.0;
  int _quarterTurns = 0;
  late TextEditingController _englishController;

  DocIntelCandidate? get _selected {
    if (widget.candidates.isEmpty) return null;
    final idx = _selectedIndex.clamp(0, widget.candidates.length - 1);
    return widget.candidates[idx];
  }

  @override
  void initState() {
    super.initState();
    _englishController = TextEditingController(text: _selected?.englishText ?? '');
  }

  @override
  void didUpdateWidget(covariant SourceEvidencePanelWidget oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.fieldKey != widget.fieldKey) {
      _selectedIndex = 0;
      _englishController.text = _selected?.englishText ?? '';
    }
  }

  @override
  void dispose() {
    _englishController.dispose();
    super.dispose();
  }

  void _selectCandidate(int idx) {
    final chosen = widget.candidates[idx];
    setState(() {
      _selectedIndex = idx;
      _englishController.text = chosen.englishText;
    });
    widget.onSelectCandidate?.call(chosen);
  }

  @override
  Widget build(BuildContext context) {
    final cand = _selected;
    if (cand == null) {
      return const SizedBox.shrink();
    }

    return Material(
      elevation: 1,
      color: Colors.white,
      child: Container(
        key: const Key('doc_intel_source_panel'),
        decoration: const BoxDecoration(
          border: Border(left: BorderSide(color: Color(0xFFD0D5DD), width: 1)),
        ),
        padding: const EdgeInsets.all(14),
        child: SingleChildScrollView(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Row(
                children: [
                  const Icon(Icons.source_outlined, size: 18, color: Color(0xFF1A4F8B)),
                  const SizedBox(width: 6),
                  Expanded(
                    child: Text(
                      'Source Evidence • ${widget.fieldKey}',
                      style: const TextStyle(fontSize: 13, fontWeight: FontWeight.w700),
                      overflow: TextOverflow.ellipsis,
                    ),
                  ),
                  if (widget.onClose != null)
                    IconButton(
                      icon: const Icon(Icons.close, size: 18),
                      onPressed: widget.onClose,
                      tooltip: 'Close source panel',
                    ),
                ],
              ),
              const SizedBox(height: 8),

              // Conflict selector — shows ALL competing sources explicitly
              if (widget.candidates.length > 1) ...[
                Text(
                  '${widget.candidates.length} competing sources — select explicitly:',
                  style: const TextStyle(fontSize: 11, fontWeight: FontWeight.w600, color: Color(0xFF8A5300)),
                ),
                const SizedBox(height: 6),
                Wrap(
                  spacing: 6,
                  runSpacing: 6,
                  children: [
                    for (int i = 0; i < widget.candidates.length; i++)
                      ChoiceChip(
                        key: Key('doc_intel_source_chip_${widget.candidates[i].id}'),
                        label: Text(
                          'Doc #${widget.candidates[i].documentId} p.${widget.candidates[i].pageNumber ?? '-'}',
                          style: const TextStyle(fontSize: 11),
                        ),
                        selected: i == _selectedIndex,
                        onSelected: (_) => _selectCandidate(i),
                      ),
                  ],
                ),
                const SizedBox(height: 10),
              ],

              // Provenance summary + zoom/rotate controls (only when real page image is loaded)
              Row(
                children: [
                  Expanded(
                    child: Text(
                      'Doc #${cand.documentId} • Page ${cand.pageNumber ?? '-'} • ${cand.sourceType ?? cand.extractionMethod ?? 'UNKNOWN'}',
                      style: const TextStyle(fontSize: 11, color: Color(0xFF475467)),
                    ),
                  ),
                  if (widget.pageImageBytes != null) ...[
                    IconButton(
                      key: const Key('doc_intel_zoom_out'),
                      icon: const Icon(Icons.zoom_out, size: 16),
                      tooltip: 'Zoom out',
                      onPressed: _zoom > 1.0 ? () => setState(() => _zoom = (_zoom - 0.25).clamp(1.0, 2.5)) : null,
                    ),
                    IconButton(
                      key: const Key('doc_intel_zoom_in'),
                      icon: const Icon(Icons.zoom_in, size: 16),
                      tooltip: 'Zoom in',
                      onPressed: _zoom < 2.5 ? () => setState(() => _zoom = (_zoom + 0.25).clamp(1.0, 2.5)) : null,
                    ),
                    IconButton(
                      key: const Key('doc_intel_rotate'),
                      icon: const Icon(Icons.rotate_right, size: 16),
                      tooltip: 'Rotate 90°',
                      onPressed: () => setState(() => _quarterTurns = (_quarterTurns + 1) % 4),
                    ),
                  ],
                ],
              ),
              const SizedBox(height: 6),

              // Real authenticated source page image (Image.memory) OR truthful text/metadata fallback
              if (widget.isLoadingPageImage)
                Container(
                  key: const Key('doc_intel_page_loading'),
                  height: 120,
                  width: double.infinity,
                  alignment: Alignment.center,
                  decoration: BoxDecoration(
                    color: const Color(0xFFF2F4F7),
                    borderRadius: BorderRadius.circular(6),
                  ),
                  child: const CircularProgressIndicator(strokeWidth: 2),
                )
              else if (widget.pageImageBytes != null)
                Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    _RealPageViewer(
                      bytes: widget.pageImageBytes!,
                      bbox: cand.hasValidBbox ? cand.bbox : null,
                      zoom: _zoom,
                      quarterTurns: _quarterTurns,
                    ),
                    if (!cand.hasValidBbox) ...[
                      const SizedBox(height: 4),
                      Text(
                        'Page ${cand.pageNumber ?? '-'}, Paragraph ${cand.paragraphIndex != null ? cand.paragraphIndex! + 1 : '-'} '
                        '(no pixel coordinates available — no highlight drawn)',
                        key: const Key('doc_intel_no_bbox_note'),
                        style: const TextStyle(fontSize: 10, color: Color(0xFF475467)),
                      ),
                    ],
                  ],
                )
              else
                Container(
                  key: const Key('doc_intel_bbox_fallback'),
                  width: double.infinity,
                  padding: const EdgeInsets.all(10),
                  decoration: BoxDecoration(
                    color: const Color(0xFFF2F4F7),
                    borderRadius: BorderRadius.circular(6),
                    border: Border.all(color: const Color(0xFFD0D5DD)),
                  ),
                  child: Text(
                    widget.pageImageError ??
                        'Text/Metadata Evidence Only • Page ${cand.pageNumber ?? '-'}'
                            '${cand.paragraphIndex != null ? ', Paragraph ${cand.paragraphIndex! + 1}' : ''}'
                            '${cand.hasValidBbox ? ' (page image unavailable — no schematic highlight drawn)' : ' (no pixel coordinates available)'}',
                    style: const TextStyle(fontSize: 11, color: Color(0xFF475467)),
                  ),
                ),
              const SizedBox(height: 10),

              // Original script excerpt
              const Text('Original Source Excerpt', style: TextStyle(fontSize: 11, fontWeight: FontWeight.w600)),
              const SizedBox(height: 4),
              Container(
                width: double.infinity,
                padding: const EdgeInsets.all(8),
                decoration: BoxDecoration(
                  color: const Color(0xFFF9FAFB),
                  border: Border.all(color: const Color(0xFFE4E7EC)),
                  borderRadius: BorderRadius.circular(6),
                ),
                child: SelectableText(
                  cand.originalText.isNotEmpty ? cand.originalText : '(empty)',
                  style: const TextStyle(fontSize: 12),
                ),
              ),
              const SizedBox(height: 8),

              // Four separate diagnostic confidence scores
              Wrap(
                spacing: 6,
                runSpacing: 4,
                children: [
                  _confChip('OCR', cand.ocrConfidence),
                  _confChip('Extract', cand.extractionConfidence),
                  _confChip('Semantic', cand.semanticConfidence),
                  _confChip('Mapping', cand.mappingConfidence),
                ],
              ),
              if (cand.isUntranslated) ...[
                const SizedBox(height: 8),
                Container(
                  key: const Key('doc_intel_untranslated_warning'),
                  padding: const EdgeInsets.all(8),
                  decoration: BoxDecoration(
                    color: const Color(0xFFFEF3F2),
                    border: Border.all(color: const Color(0xFFFECDCA)),
                    borderRadius: BorderRadius.circular(6),
                  ),
                  child: const Text(
                    'Untranslated regional text — enter verified English manually before confirming.',
                    style: TextStyle(fontSize: 11, color: Color(0xFFB42318), fontWeight: FontWeight.w600),
                  ),
                ),
              ],
              if (cand.reviewFlags.isNotEmpty) ...[
                const SizedBox(height: 6),
                Wrap(
                  spacing: 4,
                  runSpacing: 4,
                  children: cand.reviewFlags
                      .map((f) => Chip(
                            label: Text(f, style: const TextStyle(fontSize: 9)),
                            visualDensity: VisualDensity.compact,
                            padding: EdgeInsets.zero,
                          ))
                      .toList(),
                ),
              ],
              const SizedBox(height: 10),

              // Editable verified English value field
              TextField(
                key: const Key('doc_intel_english_input'),
                controller: _englishController,
                enabled: !widget.isReadOnly && cand.isActionable && !widget.isPending,
                decoration: const InputDecoration(
                  labelText: 'Verified English value to confirm',
                  border: OutlineInputBorder(),
                  isDense: true,
                ),
                minLines: 1,
                maxLines: 3,
              ),

              if (widget.errorMessage != null && widget.errorMessage!.isNotEmpty) ...[
                const SizedBox(height: 8),
                Container(
                  key: const Key('doc_intel_error_banner'),
                  padding: const EdgeInsets.all(8),
                  decoration: BoxDecoration(
                    color: const Color(0xFFFEF3F2),
                    border: Border.all(color: const Color(0xFFF04438)),
                    borderRadius: BorderRadius.circular(6),
                  ),
                  child: Text(
                    widget.errorMessage!,
                    style: const TextStyle(fontSize: 11, color: Color(0xFFB42318)),
                  ),
                ),
              ],
              const SizedBox(height: 10),

              // Action controls (strictly disabled when readOnly or pending)
              Row(
                children: [
                  if (cand.isActionable && !widget.isReadOnly) ...[
                    ElevatedButton.icon(
                      key: const Key('doc_intel_confirm_btn'),
                      onPressed: widget.isPending || widget.onConfirm == null
                          ? null
                          : () => widget.onConfirm!(cand, _englishController.text.trim()),
                      icon: widget.isPending
                          ? const SizedBox(
                              width: 14,
                              height: 14,
                              child: CircularProgressIndicator(strokeWidth: 2, color: Colors.white),
                            )
                          : const Icon(Icons.check, size: 16),
                      label: const Text('Confirm'),
                    ),
                    const SizedBox(width: 8),
                    OutlinedButton(
                      key: const Key('doc_intel_reject_btn'),
                      onPressed: widget.isPending || widget.onReject == null
                          ? null
                          : () => widget.onReject!(cand),
                      child: const Text('Reject'),
                    ),
                  ],
                  if ((cand.isVerified || cand.isRejected) && !widget.isReadOnly)
                    OutlinedButton(
                      key: const Key('doc_intel_reopen_btn'),
                      onPressed: widget.isPending || widget.onReopen == null
                          ? null
                          : () => widget.onReopen!(cand),
                      child: const Text('Reopen'),
                    ),
                ],
              ),
            ],
          ),
        ),
      ),
    );
  }

  Widget _confChip(String label, double? value) {
    final text = value != null ? '$label: ${value.toStringAsFixed(0)}%' : '$label: --';
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 6, vertical: 2),
      decoration: BoxDecoration(
        color: const Color(0xFFF2F4F7),
        borderRadius: BorderRadius.circular(4),
      ),
      child: Text(text, style: const TextStyle(fontSize: 10, color: Color(0xFF344054))),
    );
  }
}

class _RealPageViewer extends StatefulWidget {
  final Uint8List bytes;
  final DocIntelBBox? bbox;
  final double zoom;
  final int quarterTurns;

  const _RealPageViewer({
    required this.bytes,
    this.bbox,
    required this.zoom,
    required this.quarterTurns,
  });

  @override
  State<_RealPageViewer> createState() => _RealPageViewerState();
}

class _RealPageViewerState extends State<_RealPageViewer> {
  bool _decodeFailed = false;

  @override
  void didUpdateWidget(covariant _RealPageViewer oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.bytes != widget.bytes) {
      _decodeFailed = false;
    }
  }

  @override
  Widget build(BuildContext context) {
    return Container(
      key: const Key('doc_intel_real_page_viewer'),
      constraints: BoxConstraints(maxHeight: 220 * widget.zoom),
      width: double.infinity,
      decoration: BoxDecoration(
        color: const Color(0xFFF8FAFC),
        border: Border.all(color: const Color(0xFFCBD5E1)),
        borderRadius: BorderRadius.circular(6),
      ),
      child: SingleChildScrollView(
        scrollDirection: Axis.horizontal,
        child: SingleChildScrollView(
          child: RotatedBox(
            key: const Key('doc_intel_page_rotation'),
            quarterTurns: widget.quarterTurns,
            child: Stack(
              children: [
                Image.memory(
                  widget.bytes,
                  key: const Key('doc_intel_real_page_image'),
                  fit: BoxFit.contain,
                  width: 340 * widget.zoom,
                  errorBuilder: (context, error, stackTrace) {
                    if (!_decodeFailed) {
                      WidgetsBinding.instance.addPostFrameCallback((_) {
                        if (mounted && !_decodeFailed) {
                          setState(() => _decodeFailed = true);
                        }
                      });
                    }
                    return Container(
                      key: const Key('doc_intel_corrupt_image_error'),
                      width: 340 * widget.zoom,
                      padding: const EdgeInsets.all(12),
                      decoration: BoxDecoration(
                        color: const Color(0xFFFEF3F2),
                        border: Border.all(color: const Color(0xFFFECDCA)),
                        borderRadius: BorderRadius.circular(6),
                      ),
                      child: const Text(
                        'Failed to decode source page image (corrupted or invalid PNG). No highlight drawn.',
                        style: TextStyle(fontSize: 11, color: Color(0xFFB42318), fontWeight: FontWeight.w600),
                      ),
                    );
                  },
                ),
                if (!_decodeFailed && widget.bbox != null && widget.bbox!.isValid)
                  Positioned.fill(
                    child: LayoutBuilder(
                      builder: (context, constraints) {
                        final w = constraints.maxWidth;
                        final h = constraints.maxHeight;
                        if (!w.isFinite || !h.isFinite || w <= 0 || h <= 0) {
                          return const SizedBox.shrink();
                        }
                        final minW = w < 4.0 ? w : 4.0;
                        final minH = h < 4.0 ? h : 4.0;
                        final overlayW = ((widget.bbox!.x1 - widget.bbox!.x0) * w).clamp(minW, w);
                        final overlayH = ((widget.bbox!.y1 - widget.bbox!.y0) * h).clamp(minH, h);
                        final left = (widget.bbox!.x0 * w).clamp(0.0, (w - overlayW).clamp(0.0, w));
                        final top = (widget.bbox!.y0 * h).clamp(0.0, (h - overlayH).clamp(0.0, h));
                        return Stack(
                          children: [
                            Positioned(
                              key: const Key('doc_intel_real_bbox_overlay'),
                              left: left,
                              top: top,
                              width: overlayW,
                              height: overlayH,
                              child: IgnorePointer(
                                child: Container(
                                  decoration: BoxDecoration(
                                    color: const Color(0x383B82F6),
                                    border: Border.all(color: const Color(0xFF1D4ED8), width: 1.5),
                                  ),
                                ),
                              ),
                            ),
                          ],
                        );
                      },
                    ),
                  ),
              ],
            ),
          ),
        ),
      ),
    );
  }
}

