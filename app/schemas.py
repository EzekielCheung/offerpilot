"""数据模型（Pydantic）。

字段命名与 Java 实体经 Jackson 序列化后的 camelCase 保持一致，
前端（Next.js 静态页）可以直接复用，无需改动。
"""
from __future__ import annotations

from typing import Any, Optional

from pydantic import BaseModel, ConfigDict


class CamelModel(BaseModel):
    model_config = ConfigDict(extra="ignore", populate_by_name=True)


# ----------------------------- 账号 -----------------------------

class AccountModel(CamelModel):
    id: Optional[int] = None
    platform: Optional[str] = None
    name: Optional[str] = None
    cookie_value: Optional[str] = None
    remark: Optional[str] = None
    active: bool = False
    profile_dir: Optional[str] = None
    status: Optional[str] = None
    ban_until: int = 0
    ban_reason: Optional[str] = None
    last_used_at: int = 0
    created_at: Optional[str] = None
    updated_at: Optional[str] = None


# ----------------------------- 黑名单 -----------------------------

class BlacklistModel(CamelModel):
    id: Optional[int] = None
    platform: Optional[str] = None
    type: Optional[str] = None
    value: Optional[str] = None
    createdAt: Optional[str] = None
    updatedAt: Optional[str] = None


# ----------------------------- Boss -----------------------------

class BossConfigModel(CamelModel):
    id: Optional[int] = None
    debugger: Optional[int] = None
    waitTime: Optional[int] = None
    keywords: Optional[str] = None
    cityCode: Optional[str] = None
    industry: Optional[str] = None
    jobType: Optional[str] = None
    experience: Optional[str] = None
    degree: Optional[str] = None
    salary: Optional[str] = None
    scale: Optional[str] = None
    stage: Optional[str] = None
    sayHi: Optional[str] = None
    expectedSalaryMin: Optional[int] = None
    expectedSalaryMax: Optional[int] = None
    sendImgResume: Optional[int] = None
    allowRepeatChat: Optional[int] = None
    repeatChatMessages: Optional[str] = None
    filterDeadHr: Optional[int] = None
    deadStatus: Optional[str] = None
    createdAt: Optional[str] = None
    updatedAt: Optional[str] = None


class BossOptionModel(CamelModel):
    id: Optional[int] = None
    type: Optional[str] = None
    name: Optional[str] = None
    code: Optional[str] = None
    sortOrder: Optional[int] = None
    createdAt: Optional[str] = None
    updatedAt: Optional[str] = None


class BossJobDataModel(CamelModel):
    id: Optional[int] = None
    encryptId: Optional[str] = None
    encryptUserId: Optional[str] = None
    companyName: Optional[str] = None
    jobName: Optional[str] = None
    salary: Optional[str] = None
    location: Optional[str] = None
    experience: Optional[str] = None
    degree: Optional[str] = None
    hrName: Optional[str] = None
    hrPosition: Optional[str] = None
    hrActiveStatus: Optional[str] = None
    deliveryStatus: Optional[str] = None
    accountKey: Optional[str] = None
    jobDescription: Optional[str] = None
    jobUrl: Optional[str] = None
    recruitmentStatus: Optional[str] = None
    companyAddress: Optional[str] = None
    industry: Optional[str] = None
    introduce: Optional[str] = None
    financingStage: Optional[str] = None
    companyScale: Optional[str] = None
    createdAt: Optional[str] = None
    updatedAt: Optional[str] = None


# ----------------------------- 猎聘 -----------------------------

class LiepinConfigModel(CamelModel):
    id: Optional[int] = None
    keywords: Optional[str] = None
    city: Optional[str] = None
    salaryCode: Optional[str] = None
    experience: Optional[str] = None
    degree: Optional[str] = None
    companySize: Optional[str] = None
    activity: Optional[str] = None
    blacklist: Optional[str] = None
    sendResume: Optional[int] = None
    createdAt: Optional[str] = None
    updatedAt: Optional[str] = None


class LiepinOptionModel(CamelModel):
    id: Optional[int] = None
    type: Optional[str] = None
    name: Optional[str] = None
    code: Optional[str] = None
    sortOrder: Optional[int] = None
    createdAt: Optional[str] = None
    updatedAt: Optional[str] = None


class LiepinJobDataModel(CamelModel):
    jobId: Optional[int] = None
    jobTitle: Optional[str] = None
    jobLink: Optional[str] = None
    jobSalaryText: Optional[str] = None
    jobArea: Optional[str] = None
    jobEduReq: Optional[str] = None
    jobExpReq: Optional[str] = None
    jobPublishTime: Optional[str] = None
    compId: Optional[int] = None
    compName: Optional[str] = None
    compIndustry: Optional[str] = None
    compScale: Optional[str] = None
    hrId: Optional[str] = None
    hrName: Optional[str] = None
    hrTitle: Optional[str] = None
    hrImId: Optional[str] = None
    hrActive: Optional[str] = None
    delivered: Optional[int] = None
    createTime: Optional[str] = None
    updateTime: Optional[str] = None


# ----------------------------- 智联 -----------------------------

class ZhilianConfigModel(CamelModel):
    id: Optional[int] = None
    keywords: Optional[str] = None
    cityCode: Optional[str] = None
    salary: Optional[str] = None
    experience: Optional[str] = None
    degree: Optional[str] = None
    companySize: Optional[str] = None
    activity: Optional[str] = None
    blacklist: Optional[str] = None
    createdAt: Optional[str] = None
    updatedAt: Optional[str] = None


class ZhilianOptionModel(CamelModel):
    id: Optional[int] = None
    type: Optional[str] = None
    name: Optional[str] = None
    code: Optional[str] = None
    sortOrder: Optional[int] = None
    createdAt: Optional[str] = None
    updatedAt: Optional[str] = None


class ZhilianJobDataModel(CamelModel):
    id: Optional[int] = None
    jobId: Optional[str] = None
    jobTitle: Optional[str] = None
    jobLink: Optional[str] = None
    salary: Optional[str] = None
    location: Optional[str] = None
    experience: Optional[str] = None
    degree: Optional[str] = None
    companyName: Optional[str] = None
    deliveryStatus: Optional[str] = None
    accountKey: Optional[str] = None
    createTime: Optional[str] = None
    updateTime: Optional[str] = None


# ----------------------------- 本地判定 -----------------------------

class LocalFilterConfigModel(CamelModel):
    id: Optional[int] = None
    degree: Optional[str] = None
    experience: Optional[str] = None
    companySize: Optional[str] = None
    salaryMin: Optional[int] = None
    salaryMax: Optional[int] = None
    activity: Optional[str] = None
    relevance: Optional[int] = None
    relevanceInclude: Optional[str] = None
    updatedAt: Optional[str] = None


# ----------------------------- 通用配置 / Cookie -----------------------------

class ConfigItemModel(CamelModel):
    id: Optional[int] = None
    configKey: Optional[str] = None
    configValue: Optional[str] = None
    configType: Optional[str] = None
    category: Optional[str] = None
    description: Optional[str] = None
    createdAt: Optional[str] = None
    updatedAt: Optional[str] = None


class CookieModel(CamelModel):
    id: Optional[int] = None
    platform: Optional[str] = None
    cookieValue: Optional[str] = None
    remark: Optional[str] = None
    createdAt: Optional[str] = None
    updatedAt: Optional[str] = None


# ----------------------------- 工具函数 -----------------------------

def row_to_boss_config(row: dict[str, Any] | None) -> dict[str, Any]:
    if not row:
        return BossConfigModel().model_dump()
    return {
        "id": row.get("id"),
        "debugger": row.get("debugger"),
        "waitTime": row.get("wait_time"),
        "keywords": row.get("keywords"),
        "cityCode": row.get("city_code"),
        "industry": row.get("industry"),
        "jobType": row.get("job_type"),
        "experience": row.get("experience"),
        "degree": row.get("degree"),
        "salary": row.get("salary"),
        "scale": row.get("scale"),
        "stage": row.get("stage"),
        "sayHi": row.get("say_hi"),
        "expectedSalaryMin": row.get("expected_salary_min"),
        "expectedSalaryMax": row.get("expected_salary_max"),
        "sendImgResume": row.get("send_img_resume"),
        "allowRepeatChat": row.get("allow_repeat_chat"),
        "repeatChatMessages": row.get("repeat_chat_messages"),
        "filterDeadHr": row.get("filter_dead_hr"),
        "deadStatus": row.get("dead_status"),
        "createdAt": row.get("created_at"),
        "updatedAt": row.get("updated_at"),
    }


def row_to_boss_option(row: dict[str, Any]) -> dict[str, Any]:
    return {
        "id": row.get("id"),
        "type": row.get("type"),
        "name": row.get("name"),
        "code": row.get("code"),
        "sortOrder": row.get("sort_order"),
        "createdAt": row.get("created_at"),
        "updatedAt": row.get("updated_at"),
    }


def row_to_blacklist(row: dict[str, Any]) -> dict[str, Any]:
    return {
        "id": row.get("id"),
        "platform": row.get("platform"),
        "type": row.get("type"),
        "value": row.get("value"),
        "createdAt": row.get("created_at"),
        "updatedAt": row.get("updated_at"),
    }


def row_to_liepin_config(row: dict[str, Any] | None) -> dict[str, Any]:
    if not row:
        return LiepinConfigModel().model_dump()
    return {
        "id": row.get("id"),
        "keywords": row.get("keywords"),
        "city": row.get("city"),
        "salaryCode": row.get("salary_code"),
        "experience": row.get("experience"),
        "degree": row.get("degree"),
        "companySize": row.get("company_size"),
        "activity": row.get("activity"),
        "blacklist": row.get("blacklist"),
        "sendResume": row.get("send_resume"),
        "createdAt": row.get("created_at"),
        "updatedAt": row.get("updated_at"),
    }


def row_to_liepin_option(row: dict[str, Any]) -> dict[str, Any]:
    return {
        "id": row.get("id"),
        "type": row.get("type"),
        "name": row.get("name"),
        "code": row.get("code"),
        "sortOrder": row.get("sort_order"),
        "createdAt": row.get("created_at"),
        "updatedAt": row.get("updated_at"),
    }


def row_to_zhilian_config(row: dict[str, Any] | None) -> dict[str, Any]:
    if not row:
        return ZhilianConfigModel().model_dump()
    return {
        "id": row.get("id"),
        "keywords": row.get("keywords"),
        "cityCode": row.get("city_code"),
        "salary": row.get("salary"),
        "experience": row.get("experience"),
        "degree": row.get("degree"),
        "companySize": row.get("company_size"),
        "activity": row.get("activity"),
        "blacklist": row.get("blacklist"),
        "createdAt": row.get("created_at"),
        "updatedAt": row.get("updated_at"),
    }


def row_to_zhilian_option(row: dict[str, Any]) -> dict[str, Any]:
    return {
        "id": row.get("id"),
        "type": row.get("type"),
        "name": row.get("name"),
        "code": row.get("code"),
        "sortOrder": row.get("sort_order"),
        "createdAt": row.get("created_at"),
        "updatedAt": row.get("updated_at"),
    }


def row_to_local_filter(row: dict[str, Any] | None) -> dict[str, Any]:
    if not row:
        return {
            "id": 1,
            "degree": None,
            "experience": None,
            "companySize": None,
            "salaryMin": None,
            "salaryMax": None,
            "activity": None,
            "relevance": 1,
            "relevanceInclude": None,
            "updatedAt": None,
        }
    return {
        "id": row.get("id"),
        "degree": row.get("degree"),
        "experience": row.get("experience"),
        "companySize": row.get("company_size"),
        "salaryMin": row.get("salary_min"),
        "salaryMax": row.get("salary_max"),
        "activity": row.get("activity"),
        "relevance": row.get("relevance"),
        "relevanceInclude": row.get("relevance_include"),
        "updatedAt": row.get("updated_at"),
    }


def row_to_account(row: dict[str, Any]) -> dict[str, Any]:
    return {
        "id": row.get("id"),
        "platform": row.get("platform"),
        "name": row.get("name"),
        "cookieValue": row.get("cookie_value"),
        "remark": row.get("remark"),
        "active": bool(row.get("is_active") == 1),
        "profileDir": row.get("profile_dir"),
        "status": row.get("status"),
        "banUntil": row.get("ban_until") or 0,
        "banReason": row.get("ban_reason"),
        "lastUsedAt": row.get("last_used_at") or 0,
        "createdAt": row.get("created_at"),
        "updatedAt": row.get("updated_at"),
    }
