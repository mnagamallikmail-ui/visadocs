import asyncio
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


@app.get("/health")
async def health() -> dict:
    return {
        "status": "ok",
        "schema_version": "1.0",
        "concurrency_limit": 1,
        "engines": engine_capabilities(),
    }


@app.post("/internal/v1/process", response_model=DocumentOcrResult)
async def process_endpoint(
    file: UploadFile = File(...),
    document_id: Optional[str] = Form(default=None),
    job_id: Optional[str] = Form(default=None),
    lang_hint: Optional[str] = Form(default=None),
    x_worker_token: Optional[str] = Header(default=None),
) -> DocumentOcrResult:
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

    async with _JOB_SEMAPHORE:
        return await asyncio.to_thread(
            process_document_bytes,
            data,
            file.filename or "document",
            document_id,
            job_id,
            None,
            120.0,
            normalized_lang,
        )

