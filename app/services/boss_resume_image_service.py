"""管理 Boss 简历文件（图片或 PDF，对应原 BossResumeImageService）。"""
from __future__ import annotations

import logging
import os
import shutil
import tempfile
import threading
from pathlib import Path
from typing import Any, Dict, Optional

from app import config

log = logging.getLogger(__name__)

MAX_FILE_SIZE = 20 * 1024 * 1024
PREVIEW_URL = "/api/boss/config/resume-image/content"
SUPPORTED_EXTENSIONS = ["pdf", "png", "jpg", "gif"]


class BossResumeImageService:
    def __init__(self, storage_directory: Optional[Path] = None):
        self._storage = Path(storage_directory) if storage_directory else config.RESUME_DIR
        self._lock = threading.RLock()

    def _dir(self) -> Path:
        return self._storage

    def save(self, file_bytes: bytes, filename: str | None = None) -> Dict[str, Any]:
        if not file_bytes:
            raise ValueError("请选择要上传的简历文件")
        if len(file_bytes) > MAX_FILE_SIZE:
            raise ValueError("简历文件大小不能超过 20MB")
        with self._lock:
            directory = self._dir()
            directory.mkdir(parents=True, exist_ok=True)
            fd, tmp_name = tempfile.mkstemp(prefix="resume-upload-", suffix=".tmp", dir=str(directory))
            tmp_path = Path(tmp_name)
            try:
                with os.fdopen(fd, "wb") as fh:
                    fh.write(file_bytes)
                extension = self._detect_extension(tmp_path)
                target = directory / f"resume.{extension}"
                try:
                    os.replace(tmp_path, target)
                except OSError:
                    shutil.move(str(tmp_path), str(target))
                for ext in SUPPORTED_EXTENSIONS:
                    candidate = directory / f"resume.{ext}"
                    if candidate != target and candidate.exists():
                        try:
                            candidate.unlink()
                        except OSError:
                            pass
                return self._to_info(target)
            finally:
                try:
                    if tmp_path.exists():
                        tmp_path.unlink()
                except OSError:
                    pass

    def get_current_image(self) -> Optional[Dict[str, Any]]:
        with self._lock:
            for ext in SUPPORTED_EXTENSIONS:
                candidate = self._dir() / f"resume.{ext}"
                if candidate.is_file() and os.access(candidate, os.R_OK):
                    return self._to_info(candidate)
            return None

    def get_metadata(self) -> Dict[str, Any]:
        info = self.get_current_image()
        if info is None:
            return {"exists": False}
        return {
            "exists": True,
            "fileName": info["fileName"],
            "contentType": info["contentType"],
            "size": info["size"],
            "updatedAt": info["updatedAt"],
            "previewUrl": PREVIEW_URL,
        }

    @staticmethod
    def _detect_extension(path: Path) -> str:
        with open(path, "rb") as fh:
            head = fh.read(5)
        if len(head) >= 4 and head[:4] == b"%PDF":
            return "pdf"
        return BossResumeImageService._detect_image_extension(path)

    @staticmethod
    def _detect_image_extension(path: Path) -> str:
        try:
            from PIL import Image  # type: ignore
        except Exception:
            Image = None
        with open(path, "rb") as fh:
            data = fh.read(32)
        if data.startswith(b"\x89PNG\r\n\x1a\n"):
            ext = "png"
        elif data.startswith(b"\xff\xd8\xff"):
            ext = "jpg"
        elif data[:6] in (b"GIF87a", b"GIF89a"):
            ext = "gif"
        else:
            raise ValueError("文件不是有效的 PNG、JPG 或 GIF 图片")
        if Image is not None:
            try:
                with Image.open(path) as img:
                    img.verify()
                    width, height = img.size
                    if width <= 0 or height <= 0:
                        raise ValueError("图片尺寸无效")
            except ValueError:
                raise
            except Exception:
                raise ValueError("文件不是有效的 PNG、JPG 或 GIF 图片")
        return ext

    @staticmethod
    def _to_info(path: Path) -> Dict[str, Any]:
        ext = path.suffix.lstrip(".").lower()
        content_type = {
            "pdf": "application/pdf",
            "png": "image/png",
            "gif": "image/gif",
            "jpg": "image/jpeg",
        }.get(ext, "image/jpeg")
        st = path.stat()
        return {
            "path": path,
            "fileName": path.name,
            "contentType": content_type,
            "size": st.st_size,
            "updatedAt": int(st.st_mtime * 1000),
        }
