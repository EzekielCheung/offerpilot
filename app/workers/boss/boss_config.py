"""Boss 平台配置数据类（对应原 worker/boss/BossConfig）。"""
from __future__ import annotations

import random
from dataclasses import dataclass, field
from typing import Dict, List, Optional

DEFAULT_REPEAT_CHAT_MESSAGES = "\n".join([
    "请问是有什么顾虑需要沟通吗？",
    "我可以去贵公司面试吗？",
    "请问贵公司还招人吗？",
    "对于这个岗位有什么技术需求呢？",
    "我可以把我的简历发给您看看吗？",
    "能问一下贵公司办公地点在哪里吗？需不需要经常出差",
])


@dataclass
class BossConfig:
    repeat_chat_messages: Optional[str] = DEFAULT_REPEAT_CHAT_MESSAGES
    say_hi: Optional[str] = None
    debugger: Optional[bool] = None
    keywords: List[str] = field(default_factory=list)
    city_code: List[str] = field(default_factory=list)
    # 期望城市/区县名称白名单（None/空 表示不限城市）；用于拦截站点混入的异地岗位
    city_names: Optional[List[str]] = None
    area_filter: Optional[List[str]] = None
    area_filter_scope: Optional[List[str]] = None
    custom_city_code: Optional[Dict[str, str]] = None
    industry: List[str] = field(default_factory=list)
    experience: List[str] = field(default_factory=list)
    job_type: Optional[str] = None
    salary: List[str] = field(default_factory=list)
    degree: List[str] = field(default_factory=list)
    scale: List[str] = field(default_factory=list)
    stage: List[str] = field(default_factory=list)
    filter_dead_hr: Optional[bool] = None
    send_img_resume: Optional[bool] = None
    allow_repeat_chat: bool = False
    expected_salary: Optional[List[int]] = None
    wait_time: Optional[str] = None
    dead_status: List[str] = field(default_factory=list)

    def random_repeat_chat_message(self) -> Optional[str]:
        messages = []
        if self.repeat_chat_messages:
            messages = [line.strip() for line in self.repeat_chat_messages.splitlines() if line.strip()]
        if not messages:
            return None
        return random.choice(messages)
