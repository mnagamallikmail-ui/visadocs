from enum import Enum
from typing import List, Optional
from pydantic import BaseModel, Field


class JobStatus(str, Enum):
    DORMANT = "DORMANT"
    QUEUED = "QUEUED"
    PROCESSING = "PROCESSING"
    COMPLETED = "COMPLETED"
    FAILED = "FAILED"
    CANCELLED = "CANCELLED"


class ExtractionMethod(str, Enum):
    NATIVE_PDF_TEXT = "NATIVE_PDF_TEXT"
    NATIVE_DOCX_XML = "NATIVE_DOCX_XML"
    LIBREOFFICE_DOC_TO_PDF = "LIBREOFFICE_DOC_TO_PDF"
    TESSERACT_OCR = "TESSERACT_OCR"
    IMAGE_HEADER_ONLY = "IMAGE_HEADER_ONLY"
    UNAVAILABLE = "UNAVAILABLE"


class TranslationStatus(str, Enum):
    ENGLISH_ORIGINAL = "ENGLISH_ORIGINAL"
    DICT_PARTIAL = "DICT_PARTIAL"
    UNTRANSLATED_MANUAL_REVIEW_REQUIRED = "UNTRANSLATED_MANUAL_REVIEW_REQUIRED"
    NOT_APPLICABLE = "NOT_APPLICABLE"


class BoundingBox(BaseModel):
    """Normalized coordinates in [0.0, 1.0]. Origin (0,0) = top-left of orientation-corrected page."""
    x0: float = Field(ge=0.0, le=1.0)
    y0: float = Field(ge=0.0, le=1.0)
    x1: float = Field(ge=0.0, le=1.0)
    y1: float = Field(ge=0.0, le=1.0)


class TextBlock(BaseModel):
    text: str
    confidence: Optional[float] = Field(default=None, ge=0.0, le=100.0)
    bbox: BoundingBox
    script: str = "unknown"


class PageResult(BaseModel):
    page_number: int = Field(ge=1)
    width_px: Optional[int] = Field(default=None, ge=0)
    height_px: Optional[int] = Field(default=None, ge=0)
    rotation_applied_deg: int = 0
    extraction_method: ExtractionMethod
    detected_scripts: List[str] = Field(default_factory=list)
    tesseract_langs_used: Optional[str] = None
    original_text: str = ""
    english_dict_text: Optional[str] = None
    translation_status: TranslationStatus = TranslationStatus.NOT_APPLICABLE
    dict_terms_matched: List[str] = Field(default_factory=list)
    protected_tokens_preserved: List[str] = Field(default_factory=list)
    avg_confidence: Optional[float] = Field(default=None, ge=0.0, le=100.0)
    is_handwriting_suspected: bool = False
    blocks: List[TextBlock] = Field(default_factory=list)
    warnings: List[str] = Field(default_factory=list)


class DocumentOcrResult(BaseModel):
    schema_version: str = "1.0"
    document_id: Optional[str] = None
    job_id: Optional[str] = None
    status: JobStatus
    file_ext: str
    total_pages: int = 0
    pages_processed: int = 0
    coordinate_origin: str = "top-left"
    coordinate_space: str = "normalized_0_1"
    processing_ms: int = 0
    retryable: bool = False
    error_code: Optional[str] = None
    error_message: Optional[str] = None
    warnings: List[str] = Field(default_factory=list)
    pages: List[PageResult] = Field(default_factory=list)

