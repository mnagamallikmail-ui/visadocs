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
  static const List<MapEntry<String, String?>> _langOptions = [
    MapEntry('Auto (All 6)', null),
    MapEntry('English', 'eng'),
    MapEntry('English + Telugu', 'eng+tel'),
    MapEntry('English + Hindi', 'eng+hin'),
    MapEntry('English + Tamil', 'eng+tam'),
    MapEntry('English + Kannada', 'eng+kan'),
    MapEntry('English + Malayalam', 'eng+mal'),
  ];

  DocIntelFieldOverlayController? _ownedController;
  String? _selectedLangHint;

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

  Future<void> _showJobDetailsDialog(DocIntelDocumentSummary doc) async {
    final details = await _ctrl.fetchJobDetails(doc.id);
    if (!mounted) return;
    await showDialog<void>(
      context: context,
      builder: (ctx) => AlertDialog(
        key: Key('doc_intel_status_dialog_${doc.id}'),
        title: const Text('Status & Error Details', style: TextStyle(fontSize: 15, fontWeight: FontWeight.w700)),
        content: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text('Document: ${doc.filename}', style: const TextStyle(fontSize: 12, fontWeight: FontWeight.w600)),
            const SizedBox(height: 6),
            Text('Status: ${details?.status ?? doc.jobStatus}', style: const TextStyle(fontSize: 12)),
            if (details != null) ...[
              Text('Attempts: ${details.attempts} / ${details.maxAttempts}', style: const TextStyle(fontSize: 12)),
              if (details.errorCode != null && details.errorCode!.isNotEmpty) ...[
                const SizedBox(height: 6),
                Text(
                  'Error Code: ${details.errorCode}',
                  style: const TextStyle(fontSize: 12, fontWeight: FontWeight.w600, color: Color(0xFFB42318)),
                ),
              ],
              if (details.errorMessage != null && details.errorMessage!.isNotEmpty) ...[
                const SizedBox(height: 4),
                Text(
                  'Reason: ${details.errorMessage}',
                  style: const TextStyle(fontSize: 12, color: Color(0xFFB42318)),
                ),
              ],
            ],
          ],
        ),
        actions: [
          TextButton(onPressed: () => Navigator.of(ctx).pop(), child: const Text('Close')),
        ],
      ),
    );
  }

  Future<void> _confirmAndDeleteDocument(DocIntelDocumentSummary doc) async {
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        key: Key('doc_intel_delete_dialog_${doc.id}'),
        title: const Text('Delete Uploaded Document', style: TextStyle(fontSize: 15, fontWeight: FontWeight.w700)),
        content: Text(
          'Document: ${doc.filename}\n\n'
          'Deleting this uploaded document removes its source evidence and unverified suggestions. '
          'Previously confirmed report values and audit history will remain.',
          style: const TextStyle(fontSize: 12),
        ),
        actions: [
          TextButton(onPressed: () => Navigator.of(ctx).pop(false), child: const Text('Cancel')),
          FilledButton(
            key: Key('doc_intel_confirm_delete_${doc.id}'),
            style: FilledButton.styleFrom(backgroundColor: const Color(0xFFB42318)),
            onPressed: () => Navigator.of(ctx).pop(true),
            child: const Text('Delete Document'),
          ),
        ],
      ),
    );
    if (confirmed == true) {
      await _ctrl.deleteDocument(doc.id);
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
                  if (!widget.isReadOnly)
                    Container(
                      padding: const EdgeInsets.symmetric(horizontal: 6),
                      decoration: BoxDecoration(
                        color: Colors.white,
                        border: Border.all(color: const Color(0xFFD0D5DD)),
                        borderRadius: BorderRadius.circular(6),
                      ),
                      child: DropdownButtonHideUnderline(
                        child: DropdownButton<String?>(
                          key: const Key('doc_intel_lang_hint_dropdown'),
                          value: _selectedLangHint,
                          isDense: true,
                          style: const TextStyle(fontSize: 11, color: Color(0xFF344054)),
                          items: [
                            for (final opt in _langOptions)
                              DropdownMenuItem<String?>(
                                value: opt.value,
                                child: Text(opt.key, style: const TextStyle(fontSize: 11)),
                              ),
                          ],
                          onChanged: (val) => setState(() => _selectedLangHint = val),
                        ),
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
                      padding: const EdgeInsets.only(left: 8, right: 2, top: 2, bottom: 2),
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
                          PopupMenuButton<String>(
                            key: Key('doc_intel_menu_${doc.id}'),
                            tooltip: 'Document actions',
                            padding: EdgeInsets.zero,
                            icon: const Icon(Icons.more_vert, size: 14, color: Color(0xFF475467)),
                            onSelected: (action) {
                              if (_ctrl.busyDocId != null) return;
                              switch (action) {
                                case 'process':
                                  _ctrl.processDocument(doc.id, langHint: _selectedLangHint);
                                  break;
                                case 'retry':
                                  _ctrl.retryDocument(doc.id, langHint: _selectedLangHint);
                                  break;
                                case 'cancel':
                                  _ctrl.cancelDocumentJob(doc.id);
                                  break;
                                case 'details':
                                  _showJobDetailsDialog(doc);
                                  break;
                                case 'delete':
                                  _confirmAndDeleteDocument(doc);
                                  break;
                              }
                            },
                            itemBuilder: (_) {
                              final isActive = doc.jobStatus == 'QUEUED' || doc.jobStatus == 'PROCESSING';
                              final canRetry = doc.jobStatus == 'FAILED' || doc.jobStatus == 'CANCELLED';
                              return [
                                if (!widget.isReadOnly && doc.jobStatus == 'DORMANT')
                                  PopupMenuItem(
                                    key: Key('doc_intel_process_${doc.id}'),
                                    value: 'process',
                                    child: const Text('Process', style: TextStyle(fontSize: 12)),
                                  ),
                                if (!widget.isReadOnly && canRetry)
                                  PopupMenuItem(
                                    key: Key('doc_intel_retry_${doc.id}'),
                                    value: 'retry',
                                    child: const Text('Retry Processing', style: TextStyle(fontSize: 12)),
                                  ),
                                if (!widget.isReadOnly && isActive)
                                  PopupMenuItem(
                                    key: Key('doc_intel_cancel_${doc.id}'),
                                    value: 'cancel',
                                    child: const Text('Cancel', style: TextStyle(fontSize: 12, color: Color(0xFFB42318))),
                                  ),
                                PopupMenuItem(
                                  key: Key('doc_intel_details_${doc.id}'),
                                  value: 'details',
                                  child: const Text('View Status / Error Details', style: TextStyle(fontSize: 12)),
                                ),
                                if (!widget.isReadOnly && !isActive)
                                  PopupMenuItem(
                                    key: Key('doc_intel_delete_${doc.id}'),
                                    value: 'delete',
                                    child: const Text('Delete Document', style: TextStyle(fontSize: 12, color: Color(0xFFB42318))),
                                  ),
                              ];
                            },
                          ),
                        ],
                      ),
                    ),
                ],
              ),
              if (_ctrl.busyDocId != null || (_ctrl.activeProgress != null && _ctrl.activeProgress!.isActive)) ...[
                const SizedBox(height: 6),
                Builder(builder: (_) {
                  final prog = _ctrl.activeProgress;
                  final activeDocId = prog?.documentId ?? _ctrl.busyDocId;
                  final pct = prog?.progressPercent;
                  final label = prog != null
                      ? prog.progressSummary
                      : 'Processing — progress unavailable';
                  return Container(
                    key: const Key('doc_intel_progress_bar'),
                    padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 6),
                    decoration: BoxDecoration(
                      color: const Color(0xFFF0F9FF),
                      border: Border.all(color: const Color(0xFFB9E6FE)),
                      borderRadius: BorderRadius.circular(6),
                    ),
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Row(
                          children: [
                            Expanded(
                              child: Text(
                                label,
                                key: const Key('doc_intel_progress_label'),
                                overflow: TextOverflow.ellipsis,
                                style: const TextStyle(fontSize: 10, fontWeight: FontWeight.w600, color: Color(0xFF026AA2)),
                              ),
                            ),
                            if (!widget.isReadOnly && activeDocId != null)
                              TextButton(
                                key: Key('doc_intel_progress_cancel_$activeDocId'),
                                onPressed: () => _ctrl.cancelDocumentJob(activeDocId),
                                style: TextButton.styleFrom(
                                  padding: const EdgeInsets.symmetric(horizontal: 6, vertical: 2),
                                  minimumSize: Size.zero,
                                  tapTargetSize: MaterialTapTargetSize.shrinkWrap,
                                ),
                                child: const Text('Cancel', style: TextStyle(fontSize: 10, color: Color(0xFFB42318))),
                              ),
                          ],
                        ),
                        const SizedBox(height: 4),
                        LinearProgressIndicator(
                          value: pct != null ? (pct.clamp(0, 100) / 100.0) : 0.0,
                          minHeight: 5,
                          borderRadius: BorderRadius.circular(4),
                          backgroundColor: const Color(0xFFE0F2FE),
                          color: const Color(0xFF0086C9),
                        ),
                      ],
                    ),
                  );
                }),
              ],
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
                    onSelectCandidate: _ctrl.selectCandidate,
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
