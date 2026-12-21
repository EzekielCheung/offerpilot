"""简历文件文本提取（PDF / DOCX / TXT / MD / 图片 OCR）。"""
from __future__ import annotations

import logging
import re
import zipfile
from pathlib import Path
from typing import Any, List, Optional, Tuple
from xml.etree import ElementTree

log = logging.getLogger(__name__)

TEXT_EXTENSIONS = {".txt", ".md", ".markdown"}
IMAGE_EXTENSIONS = {".png", ".jpg", ".jpeg", ".bmp", ".webp", ".tif", ".tiff"}
PDF_EXTENSIONS = {".pdf"}
DOCX_EXTENSIONS = {".docx"}

_ocr_lock = None


class ResumeParseError(RuntimeError):
    """简历解析失败。"""


def _clean_text(text: str) -> str:
    if not text:
        return ""
    text = text.replace("\r\n", "\n").replace("\r", "\n")
    text = re.sub(r"[ \t\u3000]+", " ", text)
    text = re.sub(r"\n{3,}", "\n\n", text)
    return text.strip()


def extract_text(path: str | Path, ocr_engine: str = "auto") -> Tuple[str, str]:
    """提取简历文本，返回 (文本, 使用的 OCR 引擎或空串)。"""
    file_path = Path(path)
    if not file_path.is_file():
        raise ResumeParseError(f"简历文件不存在：{file_path}")
    ext = file_path.suffix.lower()
    if ext in TEXT_EXTENSIONS:
        return _read_text_file(file_path), ""
    if ext in DOCX_EXTENSIONS:
        return _extract_docx(file_path), ""
    if ext in PDF_EXTENSIONS:
        return _extract_pdf(file_path, ocr_engine)
    if ext in IMAGE_EXTENSIONS:
        text, engine = ocr_image(file_path, ocr_engine)
        return _clean_text(text), engine
    raise ResumeParseError(f"不支持的简历格式：{ext or '未知'}")


def _read_text_file(path: Path) -> str:
    data = path.read_bytes()
    for encoding in ("utf-8-sig", "utf-8", "gb18030", "gbk"):
        try:
            return _clean_text(data.decode(encoding))
        except UnicodeDecodeError:
            continue
    return _clean_text(data.decode("utf-8", errors="ignore"))


def _extract_docx(path: Path) -> str:
    try:
        from docx import Document  # type: ignore
        doc = Document(str(path))
        parts: List[str] = []
        for para in doc.paragraphs:
            if para.text and para.text.strip():
                parts.append(para.text.strip())
        for table in doc.tables:
            for row in table.rows:
                cells = [c.text.strip() for c in row.cells if c.text and c.text.strip()]
                if cells:
                    parts.append(" | ".join(cells))
        return _clean_text("\n".join(parts))
    except ImportError:
        pass
    except Exception as exc:
        raise ResumeParseError(f"解析 DOCX 失败：{exc}") from exc

    # 无 python-docx 时用 zip + XML 兜底提取段落文本
    try:
        with zipfile.ZipFile(path) as zf:
            xml = zf.read("word/document.xml")
        root = ElementTree.fromstring(xml)
        ns = {"w": "http://schemas.openxmlformats.org/wordprocessingml/2006/main"}
        lines: List[str] = []
        for p in root.findall(".//w:p", ns):
            texts = [t.text or "" for t in p.findall(".//w:t", ns)]
            line = "".join(texts).strip()
            if line:
                lines.append(line)
        return _clean_text("\n".join(lines))
    except Exception as exc:
        raise ResumeParseError(f"解析 DOCX 失败：{exc}") from exc


def _extract_pdf(path: Path, ocr_engine: str) -> Tuple[str, str]:
    pages_text: List[str] = []
    try:
        from pypdf import PdfReader  # type: ignore
        reader = PdfReader(str(path))
        for page in reader.pages:
            try:
                pages_text.append(page.extract_text() or "")
            except Exception:
                pages_text.append("")
        text = _clean_text("\n".join(pages_text))
        if len(re.sub(r"\s+", "", text)) >= 40:
            return text, ""
    except ImportError:
        text = ""
    except Exception as exc:
        log.debug("pypdf 提取失败，尝试 OCR：%s", exc)
        text = ""

    # 文本型 PDF 提取不到内容（或未安装 pypdf）→ 渲染页面走 OCR
    ocr_text, engine = _ocr_pdf_pages(path, ocr_engine)
    if ocr_text.strip():
        return _clean_text(ocr_text), engine
    if text.strip():
        return text, ""
    raise ResumeParseError("PDF 未提取到文本；如需识别扫描版 PDF 请安装 OCR 依赖（pypdfium2 + rapidocr/paddleocr）")


def _ocr_pdf_pages(path: Path, ocr_engine: str) -> Tuple[str, str]:
    try:
        import pypdfium2 as pdfium  # type: ignore
    except Exception as exc:
        raise ResumeParseError(f"扫描版 PDF 需要 pypdfium2 渲染页面：{exc}") from exc
    try:
        pdf = pdfium.PdfDocument(str(path))
    except Exception as exc:
        raise ResumeParseError(f"打开 PDF 失败：{exc}") from exc
    texts: List[str] = []
    used_engine = ""
    try:
        page_count = min(len(pdf), 30)
        for idx in range(page_count):
            page = pdf[idx]
            try:
                bitmap = page.render(scale=2.0)
                image = bitmap.to_pil()
                page_text, used_engine = ocr_image(image, ocr_engine)
                if page_text.strip():
                    texts.append(page_text)
            except Exception as exc:
                log.debug("PDF 第 %d 页 OCR 失败：%s", idx + 1, exc)
            finally:
                try:
                    page.close()
                except Exception:
                    pass
    finally:
        try:
            pdf.close()
        except Exception:
            pass
    return "\n".join(texts), used_engine


# ---------------------------------------------------------------------------
# OCR 引擎
# ---------------------------------------------------------------------------

_paddle_engine: Any = None
_rapid_engine: Any = None


def _parse_paddle_result(result: Any) -> List[str]:
    texts: List[str] = []
    if result is None:
        return texts
    # PaddleOCR 3.x 可能返回 dict 列表
    if isinstance(result, dict):
        for key in ("rec_texts", "rec_text"):
            val = result.get(key)
            if isinstance(val, list):
                texts.extend(str(x) for x in val if x)
        return texts
    if isinstance(result, list):
        for item in result:
            if isinstance(item, dict):
                texts.extend(_parse_paddle_result(item))
                continue
            if isinstance(item, (list, tuple)) and len(item) >= 2:
                second = item[1]
                if isinstance(second, (list, tuple)) and second:
                    texts.append(str(second[0]))
                elif isinstance(second, str):
                    texts.append(second)
                else:
                    texts.extend(_parse_paddle_result(item))
            elif isinstance(item, str):
                texts.append(item)
    return texts


def _ocr_paddle(image: Any) -> Tuple[str, str]:
    global _paddle_engine
    try:
        from paddleocr import PaddleOCR  # type: ignore
    except Exception as exc:
        raise ResumeParseError(f"PaddleOCR 不可用：{exc}") from exc
    if _paddle_engine is None:
        try:
            _paddle_engine = PaddleOCR(use_angle_cls=True, lang="ch", show_log=False)
        except Exception:
            try:
                _paddle_engine = PaddleOCR(lang="ch")
            except Exception as exc:
                raise ResumeParseError(f"初始化 PaddleOCR 失败：{exc}") from exc
    try:
        if hasattr(_paddle_engine, "predict"):
            result = _paddle_engine.predict(input=image)
        else:
            result = _paddle_engine.ocr(image, cls=True)
        lines = _parse_paddle_result(result)
        if not lines:
            lines = _parse_paddle_result(result)
        return "\n".join(lines), "paddleocr"
    except Exception as exc:
        raise ResumeParseError(f"PaddleOCR 识别失败：{exc}") from exc


def _ocr_rapid(image: Any) -> Tuple[str, str]:
    global _rapid_engine
    engine_cls = None
    for module_name in ("rapidocr_onnxruntime", "rapidocr"):
        try:
            mod = __import__(module_name, fromlist=["RapidOCR"])
            engine_cls = getattr(mod, "RapidOCR")
            break
        except Exception:
            continue
    if engine_cls is None:
        raise ResumeParseError("未安装 RapidOCR（rapidocr-onnxruntime）")
    if _rapid_engine is None:
        try:
            _rapid_engine = engine_cls()
        except Exception as exc:
            raise ResumeParseError(f"初始化 RapidOCR 失败：{exc}") from exc
    try:
        result = _rapid_engine(image)
        lines: List[str] = []
        # RapidOCR 返回 (result, elapse)；result 为 [box, text, score] 列表
        items = result[0] if isinstance(result, tuple) and result else result
        if isinstance(items, list):
            for item in items:
                if isinstance(item, (list, tuple)) and len(item) >= 2:
                    lines.append(str(item[1]))
        return "\n".join(lines), "rapidocr"
    except Exception as exc:
        raise ResumeParseError(f"RapidOCR 识别失败：{exc}") from exc


def available_ocr_engines() -> Dict[str, bool]:
    """检测本机已安装的 OCR 引擎（只检查模块是否存在，不触发加载）。"""
    import importlib.util

    def _has(*names: str) -> bool:
        for name in names:
            try:
                if importlib.util.find_spec(name) is not None:
                    return True
            except Exception:
                continue
        return False

    paddle = _has("paddleocr") and _has("paddle")
    rapid = _has("rapidocr_onnxruntime", "rapidocr")
    return {"paddleocr": paddle, "rapidocr": rapid}


def list_ocr_engines(current: Optional[str] = None) -> List[Dict[str, Any]]:
    """返回可选 OCR 引擎列表及本机安装状态。"""
    avail = available_ocr_engines()
    options: List[Dict[str, Any]] = [
        {
            "id": "auto",
            "label": "自动（优先 PaddleOCR，不可用时 RapidOCR）",
            "description": "按顺序尝试 PaddleOCR → RapidOCR，推荐",
            "available": True,
            "installed": bool(avail.get("paddleocr") or avail.get("rapidocr")),
            "source": "builtin",
        },
        {
            "id": "paddleocr",
            "label": "PaddleOCR" + (" · 已安装" if avail.get("paddleocr") else " · 未安装"),
            "description": "百度 PP-OCR，识别精度高，依赖 paddlepaddle",
            "available": bool(avail.get("paddleocr")),
            "installed": bool(avail.get("paddleocr")),
            "source": "paddleocr",
        },
        {
            "id": "rapidocr",
            "label": "RapidOCR（PP-OCR ONNX）" + (" · 已安装" if avail.get("rapidocr") else " · 未安装"),
            "description": "ONNX 版 PP-OCR，安装轻量、兼容性好，当前环境默认可用",
            "available": bool(avail.get("rapidocr")),
            "installed": bool(avail.get("rapidocr")),
            "source": "rapidocr",
        },
    ]
    cur = str(current or "").strip().lower()
    if cur and not any(o["id"] == cur for o in options):
        options.insert(0, {
            "id": cur,
            "label": f"{cur}（当前配置）",
            "description": "当前已保存的 OCR 引擎配置",
            "available": False,
            "installed": False,
            "source": "custom",
        })
    return options


def _to_numpy_if_needed(image: Any) -> Any:
    """把 PIL.Image 转成 numpy 数组，兼容 PaddleOCR / RapidOCR 的图像入参。"""
    if isinstance(image, (str, Path)):
        return image
    if hasattr(image, "save") and hasattr(image, "size"):
        try:
            import numpy as np
            return np.array(image)
        except Exception:
            return image
    return image


def ocr_image(image: Any, engine: str = "auto") -> Tuple[str, str]:
    """对图片路径或 PIL.Image 执行 OCR；auto 时优先 PaddleOCR，失败回退 RapidOCR。"""
    chosen = (engine or "auto").strip().lower()
    prepared = _to_numpy_if_needed(image)
    errors: List[str] = []
    if chosen in ("auto", "paddleocr", "paddle"):
        try:
            return _ocr_paddle(prepared)
        except Exception as exc:
            errors.append(str(exc))
            if chosen != "auto":
                raise ResumeParseError(errors[-1]) from exc
    if chosen in ("auto", "rapidocr", "rapid"):
        try:
            return _ocr_rapid(prepared)
        except Exception as exc:
            errors.append(str(exc))
            if chosen != "auto":
                raise ResumeParseError(errors[-1]) from exc
    raise ResumeParseError("OCR 不可用：" + "；".join(errors) if errors else f"未知 OCR 引擎：{engine}")
