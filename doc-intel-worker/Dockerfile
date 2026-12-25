# Isolated Document Intelligence OCR Worker (Phase 2)
# Provisional runtime limits (set in compose/runtime): --cpus=1 --memory=1024m --network=none
# Never bake DPDP encryption keys or database credentials into this image.

FROM python:3.12-slim

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    OMP_THREAD_LIMIT=1 \
    TESSERACT_CMD=tesseract \
    PDFTOPPM_CMD=pdftoppm \
    SOFFICE_CMD=soffice

RUN apt-get update && apt-get install -y --no-install-recommends \
    tesseract-ocr \
    tesseract-ocr-eng \
    tesseract-ocr-hin \
    tesseract-ocr-tel \
    tesseract-ocr-tam \
    tesseract-ocr-kan \
    tesseract-ocr-mal \
    poppler-utils \
    libreoffice-writer-nogui \
    && rm -rf /var/lib/apt/lists/*

# Non-root runtime user with minimal filesystem privileges
RUN groupadd -r docintel && useradd -r -g docintel -d /app -s /sbin/nologin docintel \
    && mkdir -p /app /tmp/docintel_work \
    && chown -R docintel:docintel /app /tmp/docintel_work

WORKDIR /app
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt

COPY app ./app

USER docintel

EXPOSE 8091

HEALTHCHECK --interval=30s --timeout=5s --start-period=10s --retries=3 \
    CMD python -c "import urllib.request; urllib.request.urlopen('http://127.0.0.1:8091/health', timeout=3)" || exit 1

CMD ["uvicorn", "app.main:app", "--host", "0.0.0.0", "--port", "8091", "--workers", "1"]

