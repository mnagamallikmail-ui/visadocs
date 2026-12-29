import asyncio
import os
import threading
import time
from typing import Optional

from fastapi import FastAPI, File, Form, Header, HTTPException, UploadFile

from app.ocr_engine import engine_capabilities
from app.processor import process_document_bytes
from app.schemas import DocumentOcrResult
from app.scripts_and_dict import validate_lang_hint
from app.security import MAX_FILE_BYTES, verify_worker_token

app = FastAPI(title="ProValuer DocIntel Isolated Worker", version="0.1.0", docs_url=None, redoc_url=None)

# Strictly ONE job at a time (provisional VPS budget: 1 vCPU, 1024 MiB RAM)
_JOB_SEMAPHORE = asyncio.Semaphore(1)
_JOB_TIMEOUT_SEC = float(os.environ.get("DOC_INTEL_JOB_TIMEOUT_SEC", "240.0"))
_ACTIVE_LOCK = threading.Lock()
_ACTIVE_JOB_ID: Optional[str] = None
_ACTIVE_CANCEL_EVENT: Optional[threading.Event] = None
_ACTIVE_PROGRESS: Optional[dict] = None


def _update_active_progress(
    job_id: Optional[str],
    stage: str,
    percent: int,
    current_page: Optional[int] = None,
    total_pages: Optional[int] = None,
    completed_pages: int = 0,
) -> None:
    """Thread-safe, monotonic progress snapshot strictly tied to the active job."""
    global _ACTIVE_PROGRESS
    if job_id is None:
        return
    pct = max(0, min(97, int(percent)))  # Never 100% before backend persistence succeeds
    now_ms = int(time.time() * 1000)
    with _ACTIVE_LOCK:
        if _ACTIVE_JOB_ID != str(job_id):
            return
        prev_pct = _ACTIVE_PROGRESS["percent"] if (_ACTIVE_PROGRESS and _ACTIVE_PROGRESS.get("job_id") == str(job_id)) else 0
        if pct < prev_pct:
            pct = prev_pct
        _ACTIVE_PROGRESS = {
            "active": True,
            "job_id": str(job_id),
            "stage": str(stage),
            "current_page": current_page,
            "total_pages": total_pages,
            "completed_pages": completed_pages,
            "percent": pct,
            "updated_at_ms": now_ms,
        }


@app.get("/internal/v1/progress/{job_id}")
async def progress_endpoint(
    job_id: str,
    x_worker_token: Optional[str] = Header(default=None),
) -> dict:
    if not verify_worker_token(x_worker_token):
        raise HTTPException(status_code=401, detail="Unauthorized internal worker request")
    with _ACTIVE_LOCK:
        if (
            _ACTIVE_JOB_ID is not None
            and _ACTIVE_JOB_ID == str(job_id)
            and _ACTIVE_PROGRESS is not None
            and _ACTIVE_PROGRESS.get("job_id") == str(job_id)
        ):
            return dict(_ACTIVE_PROGRESS)
    return {"active": False, "job_id": str(job_id)}


@app.get("/health")
async def health() -> dict:
    return {
        "status": "ok",
        "schema_version": "1.0",
        "concurrency_limit": 1,
        "job_timeout_sec": _JOB_TIMEOUT_SEC,
        "engines": engine_capabilities(),
    }


@app.post("/internal/v1/cancel/{job_id}")
async def cancel_endpoint(
    job_id: str,
    x_worker_token: Optional[str] = Header(default=None),
) -> dict:
    if not verify_worker_token(x_worker_token):
        raise HTTPException(status_code=401, detail="Unauthorized internal worker request")
    with _ACTIVE_LOCK:
        if _ACTIVE_JOB_ID is not None and _ACTIVE_JOB_ID == str(job_id) and _ACTIVE_CANCEL_EVENT is not None:
            _ACTIVE_CANCEL_EVENT.set()
            return {"cancelled": True, "job_id": str(job_id)}
    return {"cancelled": False, "job_id": str(job_id)}


@app.post("/internal/v1/process", response_model=DocumentOcrResult)
async def process_endpoint(
    file: UploadFile = File(...),
    document_id: Optional[str] = Form(default=None),
    job_id: Optional[str] = Form(default=None),
    lang_hint: Optional[str] = Form(default=None),
    x_worker_token: Optional[str] = Header(default=None),
) -> DocumentOcrResult:
    global _ACTIVE_JOB_ID, _ACTIVE_CANCEL_EVENT
    if not verify_worker_token(x_worker_token):
        raise HTTPException(status_code=401, detail="Unauthorized internal worker request")

    try:
        normalized_lang = validate_lang_hint(lang_hint)
    except ValueError as e:
        raise HTTPException(status_code=400, detail=str(e))

    if _JOB_SEMAPHORE.locked():
        raise HTTPException(status_code=429, detail="Worker busy (concurrency limit 1)")

    data = await file.read(MAX_FILE_BYTES + 1)
    if len(data) > MAX_FILE_BYTES:
        raise HTTPException(status_code=413, detail="File exceeds 20 MB provisional limit")

    cancel_event = threading.Event()
    active_job_str = str(job_id) if job_id is not None else None
    async with _JOB_SEMAPHORE:
        global _ACTIVE_PROGRESS
        with _ACTIVE_LOCK:
            _ACTIVE_JOB_ID = active_job_str
            _ACTIVE_CANCEL_EVENT = cancel_event
            _ACTIVE_PROGRESS = None
        if active_job_str is not None:
            _update_active_progress(active_job_str, "VALIDATING", 5)

        def _progress_cb(stage: str, percent: int, current_page: Optional[int] = None, total_pages: Optional[int] = None, completed_pages: int = 0) -> None:
            _update_active_progress(active_job_str, stage, percent, current_page, total_pages, completed_pages)

        try:
            return await asyncio.to_thread(
                process_document_bytes,
                data,
                file.filename or "document",
                document_id,
                job_id,
                cancel_event,
                _JOB_TIMEOUT_SEC,
                normalized_lang,
                _progress_cb,
            )
        finally:
            with _ACTIVE_LOCK:
                _ACTIVE_JOB_ID = None
                _ACTIVE_CANCEL_EVENT = None
                _ACTIVE_PROGRESS = None

