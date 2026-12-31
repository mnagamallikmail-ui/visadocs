import 'package:flutter/material.dart';
import '../models/doc_intel_models.dart';

/// Visually distinct, read-only UNVERIFIED_DRAFT / CONFLICT overlay chip + compact tick button.
/// Never writes unverified values into workspace values, deltaValues, or autosave.
class DocIntelDraftOverlayBadge extends StatelessWidget {
  final DocIntelCandidate candidate;
  final int competingCount;
  final bool hasExistingValue;
  final bool isReadOnly;
  final bool isPending;
  final VoidCallback? onInspect;
  final VoidCallback? onConfirmTick;

  const DocIntelDraftOverlayBadge({
    super.key,
    required this.candidate,
    this.competingCount = 1,
    this.hasExistingValue = false,
    this.isReadOnly = false,
    this.isPending = false,
    this.onInspect,
    this.onConfirmTick,
  });

  @override
  Widget build(BuildContext context) {
    if (candidate.isVerified || candidate.isRejected || candidate.isSuperseded) {
      return const SizedBox.shrink();
    }

    final isConflict = candidate.isConflict || hasExistingValue || competingCount > 1;
    final bgColor = isConflict ? const Color(0xFFFFF4E5) : const Color(0xFFEAF4FF);
    final borderColor = isConflict ? const Color(0xFFE6A23C) : const Color(0xFF4A90E2);
    final labelColor = isConflict ? const Color(0xFF8A5300) : const Color(0xFF1A4F8B);
    final badgeText = isConflict
        ? (competingCount > 1 ? 'CONFLICT ($competingCount)' : 'SUGGESTION')
        : 'UNVERIFIED DRAFT';

    return Container(
      margin: const EdgeInsets.only(top: 4),
      padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 4),
      decoration: BoxDecoration(
        color: bgColor,
        border: Border.all(color: borderColor, width: 1),
        borderRadius: BorderRadius.circular(6),
      ),
      child: Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          InkWell(
            onTap: onInspect,
            borderRadius: BorderRadius.circular(4),
            child: Row(
              mainAxisSize: MainAxisSize.min,
              children: [
                Icon(
                  isConflict ? Icons.warning_amber_rounded : Icons.fact_check_outlined,
                  size: 14,
                  color: labelColor,
                ),
                const SizedBox(width: 4),
                Text(
                  badgeText,
                  style: TextStyle(fontSize: 10, fontWeight: FontWeight.w700, color: labelColor),
                ),
                if (candidate.isUntranslated) ...[
                  const SizedBox(width: 6),
                  const Text(
                    'UNTRANSLATED',
                    style: TextStyle(fontSize: 9, fontWeight: FontWeight.w700, color: Color(0xFFB42318)),
                  ),
                ],
              ],
            ),
          ),
          if (!isReadOnly && onConfirmTick != null && !candidate.isUntranslated) ...[
            const SizedBox(width: 6),
            Tooltip(
              message: isPending ? 'Confirming...' : 'Confirm & save value',
              child: InkWell(
                key: Key('doc_intel_tick_${candidate.id}'),
                onTap: isPending ? null : onConfirmTick,
                borderRadius: BorderRadius.circular(12),
                child: Padding(
                  padding: const EdgeInsets.all(2),
                  child: isPending
                      ? const SizedBox(
                          width: 14,
                          height: 14,
                          child: CircularProgressIndicator(strokeWidth: 2),
                        )
                      : Icon(Icons.check_circle_outline, size: 16, color: labelColor),
                ),
              ),
            ),
          ],
        ],
      ),
    );
  }
}

