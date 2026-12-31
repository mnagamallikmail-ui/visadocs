import io
import os
import subprocess
import threading
import time
import xml.etree.ElementTree as ET
import zipfile
from typing import Callable, List, Optional

from PIL import Image
from pypdf import PdfReader

from app.ocr_engine import (
    ALL_SIX_LANGS,
    DEFAULT_CONVERT_TIMEOUT_SEC,
    DEFAULT_RENDER_TIMEOUT_SEC,
    DEFAULT_TESSERACT_TIMEOUT_SEC,
    JobCancelledError,
    LOW_CONFIDENCE_THRESHOLD,
    convert_doc_to_pdf_isolated,
    detect_orientation_deg,
    render_pdf_page_to_png,
    run_tesseract_ocr,
    select_ocr_profile,
)
from app.schemas import (
    DocumentOcrResult,
    ExtractionMethod,
    JobStatus,
    PageResult,
    TranslationStatus,
)
from app.scripts_and_dict import (
    apply_bilingual_dictionary,
    detect_scripts,
    resolve_tesseract_langs,
    validate_lang_hint,
)
from app.security import (
    MAX_IMAGE_DIMENSION_PX,
    MAX_PAGES,
    SecurityValidationError,
    bounded_temp_dir,
    extract_extension,
    log_safe_event,
    sanitize_filename,
    validate_docx_zip_safety,
    validate_magic_bytes,
)

_MIN_NATIVE_TEXT_CHARS = 25


def _build_page_result(
    page_number: int,
    extraction_method: ExtractionMethod,
    original_text: str,
    width_px: Optional[int] = None,
    height_px: Optional[int] = None,
    rotation_applied_deg: int = 0,
    avg_confidence: Optional[float] = None,
    blocks: Optional[list] = None,
    warnings: Optional[List[str]] = None,
    tess_langs: Optional[str] = None,
) -> PageResult:
    scripts = detect_scripts(original_text)
    eng_text, trans_status, matched, protected = apply_bilingual_dictionary(original_text, scripts)
    page_warnings = list(warnings or [])
    if trans_status == TranslationStatus.UNTRANSLATED_MANUAL_REVIEW_REQUIRED:
        page_warnings.append("UNTRANSLATED_REGIONAL_TEXT_MANUAL_REVIEW_REQUIRED")
    if trans_status == TranslationStatus.DICT_PARTIAL:
        page_warnings.append("DETERMINISTIC_DICTIONARY_PARTIAL_ONLY")
    is_handwriting = bool(avg_confidence is not None and avg_confidence < LOW_CONFIDENCE_THRESHOLD)
    if is_handwriting and "LOW_CONFIDENCE_MANUAL_REVIEW_REQUIRED" not in page_warnings:
        page_warnings.append("LOW_CONFIDENCE_MANUAL_REVIEW_REQUIRED")

    return PageResult(
        page_number=page_number,
        width_px=width_px,
        height_px=height_px,
        rotation_applied_deg=rotation_applied_deg,
        extraction_method=extraction_method,
        detected_scripts=scripts,
        tesseract_langs_used=tess_langs,
        original_text=original_text,
        english_dict_text=eng_text,
        translation_status=trans_status,
        dict_terms_matched=matched,
        protected_tokens_preserved=protected,
        avg_confidence=avg_confidence,
        is_handwriting_suspected=is_handwriting,
        blocks=blocks or [],
        warnings=page_warnings,
    )


def _extract_docx_text(data: bytes) -> str:
    """Safely extracts plain text from word/document.xml without DTD/XXE/macro execution."""
    validate_docx_zip_safety(data)
    with zipfile.ZipFile(io.BytesIO(data), "r") as zf:
        if "word/document.xml" not in zf.namelist():
            raise SecurityValidationError("INVALID_DOCX", "DOCX missing word/document.xml")
        xml_bytes = zf.read("word/document.xml")
    if b"<!DOCTYPE" in xml_bytes or b"<!ENTITY" in xml_bytes:
        raise SecurityValidationError("XXE_BLOCKED", "DTD/Entity declarations are blocked in DOCX XML")
    root = ET.fromstring(xml_bytes)
    paragraphs: List[str] = []
    for elem in root.iter():
        if elem.tag.endswith("}p"):
            parts = [t.text for t in elem.iter() if t.tag.endswith("}t") and t.text]
            if parts:
                paragraphs.append("".join(parts))
    return "\n".join(paragraphs)


def process_document_bytes(
    data: bytes,
    filename: str,
    document_id: Optional[str] = None,
    job_id: Optional[str] = None,
    cancel_event: Optional[threading.Event] = None,
    deadline_sec: float = 120.0,
    lang_hint: Optional[str] = None,
    progress_cb: Optional[Callable[..., None]] = None,
) -> DocumentOcrResult:
    start = time.monotonic()
    job_deadline = start + float(deadline_sec)
    safe_name = sanitize_filename(filename)
    ext = extract_extension(safe_name)

    def _remaining_budget() -> float:
        return job_deadline - time.monotonic()

    def _emit_progress(stage: str, percent: int, current_page: Optional[int] = None, total_pages: Optional[int] = None, completed_pages: int = 0) -> None:
        if progress_cb is not None:
            try:
                progress_cb(stage, max(0, min(97, int(percent))), current_page, total_pages, completed_pages)
            except Exception:
                pass

    def _page_pct(page_index_1based: int, total_pages: int, fraction_in_page: float) -> int:
        if total_pages <= 0:
            return 10
        return int(round(10.0 + (((page_index_1based - 1) + fraction_in_page) / float(total_pages)) * 85.0))

    def _fail(code: str, msg: str, retryable: bool = False, total_pages: int = 0, pages: Optional[List[PageResult]] = None) -> DocumentOcrResult:
        elapsed = int((time.monotonic() - start) * 1000)
        log_safe_event("job_failed", doc_id=document_id, job_id=job_id, ext=ext, code=code, ms=elapsed)
        return DocumentOcrResult(
            document_id=document_id,
            job_id=job_id,
            status=JobStatus.FAILED,
            file_ext=ext,
            total_pages=total_pages,
            pages_processed=len(pages or []),
            processing_ms=elapsed,
            retryable=retryable,
            error_code=code,
            error_message=msg,
            pages=pages or [],
        )

    def _cancelled(total_pages: int, pages: List[PageResult]) -> DocumentOcrResult:
        elapsed = int((time.monotonic() - start) * 1000)
        log_safe_event("job_cancelled", doc_id=document_id, job_id=job_id, ext=ext, done=len(pages), total=total_pages, ms=elapsed)
        return DocumentOcrResult(
            document_id=document_id,
            job_id=job_id,
            status=JobStatus.CANCELLED,
            file_ext=ext,
            total_pages=total_pages,
            pages_processed=len(pages),
            processing_ms=elapsed,
            retryable=True,
            error_code="CANCELLED",
            error_message="Job cancelled before completion; partial results are not marked COMPLETED.",
            pages=pages,
        )

    try:
        normalized_lang_hint = validate_lang_hint(lang_hint)
    except ValueError as e:
        return _fail("INVALID_LANG_HINT", str(e), retryable=False)

    try:
        validate_magic_bytes(data, ext)
    except SecurityValidationError as e:
        return _fail(e.code, e.message, retryable=False)

    pages_out: List[PageResult] = []
    doc_warnings: List[str] = []

    with bounded_temp_dir() as tmp_dir:
        if ext == "docx":
            try:
                text = _extract_docx_text(data)
            except SecurityValidationError as e:
                return _fail(e.code, e.message, retryable=False)
            except Exception:
                return _fail("CORRUPT_DOCX", "Failed to extract text from DOCX", retryable=False)
            pages_out.append(_build_page_result(1, ExtractionMethod.NATIVE_DOCX_XML, text, avg_confidence=100.0))

        elif ext == "doc":
            if cancel_event and cancel_event.is_set():
                return _cancelled(0, pages_out)
            rem = _remaining_budget()
            if rem <= 0.0:
                return _fail("JOB_TIMEOUT", "Processing exceeded time budget; partial output discarded.", retryable=True)
            _emit_progress("CONVERTING_DOC", 10)
            doc_path = os.path.join(tmp_dir, "input.doc")
            with open(doc_path, "wb") as f:
                f.write(data)
            pdf_path, err = convert_doc_to_pdf_isolated(
                doc_path,
                tmp_dir,
                timeout_sec=min(float(DEFAULT_CONVERT_TIMEOUT_SEC), rem),
                cancel_event=cancel_event,
            )
            if err == "CANCELLED":
                return _cancelled(0, pages_out)
            if err or not pdf_path:
                if err == "LIBREOFFICE_TIMEOUT" and _remaining_budget() <= 0.0:
                    return _fail("JOB_TIMEOUT", "Processing exceeded time budget; partial output discarded.", retryable=True)
                retryable = err == "LIBREOFFICE_TIMEOUT"
                return _fail(err or "DOC_CONVERSION_FAILED", "Unable to convert legacy .doc file", retryable=retryable)
            with open(pdf_path, "rb") as f:
                data = f.read()
            ext = "pdf"  # proceed via PDF pipeline

        if ext == "pdf":
            try:
                reader = PdfReader(io.BytesIO(data))
                if reader.is_encrypted:
                    return _fail("PASSWORD_PROTECTED_PDF", "Password-protected PDF is not supported", retryable=False)
                total = len(reader.pages)
                if total <= 0:
                    return _fail("EMPTY_PDF", "PDF contains no readable pages", retryable=False)
                if total > MAX_PAGES:
                    return _fail("PAGE_LIMIT_EXCEEDED", f"PDF exceeds {MAX_PAGES} page provisional limit", retryable=False, total_pages=total)
            except Exception:
                return _fail("CORRUPT_PDF", "Malformed or unreadable PDF file", retryable=False)

            pdf_path = os.path.join(tmp_dir, "input.pdf")
            with open(pdf_path, "wb") as f:
                f.write(data)

            for idx, pdf_page in enumerate(reader.pages, start=1):
                if cancel_event and cancel_event.is_set():
                    return _cancelled(total, pages_out)
                if (time.monotonic() - start) > deadline_sec:
                    return _fail("JOB_TIMEOUT", "Processing exceeded time budget; partial output discarded.", retryable=True, total_pages=total, pages=pages_out)

                native_text = (pdf_page.extract_text() or "").strip()
                if len(native_text) >= _MIN_NATIVE_TEXT_CHARS:
                    pages_out.append(_build_page_result(idx, ExtractionMethod.NATIVE_PDF_TEXT, native_text, avg_confidence=99.0))
                    _emit_progress("PAGE_DONE", _page_pct(idx, total, 1.0), idx, total, len(pages_out))
                else:
                    rem = _remaining_budget()
                    if rem <= 0.0:
                        return _fail("JOB_TIMEOUT", "Processing exceeded time budget; partial output discarded.", retryable=True, total_pages=total, pages=pages_out)
                    _emit_progress("RENDERING_PAGE", _page_pct(idx, total, 0.05), idx, total, len(pages_out))
                    png_prefix = os.path.join(tmp_dir, f"page_{idx}")
                    render_dpi, ocr_psm = select_ocr_profile(normalized_lang_hint)
                    try:
                        png_path = render_pdf_page_to_png(
                            pdf_path,
                            idx,
                            png_prefix,
                            dpi=render_dpi,
                            timeout_sec=min(float(DEFAULT_RENDER_TIMEOUT_SEC), rem),
                            cancel_event=cancel_event,
                        )
                    except JobCancelledError:
                        return _cancelled(total, pages_out)
                    except subprocess.TimeoutExpired:
                        if _remaining_budget() <= 0.0:
                            return _fail("JOB_TIMEOUT", "Processing exceeded time budget; partial output discarded.", retryable=True, total_pages=total, pages=pages_out)
                        return _fail("RENDER_TIMEOUT", f"PDF page {idx} rendering exceeded time limit; partial output discarded.", retryable=True, total_pages=total, pages=pages_out)
                    if not png_path:
                        doc_warnings.append("SCANNED_PDF_ENGINE_UNAVAILABLE")
                        pages_out.append(_build_page_result(
                            idx, ExtractionMethod.UNAVAILABLE, native_text,
                            warnings=["ENGINE_UNAVAILABLE:pdftoppm_or_tesseract_not_installed"],
                        ))
                        _emit_progress("PAGE_DONE", _page_pct(idx, total, 1.0), idx, total, len(pages_out))
                        continue
                    with Image.open(png_path) as img:
                        rem = _remaining_budget()
                        if rem <= 0.0:
                            return _fail("JOB_TIMEOUT", "Processing exceeded time budget; partial output discarded.", retryable=True, total_pages=total, pages=pages_out)
                        _emit_progress("ORIENTATION_DETECT", _page_pct(idx, total, 0.30), idx, total, len(pages_out))
                        try:
                            angle = detect_orientation_deg(
                                png_path,
                                timeout_sec=min(15.0, rem),
                                cancel_event=cancel_event,
                            )
                        except JobCancelledError:
                            return _cancelled(total, pages_out)
                        if angle in (90, 180, 270):
                            img = img.rotate(-angle, expand=True)
                            img.save(png_path)
                        pw, ph = img.size
                    rem = _remaining_budget()
                    if rem <= 0.0:
                        return _fail("JOB_TIMEOUT", "Processing exceeded time budget; partial output discarded.", retryable=True, total_pages=total, pages=pages_out)
                    _emit_progress("OCR_PAGE", _page_pct(idx, total, 0.50), idx, total, len(pages_out))
                    scripts_hint = detect_scripts(native_text)
                    langs = normalized_lang_hint or (resolve_tesseract_langs(scripts_hint) if scripts_hint else ALL_SIX_LANGS)
                    ocr_kwargs = {"langs": langs, "timeout_sec": min(float(DEFAULT_TESSERACT_TIMEOUT_SEC), rem), "cancel_event": cancel_event}
                    if ocr_psm is not None:
                        ocr_kwargs["psm"] = ocr_psm
                    ocr_text, blocks, avg_conf, ocr_warns = run_tesseract_ocr(png_path, pw, ph, **ocr_kwargs)
                    if "CANCELLED" in ocr_warns:
                        return _cancelled(total, pages_out)
                    if "TESSERACT_TIMEOUT" in ocr_warns and _remaining_budget() <= 0.0:
                        return _fail("JOB_TIMEOUT", "Processing exceeded time budget; partial output discarded.", retryable=True, total_pages=total, pages=pages_out)
                    pages_out.append(_build_page_result(
                        idx, ExtractionMethod.TESSERACT_OCR, ocr_text,
                        width_px=pw, height_px=ph, rotation_applied_deg=angle,
                        avg_confidence=avg_conf, blocks=blocks, warnings=ocr_warns, tess_langs=langs,
                    ))
                    _emit_progress("PAGE_DONE", _page_pct(idx, total, 1.0), idx, total, len(pages_out))

        elif ext in {"png", "jpg", "jpeg", "bmp", "tif", "tiff"}:
            try:
                img = Image.open(io.BytesIO(data))
            except Exception:
                return _fail("CORRUPT_IMAGE", "Malformed or unreadable image file", retryable=False)

            with img:
                total = int(getattr(img, "n_frames", 1))
                if total <= 0:
                    return _fail("EMPTY_IMAGE", "Image contains no readable frames", retryable=False)
                if total > MAX_PAGES:
                    return _fail("PAGE_LIMIT_EXCEEDED", f"Image exceeds {MAX_PAGES} page provisional limit", retryable=False, total_pages=total)

                active_langs = normalized_lang_hint or ALL_SIX_LANGS
                for idx in range(1, total + 1):
                    if cancel_event and cancel_event.is_set():
                        return _cancelled(total, pages_out)
                    if (time.monotonic() - start) > deadline_sec:
                        return _fail("JOB_TIMEOUT", "Processing exceeded time budget.", retryable=True, total_pages=total, pages=pages_out)

                    # Seek and immediately copy each frame so multi-page TIFF frames never alias each other
                    if total > 1:
                        img.seek(idx - 1)
                    frame_rgb = img.copy().convert("RGB")
                    fw, fh = frame_rgb.size
                    if fw <= 0 or fh <= 0 or fw > MAX_IMAGE_DIMENSION_PX or fh > MAX_IMAGE_DIMENSION_PX:
                        return _fail("IMAGE_DIMENSION_EXCEEDED", f"Image dimensions exceed {MAX_IMAGE_DIMENSION_PX}x{MAX_IMAGE_DIMENSION_PX}", retryable=False, total_pages=total, pages=pages_out)

                    frame_path = os.path.join(tmp_dir, f"frame_{idx}.png")
                    frame_rgb.save(frame_path, format="PNG")

                    rem = _remaining_budget()
                    if rem <= 0.0:
                        return _fail("JOB_TIMEOUT", "Processing exceeded time budget.", retryable=True, total_pages=total, pages=pages_out)
                    _emit_progress("ORIENTATION_DETECT", _page_pct(idx, total, 0.25), idx, total, len(pages_out))
                    try:
                        angle = detect_orientation_deg(
                            frame_path,
                            timeout_sec=min(15.0, rem),
                            cancel_event=cancel_event,
                        )
                    except JobCancelledError:
                        return _cancelled(total, pages_out)
                    if angle in (90, 180, 270):
                        frame_rgb = frame_rgb.rotate(-angle, expand=True)
                        frame_rgb.save(frame_path, format="PNG")
                        fw, fh = frame_rgb.size

                    rem = _remaining_budget()
                    if rem <= 0.0:
                        return _fail("JOB_TIMEOUT", "Processing exceeded time budget.", retryable=True, total_pages=total, pages=pages_out)
                    _emit_progress("OCR_PAGE", _page_pct(idx, total, 0.50), idx, total, len(pages_out))
                    _, ocr_psm = select_ocr_profile(normalized_lang_hint)
                    ocr_kwargs = {"langs": active_langs, "timeout_sec": min(float(DEFAULT_TESSERACT_TIMEOUT_SEC), rem), "cancel_event": cancel_event}
                    if ocr_psm is not None:
                        ocr_kwargs["psm"] = ocr_psm
                    ocr_text, blocks, avg_conf, ocr_warns = run_tesseract_ocr(frame_path, fw, fh, **ocr_kwargs)
                    if "CANCELLED" in ocr_warns:
                        return _cancelled(total, pages_out)
                    if "TESSERACT_TIMEOUT" in ocr_warns and _remaining_budget() <= 0.0:
                        return _fail("JOB_TIMEOUT", "Processing exceeded time budget.", retryable=True, total_pages=total, pages=pages_out)
                    method = ExtractionMethod.TESSERACT_OCR if not any(w.startswith("ENGINE_UNAVAILABLE") for w in ocr_warns) else ExtractionMethod.IMAGE_HEADER_ONLY
                    if method == ExtractionMethod.IMAGE_HEADER_ONLY and "IMAGE_OCR_ENGINE_UNAVAILABLE" not in doc_warnings:
                        doc_warnings.append("IMAGE_OCR_ENGINE_UNAVAILABLE")
                    pages_out.append(_build_page_result(
                        idx, method, ocr_text,
                        width_px=fw, height_px=fh, rotation_applied_deg=angle,
                        avg_confidence=avg_conf, blocks=blocks, warnings=ocr_warns, tess_langs=active_langs,
                    ))
                    _emit_progress("PAGE_DONE", _page_pct(idx, total, 1.0), idx, total, len(pages_out))

    _emit_progress("SAVING_RESULTS", 97, len(pages_out) if pages_out else None, len(pages_out) if pages_out else None, len(pages_out))
    elapsed = int((time.monotonic() - start) * 1000)
    log_safe_event("job_completed", doc_id=document_id, job_id=job_id, ext=ext, pages=len(pages_out), ms=elapsed)
    return DocumentOcrResult(
        document_id=document_id,
        job_id=job_id,
        status=JobStatus.COMPLETED,
        file_ext=ext,
        total_pages=len(pages_out),
        pages_processed=len(pages_out),
        processing_ms=elapsed,
        warnings=doc_warnings,
        pages=pages_out,
    )

