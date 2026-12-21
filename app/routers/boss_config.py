"""Boss 配置控制器（对应原 BossConfigController）。"""
from __future__ import annotations

import json
import logging
import re
from typing import Any, Dict, List, Optional

from fastapi import APIRouter, Body, File, UploadFile
from fastapi.responses import JSONResponse, Response

from app import deps
from app.workers.boss.boss_config import DEFAULT_REPEAT_CHAT_MESSAGES

log = logging.getLogger(__name__)
router = APIRouter(prefix="/api/boss/config", tags=["boss-config"])


def _normalize_keywords(raw: Optional[str]) -> Optional[str]:
    if raw is None:
        return None
    s = str(raw).strip()
    if not s:
        return "[]"
    if s.startswith("[") and s.endswith("]"):
        try:
            node = json.loads(s)
            if isinstance(node, list):
                items = [str(it).strip() for it in node]
                return json.dumps(items, ensure_ascii=False, separators=(",", ":"))
        except Exception:
            pass
        s = s[1:-1]
    items = []
    for part in re.split(r"[,，]", s):
        v = part.strip()
        v = re.sub(r'^"|"$', "", v)
        if v:
            items.append(v)
    return json.dumps(items, ensure_ascii=False, separators=(",", ":"))


@router.get("")
def get_all_boss_config():
    boss_service = deps.get_boss_service()
    config = boss_service.get_first_config()
    if config is None:
        config = {"id": None, "debugger": None, "waitTime": None, "keywords": None, "cityCode": None,
                  "industry": None, "jobType": None, "experience": None, "degree": None, "salary": None,
                  "scale": None, "stage": None, "sayHi": None, "expectedSalaryMin": None,
                  "expectedSalaryMax": None, "sendImgResume": None, "allowRepeatChat": None,
                  "repeatChatMessages": None, "filterDeadHr": None, "deadStatus": None,
                  "createdAt": None, "updatedAt": None}
    if config.get("repeatChatMessages") is None:
        config["repeatChatMessages"] = DEFAULT_REPEAT_CHAT_MESSAGES
    options = {
        "city": boss_service.get_options_by_type("city"),
        "industry": boss_service.get_options_by_type("industry"),
        "experience": boss_service.get_options_by_type("experience"),
        "jobType": boss_service.get_options_by_type("jobType"),
        "salary": boss_service.get_options_by_type("salary"),
        "degree": boss_service.get_options_by_type("degree"),
        "scale": boss_service.get_options_by_type("scale"),
        "stage": boss_service.get_options_by_type("stage"),
    }
    return {
        "config": config,
        "options": options,
        "blacklist": boss_service.get_all_blacklist(),
        "resumeImage": deps.get_boss_resume_image_service().get_metadata(),
    }


@router.put("")
def update_config(config: Dict[str, Any] = Body(default_factory=dict)):
    boss_service = deps.get_boss_service()
    config = dict(config or {})
    if "keywords" in config:
        config["keywords"] = _normalize_keywords(config.get("keywords"))

    if config.get("cityCode") is not None:
        names = boss_service.to_names("city", boss_service.parse_list_string(config.get("cityCode")))
        config["cityCode"] = "[不限]" if not names else boss_service.to_bracket_list_string(names)
    for field in ("industry", "experience", "degree", "scale", "stage", "salary"):
        if config.get(field) is not None:
            names = boss_service.to_names(field, boss_service.parse_list_string(config.get(field)))
            config[field] = boss_service.to_bracket_list_string(names)
    if config.get("jobType") is not None:
        items = boss_service.parse_list_string(config.get("jobType"))
        names = boss_service.to_names("jobType", items)
        if names:
            name = names[0]
        else:
            opt = boss_service.get_option_by_type_and_code("jobType", config.get("jobType"))
            name = opt.get("name") if opt else config.get("jobType")
        config["jobType"] = name

    if config.get("id") is not None:
        return boss_service.update_config(config)
    return boss_service.save_or_update_first_selective(config)


@router.get("/options/{type}")
def get_options_by_type(type: str):
    return deps.get_boss_service().get_options_by_type(type)


@router.get("/blacklist")
def get_blacklist():
    return deps.get_boss_service().get_all_blacklist()


@router.post("/blacklist")
def add_blacklist(blacklist: Dict[str, Any] = Body(default_factory=dict)):
    value = blacklist.get("value") if blacklist.get("value") is not None else ""
    type_ = blacklist.get("type") if blacklist.get("type") is not None else "boss"
    try:
        deps.get_boss_service().add_blacklist("boss", str(type_), str(value))
    except Exception as exc:
        log.warning("添加 Boss 黑名单失败: %s", exc)
    blacklist["id"] = None
    return blacklist


@router.delete("/blacklist/{row_id}")
def delete_blacklist(row_id: int):
    boss_service = deps.get_boss_service()
    all_blacklist = boss_service.get_all_blacklist()
    entity = next((e for e in all_blacklist if e.get("id") == row_id), None)
    if entity is not None:
        return boss_service.remove_blacklist("boss", entity.get("type"), entity.get("value"))
    return False


@router.post("/resume-image")
async def upload_resume_image(file: UploadFile = File(...)):
    try:
        data = await file.read()
        deps.get_boss_resume_image_service().save(data, file.filename)
        return {
            "success": True,
            "message": "简历上传成功",
            "resumeImage": deps.get_boss_resume_image_service().get_metadata(),
        }
    except ValueError as exc:
        return JSONResponse(status_code=400, content={"success": False, "message": str(exc)})
    except Exception as exc:
        return JSONResponse(status_code=500, content={"success": False, "message": f"简历保存失败：{exc}"})


@router.get("/resume-image/content")
def get_resume_image_content():
    info = deps.get_boss_resume_image_service().get_current_image()
    if info is None:
        return JSONResponse(status_code=404, content={"success": False, "message": "未上传简历"})
    try:
        content = info["path"].read_bytes()
    except Exception as exc:
        return JSONResponse(status_code=500, content={"success": False, "message": str(exc)})
    return Response(
        content=content,
        media_type=info["contentType"],
        headers={"Cache-Control": "no-store"},
    )
