import io
import os
import threading
import time
import tracemalloc
import unittest
import zipfile
from unittest import mock

from fastapi.testclient import TestClient
from PIL import Image
from pypdf import PdfWriter

from app.main import app
from app.ocr_engine import normalize_bbox, parse_tesseract_tsv
from app.processor import process_document_bytes
from app.schemas import ExtractionMethod, JobStatus, TranslationStatus
from app.scripts_and_dict import (
    apply_bilingual_dictionary,
    detect_scripts,
    extract_protected_tokens,
    resolve_tesseract_langs,
)
from app.security import log_safe_event


def _make_minimal_pdf_with_text(pages_text: list[str], password: str | None = None) -> bytes:
    """Builds a real PDF with embedded Helvetica text streams (no external font deps)."""
    writer = PdfWriter()
    for text in pages_text:
        page = writer.add_blank_page(width=612, height=792)
        escaped = text.replace("\\", "\\\\").replace("(", "\\(").replace(")", "\\)")
        stream = f"BT /F1 12 Tf 72 720 Td ({escaped}) Tj ET".encode("latin-1", errors="replace")
        from pypdf.generic import (
            DecodedStreamObject,
            DictionaryObject,
            NameObject,
        )
        font = DictionaryObject({
            NameObject("/Type"): NameObject("/Font"),
            NameObject("/Subtype"): NameObject("/Type1"),
            NameObject("/BaseFont"): NameObject("/Helvetica"),
        })
        resources = DictionaryObject({
            NameObject("/Font"): DictionaryObject({NameObject("/F1"): writer._add_object(font)})
        })
        page[NameObject("/Resources")] = resources
        content = DecodedStreamObject()
        content.set_data(stream)
        page[NameObject("/Contents")] = writer._add_object(content)
    if password:
        writer.encrypt(password)
    buf = io.BytesIO()
    writer.write(buf)
    return buf.getvalue()


def _make_docx(body_xml: str, extra_entries: dict[str, bytes] | None = None, include_content_types: bool = True) -> bytes:
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        if include_content_types:
            zf.writestr("[Content_Types].xml", "<Types xmlns='http://schemas.openxmlformats.org/package/2006/content-types'/>")
        zf.writestr("word/document.xml", body_xml)
        for name, content in (extra_entries or {}).items():
            zf.writestr(name, content)
    return buf.getvalue()


def _make_image(fmt: str, w: int = 200, h: int = 120) -> bytes:
    buf = io.BytesIO()
    Image.new("RGB", (w, h), (255, 255, 255)).save(buf, format=fmt)
    return buf.getvalue()


def _make_multipage_tiff(pages: int = 3) -> bytes:
    frames = [Image.new("RGB", (200, 120), (240, 240, 240)) for _ in range(pages)]
    buf = io.BytesIO()
    frames[0].save(buf, format="TIFF", save_all=True, append_images=frames[1:])
    return buf.getvalue()


class DocIntelWorkerTests(unittest.TestCase):
    def test_six_language_script_detection_and_lang_resolution(self):
        samples = {
            "latin": "Sale Deed Sy.No. 45/2A Area 2400 Sq.Ft",
            "devanagari": "सर्वे संख्या 45/2A विक्रय पत्र मालिक",
            "telugu": "సర్వే నంబర్ 45/2A విక్రయ దస్తావేజు యజమాని",
            "tamil": "சர்வே எண் 45/2A விற்பனை பத்திரம் உரிமையாளர்",
            "kannada": "ಸರ್ವೇ ನಂಬರ್ 45/2A ಮಾರಾಟ ಪತ್ರ ಮಾಲೀಕ",
            "malayalam": "സർവേ നമ്പർ 45/2A വിൽപ്പന ആധാരം ഉടമ",
        }
        for expected_script, text in samples.items():
            scripts = detect_scripts(text)
            self.assertIn(expected_script, scripts, f"Missing {expected_script} in {scripts}")
            tess = resolve_tesseract_langs(scripts)
            self.assertIn("eng", tess)

    def test_bilingual_dictionary_preserves_protected_tokens_and_flags_untranslated_prose(self):
        telugu_sample = "సర్వే నంబర్ 102/B విస్తీర్ణం 2400 చదరపు అడుగులు మార్కెట్ విలువ ₹9,50,00,000 తేదీ 14/08/2023 మరియు అదనపు వివరాలు"
        scripts = detect_scripts(telugu_sample)
        eng, status, matched, protected = apply_bilingual_dictionary(telugu_sample, scripts)
        self.assertEqual(status, TranslationStatus.UNTRANSLATED_MANUAL_REVIEW_REQUIRED)
        self.assertIsNotNone(eng)
        self.assertTrue(len(matched) >= 3)
        self.assertIn("₹9,50,00,000", protected)
        self.assertIn("14/08/2023", protected)
        self.assertIn("₹9,50,00,000", eng)
        self.assertIn("14/08/2023", eng)

        # Pure known terms -> DICT_PARTIAL
        only_terms = "సర్వే నంబర్ యజమాని"
        eng2, status2, matched2, _ = apply_bilingual_dictionary(only_terms, detect_scripts(only_terms))
        self.assertEqual(status2, TranslationStatus.DICT_PARTIAL)
        self.assertIn("Survey No", eng2)

        # Protected token extraction across units & deed numbers
        toks = extract_protected_tokens("Doc.No. 1234/2023, Sy.No. 88/A, 3.5 acres, Rs. 45,00,000 on 2024-01-15")
        self.assertTrue(any("1234/2023" in t for t in toks))
        self.assertTrue(any("3.5 acres" in t for t in toks))

    def test_text_pdf_native_extraction_and_benchmark(self):
        pages = [
            f"Sale Deed Doc.No. {1000+i}/2023 Sy.No. 45/{i} Owner Synthetic Name Area 2400 Sq.Ft Market Value Rs. 9500000"
            for i in range(1, 11)
        ]
        pdf_bytes = _make_minimal_pdf_with_text(pages)

        tracemalloc.start()
        t0 = time.monotonic()
        res = process_document_bytes(pdf_bytes, "synthetic_10p.pdf", document_id="doc-1", job_id="job-1")
        elapsed_ms = (time.monotonic() - t0) * 1000
        _, peak_bytes = tracemalloc.get_traced_memory()
        tracemalloc.stop()

        print(f"BENCH_10P_PDF: ms={elapsed_ms:.1f} peak_mem_mb={peak_bytes / (1024*1024):.2f} size_kb={len(pdf_bytes)/1024:.1f}")
        self.assertEqual(res.status, JobStatus.COMPLETED)
        self.assertEqual(res.total_pages, 10)
        self.assertEqual(res.pages_processed, 10)
        self.assertEqual(res.pages[0].extraction_method, ExtractionMethod.NATIVE_PDF_TEXT)
        self.assertIn("1001/2023", res.pages[0].original_text)
        self.assertEqual(res.pages[0].translation_status, TranslationStatus.ENGLISH_ORIGINAL)

    def test_password_protected_corrupt_overpage_and_executable_rejected(self):
        enc_pdf = _make_minimal_pdf_with_text(["Secret content 12345678901234567890"], password="secret")
        res_enc = process_document_bytes(enc_pdf, "locked.pdf")
        self.assertEqual(res_enc.status, JobStatus.FAILED)
        self.assertEqual(res_enc.error_code, "PASSWORD_PROTECTED_PDF")

        res_bad = process_document_bytes(b"%PDF-1.4\ncorrupt", "bad.pdf")
        self.assertEqual(res_bad.status, JobStatus.FAILED)
        self.assertEqual(res_bad.error_code, "CORRUPT_PDF")

        big_pdf = _make_minimal_pdf_with_text([f"Page {i} text content enough chars here" for i in range(41)])
        res_big = process_document_bytes(big_pdf, "big.pdf")
        self.assertEqual(res_big.status, JobStatus.FAILED)
        self.assertEqual(res_big.error_code, "PAGE_LIMIT_EXCEEDED")

        res_exe = process_document_bytes(b"MZ\x90\x00\x03\x00", "fake.pdf")
        self.assertEqual(res_exe.status, JobStatus.FAILED)
        self.assertEqual(res_exe.error_code, "BLOCKED_EXECUTABLE")

    def test_docx_native_extraction_and_security_rejections(self):
        xml = """<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
        <w:body><w:p><w:r><w:t>Property Owner: Synthetic Corp</w:t></w:r></w:p>
        <w:p><w:r><w:t>Sy.No. 55/1 Area 1500 sq.yd</w:t></w:r></w:p></w:body></w:document>"""
        docx = _make_docx(xml)
        res = process_document_bytes(docx, "deed.docx")
        self.assertEqual(res.status, JobStatus.COMPLETED)
        self.assertEqual(res.pages[0].extraction_method, ExtractionMethod.NATIVE_DOCX_XML)
        self.assertIn("Sy.No. 55/1", res.pages[0].original_text)

        # Missing [Content_Types].xml
        res_fake = process_document_bytes(_make_docx(xml, include_content_types=False), "fake.docx")
        self.assertEqual(res_fake.error_code, "INVALID_DOCX")

        # Macro blocked
        res_macro = process_document_bytes(_make_docx(xml, extra_entries={"word/vbaProject.bin": b"macro"}), "m.docx")
        self.assertEqual(res_macro.error_code, "MACRO_BLOCKED")

        # Zip traversal blocked
        res_trav = process_document_bytes(_make_docx(xml, extra_entries={"../evil.xml": b"x"}), "t.docx")
        self.assertEqual(res_trav.error_code, "ZIP_PATH_TRAVERSAL")

        # XXE blocked
        xxe_xml = '<!DOCTYPE foo [<!ENTITY xxe "bad">]><w:document/>'
        res_xxe = process_document_bytes(_make_docx(xxe_xml), "x.docx")
        self.assertEqual(res_xxe.error_code, "XXE_BLOCKED")

    def test_multipage_tiff_and_images_and_missing_tesseract_disclosure(self):
        tiff_bytes = _make_multipage_tiff(pages=5)
        tracemalloc.start()
        t0 = time.monotonic()
        res_tiff = process_document_bytes(tiff_bytes, "scan.tiff")
        elapsed_ms = (time.monotonic() - t0) * 1000
        _, peak_bytes = tracemalloc.get_traced_memory()
        tracemalloc.stop()
        print(f"BENCH_5P_TIFF: ms={elapsed_ms:.1f} peak_mem_mb={peak_bytes / (1024*1024):.2f} size_kb={len(tiff_bytes)/1024:.1f}")

        self.assertEqual(res_tiff.status, JobStatus.COMPLETED)
        self.assertEqual(res_tiff.total_pages, 5)
        for fmt, ext in (("PNG", "png"), ("JPEG", "jpg"), ("BMP", "bmp")):
            r = process_document_bytes(_make_image(fmt), f"img.{ext}")
            self.assertEqual(r.status, JobStatus.COMPLETED)
            self.assertEqual(r.pages[0].width_px, 200)
            self.assertEqual(r.pages[0].height_px, 120)

    def test_doc_graceful_when_libreoffice_missing(self):
        with mock.patch("app.ocr_engine.get_soffice_cmd", return_value=None):
            res = process_document_bytes(b"\xd0\xcf\x11\xe0\xa1\xb1\x1a\xe1", "legacy.doc")
            self.assertEqual(res.status, JobStatus.FAILED)
            self.assertEqual(res.error_code, "ENGINE_UNAVAILABLE:libreoffice_not_installed")

    def test_tesseract_tsv_normalized_bbox_and_low_confidence_handwriting_flag(self):
        tsv = (
            "level\tpage_num\tblock_num\tpar_num\tline_num\tword_num\tleft\ttop\twidth\theight\tconf\ttext\n"
            "5\t1\t1\t1\t1\t1\t100\t200\t400\t50\t42.5\thandwritten\n"
            "5\t1\t1\t1\t1\t2\t550\t200\t600\t50\t48.0\tnotes\n"
        )
        text, blocks, avg_conf = parse_tesseract_tsv(tsv, page_w=1000, page_h=1000)
        self.assertEqual(text, "handwritten notes")
        self.assertAlmostEqual(avg_conf, 45.25, places=2)
        self.assertEqual(blocks[0].bbox.x0, 0.1)
        self.assertEqual(blocks[0].bbox.y0, 0.2)
        self.assertEqual(blocks[0].bbox.x1, 0.5)
        self.assertEqual(blocks[1].bbox.x1, 1.0)  # clamped cleanly to 1.0
        clamped = normalize_bbox(-10, -5, 5000, 5000, 1000, 1000)
        self.assertEqual((clamped.x0, clamped.y0, clamped.x1, clamped.y1), (0.0, 0.0, 1.0, 1.0))

    def test_cancellation_and_timeout_never_mark_completed(self):
        pdf = _make_minimal_pdf_with_text([f"Page {i} enough native text content for extraction" for i in range(5)])
        cancel = threading.Event()
        cancel.set()
        res_cancel = process_document_bytes(pdf, "cancel.pdf", cancel_event=cancel)
        self.assertEqual(res_cancel.status, JobStatus.CANCELLED)
        self.assertTrue(res_cancel.retryable)

        res_timeout = process_document_bytes(pdf, "slow.pdf", deadline_sec=-1.0)
        self.assertEqual(res_timeout.status, JobStatus.FAILED)
        self.assertEqual(res_timeout.error_code, "JOB_TIMEOUT")
        self.assertTrue(res_timeout.retryable)

    def test_http_endpoint_requires_worker_token(self):
        client = TestClient(app)
        health = client.get("/health")
        self.assertEqual(health.status_code, 200)
        self.assertEqual(health.json()["concurrency_limit"], 1)

        pdf = _make_minimal_pdf_with_text(["Property Deed Text Native Content Sample 12345"])
        with mock.patch.dict(os.environ, {"DOC_INTEL_WORKER_TOKEN": "test-internal-secret"}):
            unauth = client.post("/internal/v1/process", files={"file": ("a.pdf", pdf, "application/pdf")})
            self.assertEqual(unauth.status_code, 401)
            ok = client.post(
                "/internal/v1/process",
                headers={"X-Worker-Token": "test-internal-secret"},
                files={"file": ("a.pdf", pdf, "application/pdf")},
                data={"document_id": "d1", "job_id": "j1"},
            )
            self.assertEqual(ok.status_code, 200)
            self.assertEqual(ok.json()["status"], "COMPLETED")
            self.assertEqual(ok.json()["schema_version"], "1.0")

    def test_non_pii_logger_filters_sensitive_fields(self):
        with self.assertLogs("doc_intel_worker", level="INFO") as cm:
            log_safe_event("test_evt", doc_id="1", text="SECRET_OCR", raw_text="PAN_ABCDE1234F", name="Alice", token="tok")
        joined = "\n".join(cm.output)
        self.assertIn("doc_id=1", joined)
        self.assertNotIn("SECRET_OCR", joined)
        self.assertNotIn("PAN_ABCDE1234F", joined)
        self.assertNotIn("Alice", joined)
        self.assertNotIn("tok", joined)

    def test_multipage_tiff_preserves_distinct_frames_in_order(self):
        colors = [(255, 0, 0), (0, 255, 0), (0, 0, 255)]
        frames = [Image.new("RGB", (120, 80), c) for c in colors]
        buf = io.BytesIO()
        frames[0].save(buf, format="TIFF", save_all=True, append_images=frames[1:])
        observed_pixels = []

        def fake_ocr(image_path, page_w, page_h, langs="eng", timeout_sec=None, cancel_event=None):
            with Image.open(image_path) as im:
                px = im.getpixel((10, 10))
                observed_pixels.append(px)
            idx = len(observed_pixels)
            return f"Page {idx} unique", [], 95.0, []

        with mock.patch("app.processor.detect_orientation_deg", return_value=0), \
             mock.patch("app.processor.run_tesseract_ocr", side_effect=fake_ocr):
            res = process_document_bytes(buf.getvalue(), "distinct_3p.tiff")

        self.assertEqual(res.status, JobStatus.COMPLETED)
        self.assertEqual(res.pages_processed, 3)
        self.assertEqual(observed_pixels, colors, "Each TIFF frame must be copied before advancing iterator")
        self.assertEqual([p.original_text for p in res.pages], ["Page 1 unique", "Page 2 unique", "Page 3 unique"])
        self.assertEqual([p.page_number for p in res.pages], [1, 2, 3])

    def test_lang_hint_validation_and_http_error(self):
        from app.scripts_and_dict import validate_lang_hint
        self.assertIsNone(validate_lang_hint(None))
        self.assertIsNone(validate_lang_hint("   "))
        self.assertEqual(validate_lang_hint("ENG+tel+eng"), "eng+tel")
        self.assertEqual(validate_lang_hint("hin"), "hin")
        for bad in ("fra", "eng+xyz", "eng+", "+tel"):
            with self.assertRaises(ValueError):
                validate_lang_hint(bad)

        res_bad = process_document_bytes(b"%PDF-1.4\n", "a.pdf", lang_hint="eng+invalid")
        self.assertEqual(res_bad.status, JobStatus.FAILED)
        self.assertEqual(res_bad.error_code, "INVALID_LANG_HINT")

        client = TestClient(app)
        with mock.patch.dict(os.environ, {"DOC_INTEL_WORKER_TOKEN": "test-internal-secret"}):
            resp = client.post(
                "/internal/v1/process",
                headers={"X-Worker-Token": "test-internal-secret"},
                files={"file": ("a.pdf", b"%PDF-1.4", "application/pdf")},
                data={"lang_hint": "eng+unknown"},
            )
            self.assertEqual(resp.status_code, 400)

    def test_cancel_endpoint_auth_and_job_matching(self):
        import app.main as worker_main
        import threading
        client = TestClient(app)
        with mock.patch.dict(os.environ, {"DOC_INTEL_WORKER_TOKEN": "test-internal-secret"}):
            # Missing/wrong token rejected
            self.assertEqual(client.post("/internal/v1/cancel/42").status_code, 401)
            self.assertEqual(client.post("/internal/v1/cancel/42", headers={"X-Worker-Token": "wrong"}).status_code, 401)

            # Simulate active job 42
            ev = threading.Event()
            with worker_main._ACTIVE_LOCK:
                worker_main._ACTIVE_JOB_ID = "42"
                worker_main._ACTIVE_CANCEL_EVENT = ev
            try:
                # Wrong job ID never sets event
                wrong = client.post("/internal/v1/cancel/99", headers={"X-Worker-Token": "test-internal-secret"})
                self.assertEqual(wrong.status_code, 200)
                self.assertFalse(wrong.json()["cancelled"])
                self.assertFalse(ev.is_set())

                # Matching job ID sets cancel event
                ok = client.post("/internal/v1/cancel/42", headers={"X-Worker-Token": "test-internal-secret"})
                self.assertEqual(ok.status_code, 200)
                self.assertTrue(ok.json()["cancelled"])
                self.assertTrue(ev.is_set())
            finally:
                with worker_main._ACTIVE_LOCK:
                    worker_main._ACTIVE_JOB_ID = None
                    worker_main._ACTIVE_CANCEL_EVENT = None

    def test_doc_conversion_forwards_cancel_and_timeout(self):
        doc_bytes = b"\xd0\xcf\x11\xe0\xa1\xb1\x1a\xe1"
        captured = {}

        def fake_convert(doc_path, out_dir, timeout_sec=30.0, cancel_event=None):
            captured["timeout_sec"] = timeout_sec
            captured["cancel_event"] = cancel_event
            return None, "CANCELLED"

        ev = threading.Event()
        with mock.patch("app.processor.convert_doc_to_pdf_isolated", side_effect=fake_convert):
            res = process_document_bytes(doc_bytes, "legacy.doc", deadline_sec=12.5, cancel_event=ev)
        self.assertEqual(res.status, JobStatus.CANCELLED)
        self.assertIs(captured["cancel_event"], ev)
        self.assertGreater(captured["timeout_sec"], 0.0)
        self.assertLessEqual(captured["timeout_sec"], 12.5)

        # Exhausted budget rejects BEFORE calling LibreOffice
        with mock.patch("app.processor.convert_doc_to_pdf_isolated") as mock_conv:
            res_exp = process_document_bytes(doc_bytes, "legacy.doc", deadline_sec=0.0, cancel_event=ev)
        self.assertEqual(res_exp.status, JobStatus.FAILED)
        self.assertEqual(res_exp.error_code, "JOB_TIMEOUT")
        mock_conv.assert_not_called()

    def test_remaining_deadline_boundary_never_extends_budget(self):
        import subprocess
        import sys
        from app.ocr_engine import _run_cancellable

        # Zero / negative budget never spawns a subprocess
        with mock.patch("app.ocr_engine.subprocess.Popen") as mock_popen:
            with self.assertRaises(subprocess.TimeoutExpired):
                _run_cancellable([sys.executable, "-c", "pass"], timeout_sec=0.0)
            with self.assertRaises(subprocess.TimeoutExpired):
                _run_cancellable([sys.executable, "-c", "pass"], timeout_sec=-0.2)
        mock_popen.assert_not_called()

        # Sub-0.5s timeout is honored strictly (no min 0.5s/1s extension)
        t0 = time.monotonic()
        with self.assertRaises(subprocess.TimeoutExpired):
            _run_cancellable([sys.executable, "-c", "import time; time.sleep(5)"], timeout_sec=0.2)
        elapsed = time.monotonic() - t0
        self.assertLess(elapsed, 0.45, f"Sub-0.5s budget was extended: elapsed={elapsed:.3f}s")

    @staticmethod
    def _is_pid_alive(pid: int) -> bool:
        if os.name == "nt":
            import ctypes
            PROCESS_QUERY_LIMITED_INFORMATION = 0x1000
            STILL_ACTIVE = 259
            kernel32 = ctypes.windll.kernel32
            handle = kernel32.OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, False, int(pid))
            if not handle:
                return False
            try:
                exit_code = ctypes.c_ulong()
                if kernel32.GetExitCodeProcess(handle, ctypes.byref(exit_code)):
                    return exit_code.value == STILL_ACTIVE
                return False
            finally:
                kernel32.CloseHandle(handle)
        try:
            os.kill(pid, 0)
            return True
        except OSError:
            return False

    def _run_cancellable_sleeper(self, cancel_event, timeout_sec: float = 10.0, pid_file: str = ""):
        import sys
        from app.ocr_engine import _run_cancellable

        script = (
            "import os, time; "
            f"open({pid_file!r}, 'w').write(str(os.getpid())) if {bool(pid_file)} else None; "
            "time.sleep(30)"
        )
        return _run_cancellable([sys.executable, "-c", script], timeout_sec=timeout_sec, cancel_event=cancel_event)

    def test_real_subprocess_cancel_and_timeout_terminate_pid_and_release_semaphore(self):
        import tempfile
        import app.main as worker_main
        from app.ocr_engine import JobCancelledError
        from app.security import bounded_temp_dir

        # 1. Direct real subprocess cancel kills PID and bounded_temp_dir cleans up
        with tempfile.TemporaryDirectory() as outer:
            pid_file = os.path.join(outer, "child.pid")
            ev = threading.Event()
            seen_tmp = []

            def worker_fn():
                with bounded_temp_dir() as td:
                    seen_tmp.append(td)
                    with self.assertRaises(JobCancelledError):
                        self._run_cancellable_sleeper(ev, timeout_sec=10.0, pid_file=pid_file)

            t = threading.Thread(target=worker_fn)
            t.start()
            for _ in range(50):
                if os.path.exists(pid_file) and open(pid_file).read().strip():
                    break
                time.sleep(0.05)
            pid = int(open(pid_file).read().strip())
            self.assertTrue(self._is_pid_alive(pid))
            ev.set()
            t.join(timeout=5.0)
            self.assertFalse(t.is_alive())
            self.assertFalse(self._is_pid_alive(pid), f"Child PID {pid} survived cancellation")
            self.assertTrue(seen_tmp and not os.path.exists(seen_tmp[0]), "Temp dir was not cleaned up")

        # 2. HTTP /internal/v1/cancel kills active child PID, releases semaphore, and next job succeeds
        with tempfile.TemporaryDirectory() as outer:
            pid_file = os.path.join(outer, "http_child.pid")
            started = threading.Event()
            client = TestClient(app)

            def sleeper_ocr(image_path, page_w, page_h, langs="eng", timeout_sec=60.0, cancel_event=None):
                started.set()
                try:
                    self._run_cancellable_sleeper(cancel_event, timeout_sec=timeout_sec, pid_file=pid_file)
                    return "SHOULD_NOT_COMPLETE", [], 99.0, []
                except JobCancelledError:
                    return "", [], None, ["CANCELLED"]

            img_bytes = _make_image("PNG")
            pdf_bytes = _make_minimal_pdf_with_text(["Next job native text content after cancel 12345"])
            result_holder = {}

            def run_active():
                result_holder["resp"] = client.post(
                    "/internal/v1/process",
                    headers={"X-Worker-Token": "test-internal-secret"},
                    files={"file": ("scan.png", img_bytes, "image/png")},
                    data={"document_id": "d77", "job_id": "77"},
                )

            with mock.patch.dict(os.environ, {"DOC_INTEL_WORKER_TOKEN": "test-internal-secret"}):
                with mock.patch("app.processor.detect_orientation_deg", return_value=0), \
                     mock.patch("app.processor.run_tesseract_ocr", side_effect=sleeper_ocr):
                    th = threading.Thread(target=run_active)
                    th.start()
                    self.assertTrue(started.wait(timeout=5.0))
                    for _ in range(50):
                        if os.path.exists(pid_file) and open(pid_file).read().strip():
                            break
                        time.sleep(0.05)
                    pid = int(open(pid_file).read().strip())
                    self.assertTrue(self._is_pid_alive(pid))

                    cancel_resp = client.post(
                        "/internal/v1/cancel/77",
                        headers={"X-Worker-Token": "test-internal-secret"},
                    )
                    self.assertEqual(cancel_resp.status_code, 200)
                    self.assertTrue(cancel_resp.json()["cancelled"])
                    th.join(timeout=6.0)
                    self.assertFalse(th.is_alive())

                self.assertFalse(self._is_pid_alive(pid), f"HTTP-cancelled PID {pid} still alive")
                self.assertEqual(result_holder["resp"].status_code, 200)
                self.assertEqual(result_holder["resp"].json()["status"], "CANCELLED")
                self.assertFalse(worker_main._JOB_SEMAPHORE.locked(), "Semaphore leaked after cancel")

                # Subsequent job completes cleanly
                next_resp = client.post(
                    "/internal/v1/process",
                    headers={"X-Worker-Token": "test-internal-secret"},
                    files={"file": ("next.pdf", pdf_bytes, "application/pdf")},
                    data={"document_id": "d78", "job_id": "78"},
                )
                self.assertEqual(next_resp.status_code, 200)
                self.assertEqual(next_resp.json()["status"], "COMPLETED")
                self.assertFalse(worker_main._JOB_SEMAPHORE.locked())

    def test_render_timeout_distinct_from_job_timeout(self):
        import subprocess
        from app.ocr_engine import DEFAULT_RENDER_TIMEOUT_SEC

        self.assertGreaterEqual(DEFAULT_RENDER_TIMEOUT_SEC, 120.0)
        # Blank-page PDF forces scanned path -> render_pdf_page_to_png
        writer = PdfWriter()
        writer.add_blank_page(width=612, height=792)
        buf = io.BytesIO()
        writer.write(buf)
        blank_pdf = buf.getvalue()

        with mock.patch("app.processor.render_pdf_page_to_png", side_effect=subprocess.TimeoutExpired(cmd="pdftoppm", timeout=1.0)):
            res = process_document_bytes(blank_pdf, "scan.pdf", deadline_sec=240.0)
        self.assertEqual(res.status, JobStatus.FAILED)
        self.assertEqual(res.error_code, "RENDER_TIMEOUT")
        self.assertTrue(res.retryable)

    def test_progress_endpoint_auth_monotonic_and_job_isolation(self):
        import app.main as worker_main

        client = TestClient(app)
        with mock.patch.dict(os.environ, {"DOC_INTEL_WORKER_TOKEN": "test-internal-secret"}):
            # Missing / invalid token rejected
            self.assertEqual(client.get("/internal/v1/progress/55").status_code, 401)
            self.assertEqual(client.get("/internal/v1/progress/55", headers={"X-Worker-Token": "bad"}).status_code, 401)

            # Idle returns active: false
            idle = client.get("/internal/v1/progress/55", headers={"X-Worker-Token": "test-internal-secret"})
            self.assertEqual(idle.status_code, 200)
            self.assertFalse(idle.json()["active"])

            with worker_main._ACTIVE_LOCK:
                worker_main._ACTIVE_JOB_ID = "55"
                worker_main._ACTIVE_PROGRESS = None
            try:
                worker_main._update_active_progress("55", "RENDERING_PAGE", 20, current_page=1, total_pages=5, completed_pages=0)
                worker_main._update_active_progress("55", "OCR_PAGE", 10, current_page=1, total_pages=5, completed_pages=0)  # attempt to regress
                worker_main._update_active_progress("55", "SAVING_RESULTS", 100, current_page=5, total_pages=5, completed_pages=5)  # clamped <=97

                # Wrong job never sees active progress
                wrong = client.get("/internal/v1/progress/99", headers={"X-Worker-Token": "test-internal-secret"})
                self.assertFalse(wrong.json()["active"])

                ok = client.get("/internal/v1/progress/55", headers={"X-Worker-Token": "test-internal-secret"}).json()
                self.assertTrue(ok["active"])
                self.assertEqual(ok["job_id"], "55")
                self.assertEqual(ok["percent"], 97)  # Never 100% before DB persistence
                self.assertNotIn("text", ok)
            finally:
                with worker_main._ACTIVE_LOCK:
                    worker_main._ACTIVE_JOB_ID = None
                    worker_main._ACTIVE_PROGRESS = None


if __name__ == "__main__":
    unittest.main()

