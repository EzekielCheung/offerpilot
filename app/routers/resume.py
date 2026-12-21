"""简历管理与 AI 匹配接口。"""
from __future__ import annotations

import logging
from typing import Any, Dict

from fastapi import APIRouter, Body, File, UploadFile
from fastapi.responses import JSONResponse

from app import deps

log = logging.getLogger(__name__)
router = APIRouter(prefix="/api/resume", tags=["resume"])


@router.post("/upload")
async def upload_resume(file: UploadFile = File(...)):
    try:
        data = await file.read()
        result = deps.get_resume_service().save_upload(file.filename or "resume.txt", data)
        return {"success": True, "message": "简历已上传，正在解析", "resume": result}
    except ValueError as exc:
        return JSONResponse(status_code=400, content={"success": False, "message": str(exc)})
    except Exception as exc:
        log.warning("上传简历失败：%s", exc)
        return JSONResponse(status_code=500, content={"success": False, "message": f"简历保存失败：{exc}"})


@router.get("/list")
def list_resumes():
    return {"items": deps.get_resume_service().list_resumes()}


@router.get("/active")
def get_active_resume():
    return {"resume": deps.get_resume_service().get_active()}


@router.get("/{resume_id}")
def get_resume(resume_id: int):
    item = deps.get_resume_service().get_resume(resume_id)
    if item is None:
        return JSONResponse(status_code=404, content={"success": False, "message": "简历不存在"})
    return {"resume": item}


@router.put("/{resume_id}/text")
def update_resume_text(resume_id: int, body: Dict[str, Any] = Body(default_factory=dict)):
    try:
        item = deps.get_resume_service().update_text(resume_id, str((body or {}).get("text") or ""))
        if item is None:
            return JSONResponse(status_code=404, content={"success": False, "message": "简历不存在"})
        return {"success": True, "message": "简历文本已保存，正在重新切块与向量化", "resume": item}
    except ValueError as exc:
        return JSONResponse(status_code=400, content={"success": False, "message": str(exc)})


@router.post("/{resume_id}/activate")
def activate_resume(resume_id: int):
    item = deps.get_resume_service().activate(resume_id)
    if item is None:
        return JSONResponse(status_code=404, content={"success": False, "message": "简历不存在"})
    return {"success": True, "message": "已切换为当前简历", "resume": item}


@router.post("/{resume_id}/reparse")
def reparse_resume(resume_id: int):
    item = deps.get_resume_service().reparse(resume_id)
    if item is None:
        return JSONResponse(status_code=404, content={"success": False, "message": "简历不存在"})
    return {"success": True, "message": "已开始重新解析", "resume": item}


@router.delete("/{resume_id}")
def delete_resume(resume_id: int):
    ok = deps.get_resume_service().delete(resume_id)
    if not ok:
        return JSONResponse(status_code=404, content={"success": False, "message": "简历不存在"})
    return {"success": True, "message": "简历已删除"}
