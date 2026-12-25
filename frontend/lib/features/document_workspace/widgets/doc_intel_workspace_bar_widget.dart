import 'package:file_picker/file_picker.dart';
import 'package:flutter/material.dart';
import '../models/doc_intel_models.dart';
import '../providers/doc_intel_field_overlay_controller.dart';
import '../services/doc_intel_api_service.dart';
import 'doc_intel_draft_overlay_badge.dart';
import 'source_evidence_panel_widget.dart';

/// Feature-gated Document Intelligence workspace integration bar.
/// - Mounted ONLY when server-supplied `docIntelEnabled` is true.
/// - Uses one shared [DocIntelFieldOverlayController] when supplied (zero duplicate state store).
/// - NEVER writes unverified OCR values to DocumentWorkspaceModel.values, _deltaValues, or autosave.
/// - Never auto-dispatches DORMANT jobs.
class DocIntelWorkspaceBarWidget extends StatefulWidget {
  final int orderId;
  final int workspaceRevision;
  final Map<String, dynamic> existingValues;
  final bool isReadOnly;
  final DocIntelApiService? apiService;
  final DocIntelFieldOverlayController? controller;
  final bool autoLoad;
  final VoidCallback? onValueConfirmed;

  const DocIntelWorkspaceBarWidget({
    super.key,
    required this.orderId,
    required this.workspaceRevision,
    required this.existingValues,
    this.isReadOnly = false,
    this.apiService,
    this.controller,
    this.autoLoad = true,
    this.onValueConfirmed,
  });

  @override
  State<DocIntelWorkspaceBarWidget> createState() => _DocIntelWorkspaceBarWidgetState();
}

class _DocIntelWorkspaceBarWidgetState extends State<DocIntelWorkspaceBarWidget> {
  static const List<String> _allowedExtensions = [
    'pdf', 'doc', 'docx', 'jpg', 'jpeg', 'png', 'bmp', 'tif', 'tiff'
  ];

  DocIntelFieldOverlayController? _ownedController;

  DocIntelFieldOverlayController get _ctrl => widget.controller ?? _ownedController!;

  @override
  void initState() {
    super.initState();
    if (widget.controller == null) {
      _ownedController = DocIntelFieldOverlayController(
        orderId: widget.orderId,
        workspaceRevision: widget.workspaceRevision,
        enabled: true,
        apiService: widget.apiService,
      );
      if (widget.autoLoad) {
        _ownedController!.refresh();
      }
    } else {
      widget.controller!.syncWorkspaceRevision(widget.workspaceRevision);
    }
  }

  @override
  void didUpdateWidget(covariant DocIntelWorkspaceBarWidget oldWidget) {
    super.didUpdateWidget(oldWidget);
    _ctrl.syncWorkspaceRevision(widget.workspaceRevision);
  }

  @override
  void dispose() {
    _ownedController?.dispose();
    super.dispose();
  }

  Future<void> _pickAndUpload() async {
    if (widget.isReadOnly || _ctrl.isUploading) return;
    final picked = await FilePicker.platform.pickFiles(
      type: FileType.custom,
      allowedExtensions: _allowedExtensions,
      withData: true,
      allowMultiple: false,
    );
    if (picked == null || picked.files.isEmpty) return;
    final file = picked.files.first;
    final bytes = file.bytes;
    if (bytes == null || bytes.isEmpty) return;
    await _ctrl.uploadDocument(filename: file.name, bytes: bytes);
  }

  Future<void> _handleConfirm(DocIntelCandidate cand, String adoptedValue) async {
    final ok = await _ctrl.confirmCandidate(cand, adoptedValue);
    if (ok) {
      widget.onValueConfirmed?.call();
    }
  }

  @override
  Widget build(BuildContext context) {
    return ListenableBuilder(
      listenable: _ctrl,
      builder: (context, _) {
        final grouped = <String, List<DocIntelCandidate>>{};
        for (final c in _ctrl.candidates) {
          if (c.isActionable) {
            grouped.putIfAbsent(c.fieldKey, () => []).add(c);
          }
        }
        final selectedKey = _ctrl.selectedFieldKey;
        final selectedCandidates = selectedKey != null
            ? _ctrl.candidatesForField(selectedKey)
            : const <DocIntelCandidate>[];

        return Container(
          key: const Key('doc_intel_workspace_bar'),
          decoration: const BoxDecoration(
            color: Color(0xFFF8FAFC),
            border: Border(bottom: BorderSide(color: Color(0xFFD0D5DD), width: 1)),
          ),
          padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 6),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Wrap(
                spacing: 8,
                runSpacing: 6,
                crossAxisAlignment: WrapCrossAlignment.center,
                children: [
                  const Row(
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      Icon(Icons.document_scanner_outlined, size: 16, color: Color(0xFF1A4F8B)),
                      SizedBox(width: 4),
                      Text(
                        'Document Intelligence',
                        style: TextStyle(fontSize: 12, fontWeight: FontWeight.w700, color: Color(0xFF1A4F8B)),
                      ),
                    ],
                  ),
                  if (!widget.isReadOnly)
                    OutlinedButton.icon(
                      key: const Key('doc_intel_upload_btn'),
                      onPressed: _ctrl.isUploading ? null : _pickAndUpload,
                      icon: _ctrl.isUploading
                          ? const SizedBox(width: 12, height: 12, child: CircularProgressIndicator(strokeWidth: 2))
                          : const Icon(Icons.upload_file, size: 14),
                      label: const Text('Upload Doc', style: TextStyle(fontSize: 11)),
                      style: OutlinedButton.styleFrom(
                        visualDensity: VisualDensity.compact,
                        padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 4),
                      ),
                    ),
                  IconButton(
                    key: const Key('doc_intel_refresh_btn'),
                    onPressed: _ctrl.isLoading ? null : _ctrl.refresh,
                    icon: const Icon(Icons.refresh, size: 16),
                    tooltip: 'Refresh Document Intelligence',
                    visualDensity: VisualDensity.compact,
                  ),
                  for (final doc in _ctrl.documents)
                    Container(
                      key: Key('doc_intel_doc_chip_${doc.id}'),
                      padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 3),
                      decoration: BoxDecoration(
                        color: Colors.white,
                        border: Border.all(color: const Color(0xFFD0D5DD)),
                        borderRadius: BorderRadius.circular(14),
                      ),
                      child: Row(
                        mainAxisSize: MainAxisSize.min,
                        children: [
                          Text(
                            '${doc.filename} (${doc.jobStatus})',
                            style: const TextStyle(fontSize: 10, fontWeight: FontWeight.w600),
                          ),
                          if (!widget.isReadOnly &&
                              (doc.jobStatus == 'DORMANT' || doc.jobStatus == 'FAILED' || doc.jobStatus == 'CANCELLED')) ...[
                            const SizedBox(width: 4),
                            InkWell(
                              key: Key('doc_intel_process_${doc.id}'),
                              onTap: _ctrl.busyDocId != null ? null : () => _ctrl.processDocument(doc.id),
                              child: const Text(
                                'Process',
                                style: TextStyle(fontSize: 10, fontWeight: FontWeight.w700, color: Color(0xFF1A4F8B)),
                              ),
                            ),
                          ],
                          if (!widget.isReadOnly &&
                              (doc.jobStatus == 'QUEUED' || doc.jobStatus == 'PROCESSING')) ...[
                            const SizedBox(width: 4),
                            InkWell(
                              key: Key('doc_intel_cancel_${doc.id}'),
                              onTap: _ctrl.busyDocId != null ? null : () => _ctrl.cancelDocumentJob(doc.id),
                              child: const Text(
                                'Cancel',
                                style: TextStyle(fontSize: 10, fontWeight: FontWeight.w700, color: Color(0xFFB42318)),
                              ),
                            ),
                          ],
                        ],
                      ),
                    ),
                ],
              ),
              if (_ctrl.statusMessage != null)
                Padding(
                  padding: const EdgeInsets.only(top: 4),
                  child: Text(
                    _ctrl.statusMessage!,
                    key: const Key('doc_intel_status_msg'),
                    style: const TextStyle(fontSize: 10, color: Color(0xFF067647)),
                  ),
                ),
              if (_ctrl.errorMessage != null)
                Padding(
                  padding: const EdgeInsets.only(top: 4),
                  child: Text(
                    _ctrl.errorMessage!,
                    key: const Key('doc_intel_bar_error'),
                    style: const TextStyle(fontSize: 10, color: Color(0xFFB42318)),
                  ),
                ),
              if (grouped.isNotEmpty) ...[
                const SizedBox(height: 6),
                Wrap(
                  spacing: 8,
                  runSpacing: 4,
                  children: [
                    for (final entry in grouped.entries)
                      Row(
                        mainAxisSize: MainAxisSize.min,
                        children: [
                          Text(
                            '${entry.key}: ',
                            style: const TextStyle(fontSize: 10, fontWeight: FontWeight.w600, color: Color(0xFF344054)),
                          ),
                          DocIntelDraftOverlayBadge(
                            candidate: entry.value.first,
                            competingCount: entry.value.length,
                            hasExistingValue: (widget.existingValues[entry.key]?.toString().trim().isNotEmpty) ?? false,
                            isReadOnly: widget.isReadOnly,
                            isPending: _ctrl.pendingCandidateId == entry.value.first.id,
                            onInspect: () => _ctrl.selectField(entry.key),
                            onConfirmTick: widget.isReadOnly
                                ? null
                                : () => _handleConfirm(entry.value.first, entry.value.first.englishText),
                          ),
                        ],
                      ),
                  ],
                ),
              ],
              if (selectedKey != null && selectedCandidates.isNotEmpty) ...[
                const SizedBox(height: 8),
                ConstrainedBox(
                  constraints: const BoxConstraints(maxHeight: 360),
                  child: SourceEvidencePanelWidget(
                    fieldKey: selectedKey,
                    candidates: selectedCandidates,
                    isReadOnly: widget.isReadOnly,
                    isPending: _ctrl.pendingCandidateId != null,
                    errorMessage: _ctrl.errorMessage,
                    pageImageBytes: _ctrl.pageImageBytes,
                    isLoadingPageImage: _ctrl.isLoadingPageImage,
                    pageImageError: _ctrl.pageImageError,
                    onClose: _ctrl.clearSelection,
                    onConfirm: widget.isReadOnly ? null : _handleConfirm,
                    onReject: widget.isReadOnly ? null : (c) async { await _ctrl.rejectCandidate(c); },
                    onReopen: widget.isReadOnly ? null : (c) async { await _ctrl.reopenCandidate(c); },
                  ),
                ),
              ],
            ],
          ),
        );
      },
    );
  }
}
