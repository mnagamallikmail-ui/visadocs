import re
from typing import Dict, List, Tuple
from app.schemas import TranslationStatus

# Unicode block ranges for the 6 supported languages/scripts
_SCRIPT_RANGES = {
    "latin": ((0x0041, 0x007A), (0x00C0, 0x024F)),
    "devanagari": ((0x0900, 0x097F),),  # Hindi
    "telugu": ((0x0C00, 0x0C7F),),      # Telugu
    "tamil": ((0x0B80, 0x0BFF),),       # Tamil
    "kannada": ((0x0C80, 0x0CFF),),     # Kannada
    "malayalam": ((0x0D00, 0x0D7F),),   # Malayalam
}

SCRIPT_TO_TESS_LANG = {
    "latin": "eng",
    "devanagari": "hin",
    "telugu": "tel",
    "tamil": "tam",
    "kannada": "kan",
    "malayalam": "mal",
}

ALLOWED_TESS_LANGS = frozenset(SCRIPT_TO_TESS_LANG.values())


def validate_lang_hint(raw: str | None) -> str | None:
    """
    Validates optional Tesseract lang_hint against installed models.
    Returns normalized '+'-joined string, or None when omitted/blank (backward compatible).
    Raises ValueError on malformed or unsupported language codes.
    """
    if raw is None or not raw.strip():
        return None
    parts = [p.strip().lower() for p in raw.split("+")]
    if any(not p for p in parts):
        raise ValueError(f"Malformed lang_hint: {raw!r}")
    seen: List[str] = []
    for code in parts:
        if code not in ALLOWED_TESS_LANGS:
            raise ValueError(f"Unsupported language code in lang_hint: {code!r}")
        if code not in seen:
            seen.append(code)
    return "+".join(seen)

# Deterministic bilingual property/deed term dictionary (NOT neural translation).
# Arbitrary regional prose is explicitly flagged UNTRANSLATED_MANUAL_REVIEW_REQUIRED.
PROPERTY_TERM_DICTIONARY: Dict[str, Dict[str, str]] = {
    "devanagari": {
        "सर्वे संख्या": "Survey No",
        "खसरा संख्या": "Survey/Khasra No",
        "विक्रय पत्र": "Sale Deed",
        "मालिक": "Owner",
        "स्वामी": "Owner",
        "क्रेता": "Buyer",
        "विक्रेता": "Seller",
        "क्षेत्रफल": "Area",
        "वर्ग फुट": "Sq.Ft",
        "वर्ग मीटर": "Sq.M",
        "एकड़": "Acres",
        "उत्तर": "North",
        "दक्षिण": "South",
        "पूर्व": "East",
        "पश्चिम": "West",
        "सीमाएं": "Boundaries",
        "बाजार मूल्य": "Market Value",
        "दस्तावेज़ संख्या": "Document No",
        "पंजीयन तिथि": "Registration Date",
    },
    "telugu": {
        "సర్వే నంబర్": "Survey No",
        "సర్వే నెం.": "Survey No",
        "విక్రయ దస్తావేజు": "Sale Deed",
        "యజమాని": "Owner",
        "కొనుగోలుదారు": "Buyer",
        "అమ్మకందారు": "Seller",
        "విస్తీర్ణం": "Area",
        "చదరపు అడుగులు": "Sq.Ft",
        "చదరపు గజాలు": "Sq.Yds",
        "ఎకరాలు": "Acres",
        "ఉత్తరం": "North",
        "దక్షిణం": "South",
        "తూర్పు": "East",
        "పడమర": "West",
        "సరిహద్దులు": "Boundaries",
        "మార్కెట్ విలువ": "Market Value",
        "దస్తావేజు నంబర్": "Document No",
        "నమోదు తేదీ": "Registration Date",
    },
    "tamil": {
        "சர்வே எண்": "Survey No",
        "புல எண்": "Survey No",
        "விற்பனை பத்திரம்": "Sale Deed",
        "உரிமையாளர்": "Owner",
        "வாங்குபவர்": "Buyer",
        "விற்பவர்": "Seller",
        "பரப்பளவு": "Area",
        "சதுர அடி": "Sq.Ft",
        "சதுர மீட்டர்": "Sq.M",
        "ஏக்கர்": "Acres",
        "வடக்கு": "North",
        "தெற்கு": "South",
        "கிழக்கு": "East",
        "மேற்கு": "West",
        "எல்லைகள்": "Boundaries",
        "சந்தை மதிப்பு": "Market Value",
        "ஆவண எண்": "Document No",
        "பதிவு தேதி": "Registration Date",
    },
    "kannada": {
        "ಸರ್ವೇ ನಂಬರ್": "Survey No",
        "ಸರ್ವೆ ಸಂಖ್ಯೆ": "Survey No",
        "ಮಾರಾಟ ಪತ್ರ": "Sale Deed",
        "ಮಾಲೀಕ": "Owner",
        "ಖರೀದಿದಾರ": "Buyer",
        "ಮಾರಾಟಗಾರ": "Seller",
        "ವಿಸ್ತೀರ್ಣ": "Area",
        "ಚದರ ಅಡಿ": "Sq.Ft",
        "ಚದರ ಮೀಟರ್": "Sq.M",
        "ಎಕರೆ": "Acres",
        "ಉತ್ತರ": "North",
        "ದಕ್ಷಿಣ": "South",
        "ಪೂರ್ವ": "East",
        "ಪಶ್ಚಿಮ": "West",
        "ಗಡಿಗಳು": "Boundaries",
        "ಮಾರುಕಟ್ಟೆ ಮೌಲ್ಯ": "Market Value",
        "ದಾಖಲೆ ಸಂಖ್ಯೆ": "Document No",
        "ನೋಂದಣಿ ದಿನಾಂಕ": "Registration Date",
    },
    "malayalam": {
        "സർവേ നമ്പർ": "Survey No",
        "വിൽപ്പന ആധാരം": "Sale Deed",
        "ഉടമ": "Owner",
        "വാങ്ങുന്നയാൾ": "Buyer",
        "വിൽക്കുന്നയാൾ": "Seller",
        "വിസ്തീർണ്ണം": "Area",
        "ചതുരശ്ര അടി": "Sq.Ft",
        "ചതുരശ്ര മീറ്റർ": "Sq.M",
        "ഏക്കർ": "Acres",
        "വടക്ക്": "North",
        "തെക്ക്": "South",
        "കിഴക്ക്": "East",
        "പടിഞ്ഞാറ്": "West",
        "അതിരുകൾ": "Boundaries",
        "വിപണി മൂല്യം": "Market Value",
        "ആധാര നമ്പർ": "Document No",
        "രജിസ്ട്രേഷൻ തീയതി": "Registration Date",
    },
}

# Protected tokens: NEVER speculatively translated or modified.
_PROTECTED_TOKEN_PATTERNS = [
    re.compile(r"(?:₹|Rs\.?|INR)\s*[\d,]+(?:\.\d{1,2})?", re.IGNORECASE),
    re.compile(r"\b\d{1,2}[/-]\d{1,2}[/-]\d{2,4}\b"),
    re.compile(r"\b\d{4}[/-]\d{1,2}[/-]\d{1,2}\b"),
    re.compile(r"\b(?:Sy\.?\s*No\.?|Survey\s*No\.?|Doc\.?\s*No\.?|Deed\s*No\.?|Plot\s*No\.?)\s*[:#-]?\s*[A-Za-z0-9/\-]+", re.IGNORECASE),
    re.compile(r"\b\d+(?:\.\d+)?\s*(?:sq\.?\s*ft\.?|sq\.?\s*yd\.?|sq\.?\s*m\.?|acres?|guntas?|cents?|hectares?|ft\.?|m\.?)\b", re.IGNORECASE),
    re.compile(r"\b\d+/\d{4}\b"),  # typical Indian deed number e.g. 1234/2023
]


def detect_scripts(text: str) -> List[str]:
    counts: Dict[str, int] = {}
    for ch in text:
        cp = ord(ch)
        for script, ranges in _SCRIPT_RANGES.items():
            if any(lo <= cp <= hi for lo, hi in ranges):
                counts[script] = counts.get(script, 0) + 1
                break
    return [s for s, _ in sorted(counts.items(), key=lambda kv: kv[1], reverse=True)]


def resolve_tesseract_langs(scripts: List[str]) -> str:
    if not scripts:
        return "eng"
    langs = []
    for s in scripts:
        code = SCRIPT_TO_TESS_LANG.get(s)
        if code and code not in langs:
            langs.append(code)
    if "eng" not in langs:
        langs.insert(0, "eng")
    return "+".join(langs)


def extract_protected_tokens(text: str) -> List[str]:
    seen = set()
    tokens: List[str] = []
    for pat in _PROTECTED_TOKEN_PATTERNS:
        for match in pat.findall(text):
            val = match.strip()
            if val and val not in seen:
                seen.add(val)
                tokens.append(val)
    return tokens


def apply_bilingual_dictionary(
    original_text: str, scripts: List[str]
) -> Tuple[str | None, TranslationStatus, List[str], List[str]]:
    """
    Applies deterministic property-term dictionary substitutions ONLY for known terms.
    Preserves all survey/deed numbers, dates, monetary values, dimensions, and units.
    Never claims arbitrary regional prose has been translated.
    """
    protected = extract_protected_tokens(original_text)
    if not original_text.strip():
        return None, TranslationStatus.NOT_APPLICABLE, [], protected

    indic_scripts = [s for s in scripts if s != "latin"]
    if not indic_scripts:
        return original_text, TranslationStatus.ENGLISH_ORIGINAL, [], protected

    # Protect tokens with stable placeholders before dictionary substitution
    working = original_text
    placeholders: Dict[str, str] = {}
    for idx, tok in enumerate(protected):
        key = f"__DI_PROT_{idx}__"
        placeholders[key] = tok
        working = working.replace(tok, key)

    matched_terms: List[str] = []
    for script in indic_scripts:
        table = PROPERTY_TERM_DICTIONARY.get(script, {})
        for src_term, eng_term in table.items():
            if src_term in working:
                working = working.replace(src_term, f"{eng_term} [{src_term}]")
                matched_terms.append(f"{src_term}=>{eng_term}")

    # Restore exact protected tokens untouched
    for key, tok in placeholders.items():
        working = working.replace(key, tok)

    # Check if any Indic script characters remain untranslated outside bracketed originals
    remainder = re.sub(r"\[[^\]]*\]", "", working)
    remaining_indic = [s for s in detect_scripts(remainder) if s != "latin"]

    if matched_terms and not remaining_indic:
        return working, TranslationStatus.DICT_PARTIAL, matched_terms, protected
    if matched_terms and remaining_indic:
        return working, TranslationStatus.UNTRANSLATED_MANUAL_REVIEW_REQUIRED, matched_terms, protected
    return None, TranslationStatus.UNTRANSLATED_MANUAL_REVIEW_REQUIRED, [], protected

