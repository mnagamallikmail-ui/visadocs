import asyncio
import os
import threading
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
    async with _JOB_SEMAPHORE:
        with _ACTIVE_LOCK:
            _ACTIVE_JOB_ID = str(job_id) if job_id is not None else None
            _ACTIVE_CANCEL_EVENT = cancel_event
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
            )
        finally:
            with _ACTIVE_LOCK:
                _ACTIVE_JOB_ID = None
                _ACTIVE_CANCEL_EVENT = None

