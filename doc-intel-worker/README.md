# Pro Valuer — Isolated Document Intelligence OCR Worker (`doc-intel-worker`)

Phase 2 standalone, self-hosted OCR & native-text extraction worker.
**Status:** Local development only. Feature flag `feature_flag_document_intelligence` remains **`DISABLED`** in `PVCBackend`. Not deployed, not wired to auto-activate `DORMANT` jobs, no frontend changes.

## Architecture & Integration Boundary

- Runs as an **isolated non-root container/process** outside `PVCBackend`.
- **Single-job concurrency** (`asyncio.Semaphore(1)` / `threading.Lock`), provisional budget: `1 vCPU`, `1024 MiB` RAM, no GPU, no outbound network, no neural translation models (no IndicTrans2 / NLLB / LLM / ClamAV).
- **Zero database credentials & zero encryption keys** inside the worker.
- Backend (`PVCBackend`) decrypts the authorized source document in memory using its existing AES-256-GCM storage service, verifies `feature_flag_document_intelligence` is enabled, and calls `POST /internal/v1/process` with `X-Worker-Token` over an internal-only loopback/bridge network (never exposed publicly).
- Proposed `doc_intel_jobs.status` lifecycle (no DB schema migration required):
  `DORMANT` → `QUEUED` → `PROCESSING` → `COMPLETED` | `FAILED` | `CANCELLED`
- Never writes into `order_inputs`, never triggers valuation calculations, never alters autosave, templates, report generation, delivery, or role permissions.

## Output Contract (`schema_version: "1.0"`)

- Normalized bounding boxes: `x0, y0, x1, y1` in `[0.0, 1.0]`.
- Coordinate origin: **top-left `(0.0, 0.0)`** of the **orientation-corrected** page image; bottom-right is `(1.0, 1.0)`.
- `rotation_applied_deg` records any OSD rotation correction (`0`, `90`, `180`, `270`).
- Preserves exact original-language text in `original_text`.
- `english_dict_text` applies only a **deterministic bilingual property-term dictionary** (NOT full neural translation) and explicitly sets `translation_status` to `ENGLISH_ORIGINAL`, `DICT_PARTIAL`, `UNTRANSLATED_MANUAL_REVIEW_REQUIRED`, or `NOT_APPLICABLE`.
- Survey numbers, deed/document numbers, dates, monetary amounts (`₹`, `Rs.`), dimensions, and units are protected from speculative replacement.
- Low-confidence (`< 60.0%`) or unreadable pages set `is_handwriting_suspected = true` and append explicit warnings instead of inventing text.

## Local Environment Note

On Windows dev hosts where `tesseract`, `pdftoppm`, and `soffice` are not installed on `PATH`, the worker safely performs:
- Native text extraction for text PDFs (`pypdf`) and `.docx` (safe XML zip parser)
- Password-protected/corrupt/oversized/zip-bomb rejection
- Image header & multi-page TIFF inspection (`Pillow`)
- Script detection + bilingual dictionary + protected token preservation
And returns explicit `ENGINE_UNAVAILABLE` warnings for scanned pages requiring Tesseract 5 or `.doc` conversion requiring LibreOffice (never fabricates OCR output). Full 6-language OCR accuracy and container RAM/CPU limits must be measured in Linux Docker with the included `Dockerfile`.

## Running Locally

```powershell
cd "doc-intel-worker"
python -m unittest discover -s tests -v
```

