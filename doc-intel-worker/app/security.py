import hmac
import io
import logging
import os
import re
import shutil
import tempfile
import zipfile
from contextlib import contextmanager
from typing import Iterator

logger = logging.getLogger("doc_intel_worker")

MAX_FILE_BYTES = 20 * 1024 * 1024  # 20 MB provisional
MAX_PAGES = 40
MAX_IMAGE_DIMENSION_PX = 6000
MAX_DOCX_ENTRIES = 500
MAX_DOCX_UNCOMPRESSED_BYTES = 100 * 1024 * 1024

ALLOWED_EXTENSIONS = {"pdf", "doc", "docx", "jpg", "jpeg", "png", "bmp", "tif", "tiff"}

_SAFE_NAME_RE = re.compile(r"[^a-zA-Z0-9._-]")


class SecurityValidationError(ValueError):
    def __init__(self, code: str, message: str):
        super().__init__(message)
        self.code = code
        self.message = message


def verify_worker_token(provided_token: str | None) -> bool:
    """Constant-time verification of internal shared secret. Fails closed when unset."""
    expected = os.environ.get("DOC_INTEL_WORKER_TOKEN", "").strip()
    if not expected or not provided_token:
        return False
    return hmac.compare_digest(expected.encode("utf-8"), provided_token.strip().encode("utf-8"))


def sanitize_filename(raw: str | None) -> str:
    if not raw or not raw.strip():
        return "document"
    base = raw.replace("\\", "/").rsplit("/", 1)[-1].replace("\x00", "").strip()
    cleaned = _SAFE_NAME_RE.sub("_", base)
    if not cleaned or cleaned in {".", ".."}:
        return "document"
    return cleaned[-200:]


def extract_extension(filename: str) -> str:
    if "." not in filename:
        return ""
    ext = filename.rsplit(".", 1)[-1].lower()
    return ext


def validate_magic_bytes(data: bytes, ext: str) -> None:
    if ext not in ALLOWED_EXTENSIONS:
        raise SecurityValidationError("UNSUPPORTED_EXTENSION", f"Unsupported file extension: {ext}")
    if len(data) < 4:
        raise SecurityValidationError("CORRUPT_FILE", "File is empty or truncated")
    if len(data) > MAX_FILE_BYTES:
        raise SecurityValidationError("FILE_TOO_LARGE", "File exceeds 20 MB provisional limit")

    # Block executables and scripts regardless of extension
    if data[:2] == b"MZ" or data[:4] == b"\x7fELF" or data[:2] == b"#!":
        raise SecurityValidationError("BLOCKED_EXECUTABLE", "Executable or script signature blocked")

    signatures = {
        "pdf": lambda b: b[:4] == b"%PDF",
        "docx": lambda b: b[:4] == b"PK\x03\x04",
        "doc": lambda b: b[:4] == b"\xd0\xcf\x11\xe0",
        "png": lambda b: b[:4] == b"\x89PNG",
        "jpg": lambda b: b[:3] == b"\xff\xd8\xff",
        "jpeg": lambda b: b[:3] == b"\xff\xd8\xff",
        "bmp": lambda b: b[:2] == b"BM",
        "tif": lambda b: b[:4] in (b"II*\x00", b"MM\x00*"),
        "tiff": lambda b: b[:4] in (b"II*\x00", b"MM\x00*"),
    }
    if not signatures[ext](data):
        raise SecurityValidationError("MAGIC_MISMATCH", f"File signature does not match extension: {ext}")


def validate_docx_zip_safety(data: bytes) -> None:
    """Checks ZIP container structure and anti-zip-bomb limits without executing macros."""
    total_uncompressed = 0
    has_content_types = False
    try:
        with zipfile.ZipFile(io.BytesIO(data), "r") as zf:
            infos = zf.infolist()
            if len(infos) > MAX_DOCX_ENTRIES:
                raise SecurityValidationError("ZIP_TOO_MANY_ENTRIES", "DOCX exceeds max archive entries")
            for info in infos:
                name = info.filename
                if ".." in name or name.startswith("/") or name.startswith("\\"):
                    raise SecurityValidationError("ZIP_PATH_TRAVERSAL", "Unsafe path entry inside DOCX archive")
                if name == "[Content_Types].xml":
                    has_content_types = True
                if name.lower().endswith("vbaproject.bin"):
                    raise SecurityValidationError("MACRO_BLOCKED", "Macro-enabled DOCX content is blocked")
                total_uncompressed += max(0, info.file_size)
                if total_uncompressed > MAX_DOCX_UNCOMPRESSED_BYTES:
                    raise SecurityValidationError("ZIP_BOMB_BLOCKED", "DOCX uncompressed size exceeds safety cap")
    except SecurityValidationError:
        raise
    except Exception:
        raise SecurityValidationError("CORRUPT_DOCX", "Malformed DOCX archive")

    if not has_content_types:
        raise SecurityValidationError("INVALID_DOCX", "DOCX missing [Content_Types].xml")


def log_safe_event(event: str, **fields: object) -> None:
    """Metadata-only logger. Never pass raw OCR text, client names, IDs, or document bytes."""
    forbidden = {"text", "raw_text", "original_text", "content", "bytes", "name", "pan", "aadhaar", "token"}
    safe_parts = []
    for k, v in fields.items():
        if k.lower() in forbidden:
            continue
        safe_parts.append(f"{k}={v}")
    logger.info("doc_intel_worker event=%s %s", event, " ".join(safe_parts))


@contextmanager
def bounded_temp_dir(prefix: str = "di_work_") -> Iterator[str]:
    base = os.environ.get("DOC_INTEL_TMP_DIR") or None
    if base:
        os.makedirs(base, exist_ok=True)
    path = tempfile.mkdtemp(prefix=prefix, dir=base)
    try:
        yield path
    finally:
        shutil.rmtree(path, ignore_errors=True)

