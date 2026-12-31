import csv
import io
import os
import re
import shutil
import subprocess
import threading
import time
from typing import List, Optional, Tuple
from app.schemas import BoundingBox, TextBlock

DEFAULT_TESSERACT_TIMEOUT_SEC = int(os.environ.get("DOC_INTEL_TESS_TIMEOUT_SEC", "60"))
DEFAULT_CONVERT_TIMEOUT_SEC = int(os.environ.get("DOC_INTEL_CONVERT_TIMEOUT_SEC", "30"))
DEFAULT_RENDER_TIMEOUT_SEC = float(os.environ.get("DOC_INTEL_RENDER_TIMEOUT_SEC", "120.0"))
LOW_CONFIDENCE_THRESHOLD = 60.0
ALL_SIX_LANGS = "eng+hin+tel+tam+kan+mal"


class JobCancelledError(RuntimeError):
    """Raised when an active OCR/render subprocess is terminated due to job cancellation."""


def _terminate_proc(proc: subprocess.Popen) -> None:
    try:
        proc.terminate()
        try:
            proc.wait(timeout=2.0)
            return
        except subprocess.TimeoutExpired:
            pass
        proc.kill()
        proc.wait(timeout=2.0)
    except Exception:
        pass


def _run_cancellable(
    cmd: List[str],
    timeout_sec: float,
    cancel_event: Optional[threading.Event] = None,
    text_mode: bool = False,
) -> Tuple[int, str, str]:
    """Runs a subprocess with cooperative cancellation and strict deadline."""
    if cancel_event is not None and cancel_event.is_set():
        raise JobCancelledError("Cancelled before subprocess start")
    timeout_f = float(timeout_sec)
    if timeout_f <= 0.0:
        raise subprocess.TimeoutExpired(cmd=cmd, timeout=timeout_f)
    kwargs = {"stdout": subprocess.PIPE, "stderr": subprocess.PIPE}
    if text_mode:
        kwargs.update({"text": True, "encoding": "utf-8", "errors": "replace"})
    proc = subprocess.Popen(cmd, **kwargs)
    deadline = time.monotonic() + timeout_f
    try:
        while proc.poll() is None:
            if cancel_event is not None and cancel_event.is_set():
                _terminate_proc(proc)
                raise JobCancelledError("Cancelled during subprocess execution")
            if time.monotonic() >= deadline:
                _terminate_proc(proc)
                raise subprocess.TimeoutExpired(cmd=cmd, timeout=timeout_sec)
            time.sleep(0.15)
        out, err = proc.communicate(timeout=1.0)
        if not text_mode:
            out = (out or b"").decode("utf-8", errors="replace")
            err = (err or b"").decode("utf-8", errors="replace")
        return proc.returncode, out or "", err or ""
    except (JobCancelledError, subprocess.TimeoutExpired):
        raise
    except Exception:
        _terminate_proc(proc)
        raise


def get_tesseract_cmd() -> Optional[str]:
    return shutil.which(os.environ.get("TESSERACT_CMD", "tesseract"))


def get_pdftoppm_cmd() -> Optional[str]:
    return shutil.which(os.environ.get("PDFTOPPM_CMD", "pdftoppm"))


def get_soffice_cmd() -> Optional[str]:
    cmd = os.environ.get("SOFFICE_CMD", "soffice")
    return shutil.which(cmd) or shutil.which("libreoffice")


def engine_capabilities() -> dict:
    return {
        "tesseract_available": get_tesseract_cmd() is not None,
        "pdftoppm_available": get_pdftoppm_cmd() is not None,
        "libreoffice_available": get_soffice_cmd() is not None,
    }


def detect_orientation_deg(
    image_path: str,
    timeout_sec: float = 15.0,
    cancel_event: Optional[threading.Event] = None,
) -> int:
    """Runs Tesseract OSD to detect page rotation (0/90/180/270). Defaults to 0 on failure."""
    tess = get_tesseract_cmd()
    if not tess:
        return 0
    try:
        _, stdout, _ = _run_cancellable(
            [tess, image_path, "stdout", "--psm", "0"],
            timeout_sec=timeout_sec,
            cancel_event=cancel_event,
            text_mode=True,
        )
        m = re.search(r"Rotate:\s*(\d+)", stdout or "")
        if m:
            angle = int(m.group(1))
            if angle in (0, 90, 180, 270):
                return angle
    except JobCancelledError:
        raise
    except Exception:
        pass
    return 0


def normalize_bbox(left: int, top: int, width: int, height: int, page_w: int, page_h: int) -> BoundingBox:
    """Normalizes pixel box to [0.0, 1.0] with top-left origin (0,0)."""
    if page_w <= 0 or page_h <= 0:
        return BoundingBox(x0=0.0, y0=0.0, x1=0.0, y1=0.0)
    x0 = max(0.0, min(1.0, left / float(page_w)))
    y0 = max(0.0, min(1.0, top / float(page_h)))
    x1 = max(x0, min(1.0, (left + max(0, width)) / float(page_w)))
    y1 = max(y0, min(1.0, (top + max(0, height)) / float(page_h)))
    return BoundingBox(x0=round(x0, 5), y0=round(y0, 5), x1=round(x1, 5), y1=round(y1, 5))


def parse_tesseract_tsv(tsv_text: str, page_w: int, page_h: int) -> Tuple[str, List[TextBlock], Optional[float]]:
    blocks: List[TextBlock] = []
    words: List[str] = []
    confs: List[float] = []
    reader = csv.DictReader(io.StringIO(tsv_text), delimiter="\t")
    for row in reader:
        text = (row.get("text") or "").strip()
        if not text:
            continue
        try:
            conf = float(row.get("conf", "-1"))
            left = int(row.get("left", "0"))
            top = int(row.get("top", "0"))
            width = int(row.get("width", "0"))
            height = int(row.get("height", "0"))
        except ValueError:
            continue
        if conf < 0:
            continue
        words.append(text)
        confs.append(conf)
        blocks.append(TextBlock(
            text=text,
            confidence=round(max(0.0, min(100.0, conf)), 2),
            bbox=normalize_bbox(left, top, width, height, page_w, page_h),
        ))
    avg_conf = round(sum(confs) / len(confs), 2) if confs else None
    return " ".join(words), blocks, avg_conf


def select_ocr_profile(lang_hint: Optional[str]) -> Tuple[int, Optional[int]]:
    """
    Phase 7Y: returns (render_dpi, tesseract_psm) for explicit OCR language hints.
    - Explicit 'eng+tel' (either order) uses 250 DPI + PSM 4 (verified in Phase 7X).
    - All other hints and None preserve the existing 180 DPI + default Tesseract PSM.
    """
    if lang_hint:
        parts = {p.strip().lower() for p in lang_hint.split("+") if p.strip()}
        if parts == {"eng", "tel"}:
            return 250, 4
    return 180, None


def run_tesseract_ocr(
    image_path: str,
    page_w: int,
    page_h: int,
    langs: str = ALL_SIX_LANGS,
    timeout_sec: float = DEFAULT_TESSERACT_TIMEOUT_SEC,
    cancel_event: Optional[threading.Event] = None,
    psm: Optional[int] = None,
) -> Tuple[str, List[TextBlock], Optional[float], List[str]]:
    """Executes Tesseract 5 TSV OCR with strict timeout and cooperative cancellation."""
    tess = get_tesseract_cmd()
    if not tess:
        return "", [], None, ["ENGINE_UNAVAILABLE:tesseract_not_installed"]
    cmd = [tess, image_path, "stdout", "--oem", "1", "-l", langs]
    if psm is not None:
        cmd.extend(["--psm", str(psm)])
    cmd.append("tsv")
    try:
        rc, stdout, _ = _run_cancellable(
            cmd,
            timeout_sec=timeout_sec,
            cancel_event=cancel_event,
            text_mode=True,
        )
        if rc != 0:
            return "", [], None, [f"TESSERACT_FAILED:exit_{rc}"]
        text, blocks, avg_conf = parse_tesseract_tsv(stdout or "", page_w, page_h)
        warnings: List[str] = []
        if avg_conf is not None and avg_conf < LOW_CONFIDENCE_THRESHOLD:
            warnings.append("LOW_CONFIDENCE_MANUAL_REVIEW_REQUIRED")
        return text, blocks, avg_conf, warnings
    except JobCancelledError:
        return "", [], None, ["CANCELLED"]
    except subprocess.TimeoutExpired:
        return "", [], None, ["TESSERACT_TIMEOUT"]


def render_pdf_page_to_png(
    pdf_path: str,
    page_num: int,
    out_prefix: str,
    dpi: int = 180,
    timeout_sec: float = DEFAULT_RENDER_TIMEOUT_SEC,
    cancel_event: Optional[threading.Event] = None,
) -> Optional[str]:
    pdftoppm = get_pdftoppm_cmd()
    if not pdftoppm:
        return None
    try:
        rc, _, _ = _run_cancellable(
            [pdftoppm, "-png", "-r", str(dpi), "-f", str(page_num), "-l", str(page_num), "-singlefile", pdf_path, out_prefix],
            timeout_sec=timeout_sec,
            cancel_event=cancel_event,
            text_mode=False,
        )
        png_path = f"{out_prefix}.png"
        if rc == 0 and os.path.exists(png_path):
            return png_path
    except (JobCancelledError, subprocess.TimeoutExpired):
        raise
    except Exception:
        return None
    return None


def convert_doc_to_pdf_isolated(
    doc_path: str,
    out_dir: str,
    timeout_sec: float = DEFAULT_CONVERT_TIMEOUT_SEC,
    cancel_event: Optional[threading.Event] = None,
) -> Tuple[Optional[str], Optional[str]]:
    """Isolated headless LibreOffice .doc -> .pdf conversion with macros and external links disabled."""
    soffice = get_soffice_cmd()
    if not soffice:
        return None, "ENGINE_UNAVAILABLE:libreoffice_not_installed"
    profile_dir = os.path.join(out_dir, "lo_profile")
    os.makedirs(profile_dir, exist_ok=True)
    try:
        rc, _, _ = _run_cancellable(
            [
                soffice,
                "--headless",
                "--norestore",
                "--nolockcheck",
                "--nodefault",
                "--nofirststartwizard",
                f"-env:UserInstallation=file://{profile_dir}",
                "--convert-to", "pdf",
                "--outdir", out_dir,
                doc_path,
            ],
            timeout_sec=timeout_sec,
            cancel_event=cancel_event,
            text_mode=False,
        )
        if rc != 0:
            return None, f"LIBREOFFICE_FAILED:exit_{rc}"
        base = os.path.splitext(os.path.basename(doc_path))[0]
        pdf_path = os.path.join(out_dir, f"{base}.pdf")
        if os.path.exists(pdf_path):
            return pdf_path, None
        return None, "LIBREOFFICE_NO_OUTPUT"
    except JobCancelledError:
        return None, "CANCELLED"
    except subprocess.TimeoutExpired:
        return None, "LIBREOFFICE_TIMEOUT"

