"""AI 简历管理与匹配设置服务。"""
from __future__ import annotations

import json
import logging
import re
import shutil
import threading
import time
import uuid
from pathlib import Path
from typing import Any, Dict, List, Optional

from app import config, db
from app.ai import embedding_service, match_config, resume_parser, vector_store

log = logging.getLogger(__name__)

ALLOWED_EXTENSIONS = {
    ".pdf", ".docx", ".txt", ".md", ".markdown",
    ".png", ".jpg", ".jpeg", ".bmp", ".webp", ".tif", ".tiff",
}
MAX_FILE_SIZE = 20 * 1024 * 1024

_HEADING_RE = re.compile(
    r"^(个人优势|个人简介|专业技能|技能特长|技能清单|工作经历|工作经验|项目经历|项目经验|"
    r"实习经历|教育经历|教育背景|证书|资格证书|获奖经历|自我评价|求职意向|基本信息)[:：]?\s*(.*)$"
)


def _now() -> str:
    return db.now_iso()


class ResumeService:
    def __init__(self, db_path=None, upload_dir: Optional[Path] = None, embedder=None):
        self._db_path = db_path
        self._upload_dir = Path(upload_dir) if upload_dir is not None else config.RESUME_UPLOAD_DIR
        self._embedder = embedder
        # 激活简历 bundle 缓存（含向量）：实例级缓存，按 (id, status, updated_at) 失效
        self._bundle_cache: Optional[Dict[str, Any]] = None
        self._bundle_cache_key: Optional[tuple] = None
        self._bundle_lock = threading.Lock()

    def _path(self):
        return self._db_path

    def _get_embedder(self):
        return self._embedder or embedding_service.get_embedding_service()

    def ensure_tables(self) -> None:
        try:
            db.execute(
                "CREATE TABLE IF NOT EXISTS resume_profile ("
                " id INTEGER PRIMARY KEY AUTOINCREMENT,"
                " file_name TEXT,"
                " stored_path TEXT,"
                " file_type TEXT,"
                " raw_text TEXT,"
                " status TEXT DEFAULT 'parsing',"
                " ocr_engine TEXT,"
                " error_message TEXT,"
                " is_active INTEGER DEFAULT 0,"
                " created_at TEXT,"
                " updated_at TEXT"
                ")", path=self._path())
            db.execute(
                "CREATE TABLE IF NOT EXISTS resume_chunk ("
                " id INTEGER PRIMARY KEY AUTOINCREMENT,"
                " resume_id INTEGER,"
                " chunk_index INTEGER,"
                " section TEXT,"
                " content TEXT,"
                " embedding BLOB,"
                " model_name TEXT,"
                " created_at TEXT"
                ")", path=self._path())
            db.execute("CREATE INDEX IF NOT EXISTS idx_resume_chunk_resume ON resume_chunk(resume_id)",
                       path=self._path())
            log.info("[简历] 数据表已就绪（resume_profile / resume_chunk）")
        except Exception as exc:
            log.warning("[简历] 建表失败：%s", exc)

    # ==================== 查询 ====================

    def _row_to_dict(self, row: Dict[str, Any], include_text: bool = True) -> Dict[str, Any]:
        chunk_count = db.query_scalar(
            "SELECT COUNT(*) FROM resume_chunk WHERE resume_id=?", (row.get("id"),), default=0,
            path=self._path())
        embedded = db.query_scalar(
            "SELECT COUNT(*) FROM resume_chunk WHERE resume_id=? AND embedding IS NOT NULL",
            (row.get("id"),), default=0, path=self._path())
        out = {
            "id": row.get("id"),
            "fileName": row.get("file_name"),
            "fileType": row.get("file_type"),
            "status": row.get("status"),
            "ocrEngine": row.get("ocr_engine") or "",
            "errorMessage": row.get("error_message") or "",
            "isActive": bool(row.get("is_active")),
            "chunkCount": int(chunk_count or 0),
            "embeddedChunkCount": int(embedded or 0),
            "createdAt": row.get("created_at"),
            "updatedAt": row.get("updated_at"),
        }
        if include_text:
            out["rawText"] = row.get("raw_text") or ""
        return out

    def list_resumes(self) -> List[Dict[str, Any]]:
        rows = db.query_all(
            "SELECT * FROM resume_profile ORDER BY is_active DESC, id DESC", path=self._path())
        return [self._row_to_dict(r, include_text=False) for r in rows]

    def get_resume(self, resume_id: int, include_text: bool = True) -> Optional[Dict[str, Any]]:
        row = db.query_one("SELECT * FROM resume_profile WHERE id=?", (resume_id,), path=self._path())
        return self._row_to_dict(row, include_text=include_text) if row else None

    def get_active_row(self) -> Optional[Dict[str, Any]]:
        return db.query_one(
            "SELECT * FROM resume_profile WHERE is_active=1 ORDER BY id DESC LIMIT 1", path=self._path())

    def get_active(self) -> Optional[Dict[str, Any]]:
        row = self.get_active_row()
        return self._row_to_dict(row) if row else None

    def get_active_bundle(self) -> Optional[Dict[str, Any]]:
        """返回当前激活简历及其带向量的片段，供匹配服务使用。

        每个岗位评估都会调用一次，而简历一轮内不会变：按 (id, status, updated_at) 缓存，
        避免重复反序列化所有 chunk 的向量（解析/编辑/激活都会更新 updated_at，缓存自动失效）。
        """
        row = self.get_active_row()
        if not row or row.get("status") != "ready":
            return None
        cache_key = (row.get("id"), row.get("status"), row.get("updated_at"))
        with self._bundle_lock:
            if self._bundle_cache is not None and self._bundle_cache_key == cache_key:
                return self._bundle_cache
        chunks = db.query_all(
            "SELECT * FROM resume_chunk WHERE resume_id=? ORDER BY chunk_index", (row["id"],),
            path=self._path())
        if not chunks:
            return None
        for c in chunks:
            c["embedding_vec"] = vector_store.deserialize_vector(c.get("embedding"))
        bundle = {"profile": row, "chunks": chunks}
        with self._bundle_lock:
            self._bundle_cache = bundle
            self._bundle_cache_key = cache_key
        return bundle

    def invalidate_bundle_cache(self) -> None:
        """主动清空激活简历缓存（简历内容/向量变化时调用）。"""
        with self._bundle_lock:
            self._bundle_cache = None
            self._bundle_cache_key = None

    # ==================== 上传 / 解析 ====================

    def save_upload(self, file_name: str, data: bytes) -> Dict[str, Any]:
        original = Path(str(file_name or "resume.txt")).name
        ext = Path(original).suffix.lower()
        if ext not in ALLOWED_EXTENSIONS:
            raise ValueError(f"不支持的简历格式：{ext or '未知'}，支持 PDF/DOCX/TXT/MD/图片")
        if not data:
            raise ValueError("简历文件为空")
        if len(data) > MAX_FILE_SIZE:
            raise ValueError("简历文件大小不能超过 20MB")
        self._upload_dir.mkdir(parents=True, exist_ok=True)
        stored_name = f"resume-{int(time.time())}-{uuid.uuid4().hex[:8]}{ext}"
        target = self._upload_dir / stored_name
        target.write_bytes(data)
        now = _now()
        has_active = db.query_scalar(
            "SELECT COUNT(*) FROM resume_profile WHERE is_active=1", default=0, path=self._path())
        is_active = 1 if not has_active else 0
        resume_id = db.execute_insert(
            "INSERT INTO resume_profile(file_name, stored_path, file_type, raw_text, status, "
            "ocr_engine, error_message, is_active, created_at, updated_at) VALUES(?,?,?,?,?,?,?,?,?,?)",
            (original, str(target), ext.lstrip("."), "", "parsing", "", "", is_active, now, now),
            path=self._path())
        log.info("[简历] 已上传：%s（id=%s，激活=%s）", original, resume_id, bool(is_active))
        self._start_parse(resume_id)
        return self.get_resume(resume_id) or {"id": resume_id}

    def _start_parse(self, resume_id: int) -> None:
        t = threading.Thread(target=self.parse_and_embed, args=(resume_id,),
                             name=f"resume-parse-{resume_id}", daemon=True)
        t.start()

    def parse_and_embed(self, resume_id: int) -> None:
        """解析文件 → 提取文本 → 切块 → 向量化。异常写入 failed 状态。"""
        try:
            row = db.query_one("SELECT * FROM resume_profile WHERE id=?", (resume_id,), path=self._path())
            if not row:
                return
            db.execute("UPDATE resume_profile SET status='parsing', error_message='', updated_at=? WHERE id=?",
                       (_now(), resume_id), path=self._path())
            cfg = match_config.load_raw_config()
            text, ocr_engine = resume_parser.extract_text(row.get("stored_path"), cfg.get("ocrEngine") or "auto")
            if not text or not text.strip():
                raise ValueError("未能从简历中提取到文字，请检查文件内容或改用文本型简历")
            self._rebuild_chunks(resume_id, text, ocr_engine=ocr_engine)
            log.info("[简历] 解析完成：id=%s 字数=%d OCR=%s", resume_id, len(text), ocr_engine or "无")
        except Exception as exc:
            log.warning("[简历] 解析失败：id=%s 原因=%s", resume_id, exc)
            try:
                db.execute(
                    "UPDATE resume_profile SET status='failed', error_message=?, updated_at=? WHERE id=?",
                    (str(exc)[:500], _now(), resume_id), path=self._path())
            except Exception:
                pass

    def _rebuild_chunks(self, resume_id: int, text: str, ocr_engine: Optional[str] = None) -> None:
        chunks = chunk_text(text)
        if not chunks:
            raise ValueError("简历内容过短，无法切块")
        cfg = match_config.load_raw_config()
        embedder = self._get_embedder()
        vectors: List[List[float]] = []
        embed_error = ""
        model_name = ""
        if embedder is not None:
            try:
                if not embedder.is_available():
                    raise RuntimeError("向量模型依赖不可用")
                vectors = embedder.encode([c["content"] for c in chunks])
                model_name = embedder.model_name()
            except Exception as exc:
                embed_error = f"向量化失败：{exc}"
                vectors = []
                log.warning("[简历] %s（id=%s），已保留文本，匹配时将回退本地规则", embed_error, resume_id)
        else:
            embed_error = "向量服务未配置"
        now = _now()
        with db.transaction(self._path()) as conn:
            conn.execute("DELETE FROM resume_chunk WHERE resume_id=?", (resume_id,))
            for idx, chunk in enumerate(chunks):
                blob = None
                if idx < len(vectors):
                    blob = vector_store.serialize_vector(vectors[idx])
                conn.execute(
                    "INSERT INTO resume_chunk(resume_id, chunk_index, section, content, embedding, model_name, created_at) "
                    "VALUES(?,?,?,?,?,?,?)",
                    (resume_id, idx, chunk["section"], chunk["content"], blob, model_name, now))
            if ocr_engine is not None:
                conn.execute(
                    "UPDATE resume_profile SET raw_text=?, status='ready', ocr_engine=?, error_message=?, updated_at=? "
                    "WHERE id=?",
                    (text, ocr_engine, embed_error[:500], now, resume_id))
            else:
                conn.execute(
                    "UPDATE resume_profile SET status='ready', error_message=?, updated_at=? WHERE id=?",
                    (embed_error[:500], now, resume_id))

    def update_text(self, resume_id: int, text: str) -> Optional[Dict[str, Any]]:
        row = db.query_one("SELECT * FROM resume_profile WHERE id=?", (resume_id,), path=self._path())
        if not row:
            return None
        clean = str(text or "").strip()
        if not clean:
            raise ValueError("简历文本不能为空")
        db.execute("UPDATE resume_profile SET raw_text=?, status='parsing', error_message='', updated_at=? WHERE id=?",
                   (clean, _now(), resume_id), path=self._path())

        def _job():
            try:
                self._rebuild_chunks(resume_id, clean, ocr_engine=row.get("ocr_engine") or "")
            except Exception as exc:
                db.execute("UPDATE resume_profile SET status='failed', error_message=?, updated_at=? WHERE id=?",
                           (str(exc)[:500], _now(), resume_id), path=self._path())

        threading.Thread(target=_job, name=f"resume-embed-{resume_id}", daemon=True).start()
        return self.get_resume(resume_id)

    def activate(self, resume_id: int) -> Optional[Dict[str, Any]]:
        row = db.query_one("SELECT * FROM resume_profile WHERE id=?", (resume_id,), path=self._path())
        if not row:
            return None
        with db.transaction(self._path()) as conn:
            conn.execute("UPDATE resume_profile SET is_active=0 WHERE is_active<>0")
            conn.execute("UPDATE resume_profile SET is_active=1, updated_at=? WHERE id=?", (_now(), resume_id))
        if row.get("status") == "ready" and (row.get("raw_text") or "").strip():
            missing = db.query_scalar(
                "SELECT COUNT(*) FROM resume_chunk WHERE resume_id=? AND embedding IS NULL",
                (resume_id,), default=0, path=self._path())
            if missing and missing > 0:
                # 模型刚配置好时，激活动作顺带补算向量
                threading.Thread(
                    target=self._rebuild_chunks,
                    args=(resume_id, row.get("raw_text") or "", row.get("ocr_engine") or ""),
                    name=f"resume-embed-{resume_id}", daemon=True).start()
        log.info("[简历] 已切换当前简历：id=%s", resume_id)
        return self.get_resume(resume_id)

    def reparse(self, resume_id: int) -> Optional[Dict[str, Any]]:
        row = db.query_one("SELECT * FROM resume_profile WHERE id=?", (resume_id,), path=self._path())
        if not row:
            return None
        db.execute("UPDATE resume_profile SET status='parsing', error_message='', updated_at=? WHERE id=?",
                   (_now(), resume_id), path=self._path())
        self._start_parse(resume_id)
        return self.get_resume(resume_id)

    def delete(self, resume_id: int) -> bool:
        row = db.query_one("SELECT * FROM resume_profile WHERE id=?", (resume_id,), path=self._path())
        if not row:
            return False
        try:
            with db.transaction(self._path()) as conn:
                conn.execute("DELETE FROM resume_chunk WHERE resume_id=?", (resume_id,))
                conn.execute("DELETE FROM resume_profile WHERE id=?", (resume_id,))
            stored = Path(row.get("stored_path") or "")
            try:
                if stored.is_file() and stored.resolve().is_relative_to(self._upload_dir.resolve()):
                    stored.unlink()
            except Exception:
                pass
            log.info("[简历] 已删除：id=%s", resume_id)
            return True
        except Exception as exc:
            log.warning("[简历] 删除失败：id=%s 原因=%s", resume_id, exc)
            return False


def chunk_text(text: str, chunk_size: int = 420, overlap: int = 80) -> List[Dict[str, Any]]:
    """按章节/段落切块，返回 [{index, section, content}]。"""
    raw = (text or "").replace("\r\n", "\n").replace("\r", "\n").strip()
    if not raw:
        return []
    section = "简历"
    paragraphs: List[tuple[str, str]] = []
    buf: List[str] = []
    for line in raw.split("\n"):
        s = line.strip()
        if not s:
            if buf:
                paragraphs.append((section, "\n".join(buf)))
                buf = []
            continue
        m = _HEADING_RE.match(s)
        if m:
            if buf:
                paragraphs.append((section, "\n".join(buf)))
                buf = []
            section = m.group(1)
            rest = (m.group(2) or "").strip()
            if rest:
                buf.append(rest)
            continue
        buf.append(s)
    if buf:
        paragraphs.append((section, "\n".join(buf)))

    chunks: List[Dict[str, Any]] = []
    current_section = "简历"
    current = ""
    for sec, para in paragraphs:
        if not para.strip():
            continue
        if len(para) > chunk_size:
            if current.strip():
                chunks.append({"index": len(chunks), "section": current_section, "content": current.strip()})
                current = ""
            start = 0
            while start < len(para):
                piece = para[start:start + chunk_size].strip()
                if piece:
                    chunks.append({"index": len(chunks), "section": sec, "content": piece})
                start += max(1, chunk_size - overlap)
            current_section = sec
            continue
        if current and (len(current) + len(para) + 1 > chunk_size or sec != current_section):
            chunks.append({"index": len(chunks), "section": current_section, "content": current.strip()})
            # 保留尾部 overlap 作为上下文
            tail = current[-overlap:] if overlap > 0 and len(current) > overlap else ""
            current = (tail + "\n" + para).strip() if tail else para
            current_section = sec
        else:
            current = (current + "\n" + para).strip() if current else para
            current_section = sec
    if current.strip():
        chunks.append({"index": len(chunks), "section": current_section, "content": current.strip()})
    return chunks
