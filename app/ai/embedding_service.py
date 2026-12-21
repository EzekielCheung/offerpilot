"""BGE 文本向量化服务（sentence-transformers 懒加载）。"""
from __future__ import annotations

import logging
import os
import threading
from typing import Any, Dict, List, Optional

from app.ai import match_config

log = logging.getLogger(__name__)

# 常见 BGE 模型预设（未下载的模型首次使用时会从镜像自动下载）
KNOWN_BGE_MODELS: List[Dict[str, str]] = [
    {"id": "BAAI/bge-small-zh-v1.5", "label": "BGE-small-zh-v1.5（约 95MB，速度快，推荐）",
     "description": "中文语义匹配，CPU 推理快，适合日常投递匹配"},
    {"id": "BAAI/bge-base-zh-v1.5", "label": "BGE-base-zh-v1.5（约 400MB，效果更好）",
     "description": "中文语义匹配，精度更高，CPU 速度中等"},
    {"id": "BAAI/bge-large-zh-v1.5", "label": "BGE-large-zh-v1.5（约 1.3GB，效果最好）",
     "description": "中文语义匹配，精度最高，CPU 速度较慢"},
    {"id": "BAAI/bge-m3", "label": "BGE-M3（多语言长文本，约 2.2GB）",
     "description": "支持多语言与长文本检索，资源占用较大"},
]


def _is_valid_model_dir(path: str) -> bool:
    try:
        if not os.path.isdir(path):
            return False
        if not os.path.isfile(os.path.join(path, "config.json")):
            return False
        for name in ("model.safetensors", "pytorch_model.bin", "modules.json"):
            if os.path.isfile(os.path.join(path, name)):
                return True
        return False
    except Exception:
        return False


def _local_model_dirs(model_dir: str) -> List[str]:
    if not model_dir or not os.path.isdir(model_dir):
        return []
    out: List[str] = []
    try:
        for child in sorted(os.listdir(model_dir)):
            full = os.path.join(model_dir, child)
            if _is_valid_model_dir(full):
                out.append(full)
    except Exception:
        pass
    return out


def resolve_local_model_path(name: str, model_dir: str) -> str:
    """按模型名在本地模型目录中匹配模型文件夹；匹配不到则返回原名。"""
    if not model_dir or not os.path.isdir(model_dir):
        return name
    base = os.path.basename(str(name).replace("\\", "/").rstrip("/"))
    candidates = [name, base, name.replace("/", "--")]
    for candidate in candidates:
        if not candidate:
            continue
        full = os.path.join(model_dir, candidate)
        if _is_valid_model_dir(full):
            return full
    children = _local_model_dirs(model_dir)
    for child in children:
        if os.path.basename(child).lower() in (name.lower(), base.lower()):
            return child
    if len(children) == 1:
        return children[0]
    return name


def list_embedding_models(current: Optional[str] = None) -> List[Dict[str, Any]]:
    """返回可选的 BGE 模型列表：本地已下载模型 + 预设模型（未下载可自动下载）。"""
    try:
        from app import config as app_config
        model_dir = str(app_config.AI_MODEL_DIR)
    except Exception:
        model_dir = ""
    local_dirs = _local_model_dirs(model_dir)
    local_by_base = {os.path.basename(p).lower(): p for p in local_dirs}
    options: List[Dict[str, Any]] = []
    used_bases = set()
    for preset in KNOWN_BGE_MODELS:
        pid = preset["id"]
        base = os.path.basename(pid).lower()
        local_path = local_by_base.get(base) or local_by_base.get(pid.lower())
        available = bool(local_path)
        if available:
            used_bases.add(os.path.basename(local_path).lower())
        label = preset["label"]
        if available:
            label = f"{label} · 已下载"
        else:
            label = f"{label} · 未下载（首次使用自动下载）"
        options.append({
            "id": pid,
            "label": label,
            "description": preset.get("description", ""),
            "available": available,
            "source": "local" if available else "preset",
            "localPath": local_path or "",
        })
    # 本地目录中额外存在的自定义模型
    for path in local_dirs:
        base = os.path.basename(path)
        if base.lower() in used_bases:
            continue
        options.append({
            "id": base,
            "label": f"{base}（本地模型）",
            "description": "本地模型目录中的自定义模型",
            "available": True,
            "source": "local",
            "localPath": path,
        })
    cur = str(current or "").strip()
    if cur and not any(o["id"] == cur for o in options):
        options.insert(0, {
            "id": cur,
            "label": f"{cur}（当前配置）",
            "description": "当前已保存的模型配置",
            "available": os.path.isdir(cur) or bool(resolve_local_model_path(cur, model_dir) != cur),
            "source": "custom",
            "localPath": "",
        })
    return options


class EmbeddingUnavailableError(RuntimeError):
    """BGE 依赖或模型不可用。"""


class EmbeddingService:
    def __init__(self, model_name: Optional[str] = None, device: Optional[str] = None):
        self._model_name = model_name
        self._device = device
        self._model: Any = None
        self._loaded_key: Optional[tuple] = None
        self._lock = threading.RLock()

    def _resolve_settings(self) -> tuple[str, str, str]:
        cfg = match_config.load_raw_config()
        name = self._model_name or cfg.get("embeddingModel") or match_config.DEFAULT_CONFIG["embeddingModel"]
        device = self._device or cfg.get("embeddingDevice") or "cpu"
        model_dir = str(cfg.get("modelDir") or "").strip()
        return name, device, model_dir

    @staticmethod
    def _import_library():
        # 国内环境默认使用 HuggingFace 镜像，用户显式设置 HF_ENDPOINT 时以用户设置为准
        import os
        if not os.environ.get("HF_ENDPOINT"):
            os.environ["HF_ENDPOINT"] = "https://hf-mirror.com"
        try:
            from sentence_transformers import SentenceTransformer  # type: ignore
            return SentenceTransformer
        except Exception as exc:  # pragma: no cover - 依赖缺失环境
            raise EmbeddingUnavailableError(f"未安装 sentence-transformers 或 BGE 依赖不可用：{exc}") from exc

    def is_available(self) -> bool:
        name, device, _ = self._resolve_settings()
        if self._loaded_key is not None and self._loaded_key[:2] == (name, device) and self._model is not None:
            return True
        try:
            self._import_library()
            return True
        except Exception:
            return False

    def _get_model(self):
        name, device, model_dir = self._resolve_settings()
        if not model_dir:
            try:
                from app import config as app_config
                default_dir = app_config.AI_MODEL_DIR
                if default_dir.is_dir():
                    model_dir = str(default_dir)
            except Exception:
                pass
        key = (name, device, model_dir)
        with self._lock:
            if self._model is not None and self._loaded_key == key:
                return self._model
            SentenceTransformer = self._import_library()
            model_path = resolve_local_model_path(name, model_dir)
            log.info("[AI匹配] 正在加载 BGE 向量模型：%s（device=%s）", model_path, device)
            try:
                model = SentenceTransformer(model_path, device=device)
            except TypeError:
                model = SentenceTransformer(model_path)
            self._model = model
            self._loaded_key = key
            log.info("[AI匹配] BGE 向量模型加载完成：%s", name)
            return model

    def encode(self, texts: List[str]) -> List[List[float]]:
        """把文本批量转成归一化向量。失败时抛 EmbeddingUnavailableError。"""
        items = [str(t or "") for t in texts]
        if not items:
            return []
        try:
            model = self._get_model()
            vectors = model.encode(items, normalize_embeddings=True, show_progress_bar=False)
            return [[float(x) for x in vec] for vec in vectors]
        except EmbeddingUnavailableError:
            raise
        except Exception as exc:
            raise EmbeddingUnavailableError(f"BGE 向量化失败：{exc}") from exc

    def model_name(self) -> str:
        return self._resolve_settings()[0]

    def reset(self) -> None:
        """测试用：清空已加载模型。"""
        with self._lock:
            self._model = None
            self._loaded_key = None


_default_service: Optional[EmbeddingService] = None
_default_lock = threading.Lock()


def get_embedding_service() -> EmbeddingService:
    global _default_service
    with _default_lock:
        if _default_service is None:
            _default_service = EmbeddingService()
        return _default_service


def set_embedding_service(service: Optional[EmbeddingService]) -> None:
    """测试用：替换全局嵌入服务。"""
    global _default_service
    with _default_lock:
        _default_service = service
