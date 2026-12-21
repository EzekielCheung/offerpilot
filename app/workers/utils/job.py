"""岗位信息模型（对应原 Job）。"""
from __future__ import annotations

from dataclasses import dataclass
from typing import Optional


@dataclass
class Job:
    href: Optional[str] = None
    jobName: Optional[str] = None
    jobArea: Optional[str] = None
    jobInfo: Optional[str] = None
    salary: Optional[str] = None
    companyTag: Optional[str] = None
    recruiter: Optional[str] = None
    companyName: Optional[str] = None
    companyInfo: Optional[str] = None
    encryptId: Optional[str] = None

    def __str__(self) -> str:
        return f"【{self.companyName}, {self.jobName}, {self.jobArea}, {self.salary}, {self.companyTag}, {self.recruiter}】"
