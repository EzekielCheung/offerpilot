"""风控参数配置（对应原 RiskConfig，支持 config 表热更新）。"""
from __future__ import annotations

import logging
from typing import Dict

log = logging.getLogger(__name__)

PREFIX = "RISK_"

KEY_JOB_WAIT_MIN = "RISK_JOB_WAIT_MIN_MS"
KEY_JOB_WAIT_MAX = "RISK_JOB_WAIT_MAX_MS"
KEY_PAGE_WAIT_MIN = "RISK_PAGE_WAIT_MIN_MS"
KEY_PAGE_WAIT_MAX = "RISK_PAGE_WAIT_MAX_MS"
KEY_KEYWORD_WAIT_MIN = "RISK_KEYWORD_WAIT_MIN_MS"
KEY_KEYWORD_WAIT_MAX = "RISK_KEYWORD_WAIT_MAX_MS"
KEY_BATCH_SIZE = "RISK_BATCH_SIZE"
KEY_BATCH_REST_MIN = "RISK_BATCH_REST_MIN_MS"
KEY_BATCH_REST_MAX = "RISK_BATCH_REST_MAX_MS"
KEY_FAIL_THRESHOLD = "RISK_FAIL_BACKOFF_THRESHOLD"
KEY_FAIL_BACKOFF_MS = "RISK_FAIL_BACKOFF_MS"
KEY_STRICT_JOB_MIN = "RISK_STRICT_JOB_WAIT_MIN_MS"
KEY_STRICT_JOB_MAX = "RISK_STRICT_JOB_WAIT_MAX_MS"
KEY_STRICT_BATCH_SIZE = "RISK_STRICT_BATCH_SIZE"
KEY_SCAN_MIN = "RISK_SCAN_WAIT_MIN_MS"
KEY_SCAN_MAX = "RISK_SCAN_WAIT_MAX_MS"
# 保护性节奏（猎聘 / 智联等使用；Boss 自带小时配额与静默时段）
KEY_HOURLY_QUOTA = "RISK_HOURLY_QUOTA"
KEY_QUIET_START_HOUR = "RISK_QUIET_START_HOUR"
KEY_QUIET_END_HOUR = "RISK_QUIET_END_HOUR"
KEY_MAX_ROUND_MINUTES = "RISK_MAX_ROUND_MINUTES"


def int_from(snapshot: Dict[str, str], key: str, default_value: int) -> int:
    raw = snapshot.get(key) if snapshot else None
    if raw is None or not str(raw).strip():
        return default_value
    try:
        v = int(str(raw).strip())
        if v <= 0:
            log.warning("风控配置 %s = %s 非正数，回落默认值 %s", key, raw, default_value)
            return default_value
        return v
    except (TypeError, ValueError):
        log.warning("风控配置 %s = '%s' 不是合法整数，回落默认值 %s", key, raw, default_value)
        return default_value


def long_from(snapshot: Dict[str, str], key: str, default_value: int) -> int:
    return int_from(snapshot, key, int(default_value))


class RiskConfig:
    """风控参数读取入口；无状态，可直接实例化或通过 deps.get_risk_config() 获取。"""

    def __init__(self, config_service=None):
        self._config_service = config_service

    def _service(self):
        if self._config_service is not None:
            return self._config_service
        from app import deps
        return deps.get_config_service()

    def snapshot(self) -> Dict[str, str]:
        return self._service().get_all_configs_as_map()

    def current_values(self) -> Dict[str, str]:
        from app.workers.utils.risk_guard import RiskGuard
        all_cfg = self.snapshot()
        result: Dict[str, str] = {}
        pairs = [
            (KEY_JOB_WAIT_MIN, RiskGuard.JOB_WAIT_MIN_MS),
            (KEY_JOB_WAIT_MAX, RiskGuard.JOB_WAIT_MAX_MS),
            (KEY_PAGE_WAIT_MIN, RiskGuard.PAGE_WAIT_MIN_MS),
            (KEY_PAGE_WAIT_MAX, RiskGuard.PAGE_WAIT_MAX_MS),
            (KEY_KEYWORD_WAIT_MIN, RiskGuard.KEYWORD_WAIT_MIN_MS),
            (KEY_KEYWORD_WAIT_MAX, RiskGuard.KEYWORD_WAIT_MAX_MS),
            (KEY_BATCH_SIZE, RiskGuard.BATCH_SIZE),
            (KEY_BATCH_REST_MIN, RiskGuard.BATCH_REST_MIN_MS),
            (KEY_BATCH_REST_MAX, RiskGuard.BATCH_REST_MAX_MS),
            (KEY_FAIL_THRESHOLD, RiskGuard.FAIL_BACKOFF_THRESHOLD),
            (KEY_FAIL_BACKOFF_MS, RiskGuard.FAIL_BACKOFF_MS),
            (KEY_STRICT_JOB_MIN, RiskGuard.STRICT_JOB_WAIT_MIN_MS),
            (KEY_STRICT_JOB_MAX, RiskGuard.STRICT_JOB_WAIT_MAX_MS),
            (KEY_STRICT_BATCH_SIZE, RiskGuard.STRICT_BATCH_SIZE),
            (KEY_SCAN_MIN, RiskGuard.STRICT_SCAN_WAIT_MIN_MS),
            (KEY_SCAN_MAX, RiskGuard.STRICT_SCAN_WAIT_MAX_MS),
            (KEY_HOURLY_QUOTA, RiskGuard.HOURLY_DELIVERY_QUOTA),
            (KEY_QUIET_START_HOUR, RiskGuard.QUIET_START_HOUR),
            (KEY_QUIET_END_HOUR, RiskGuard.QUIET_END_HOUR),
            (KEY_MAX_ROUND_MINUTES, RiskGuard.MAX_ROUND_MINUTES),
        ]
        for key, default_value in pairs:
            raw = all_cfg.get(key)
            result[key] = str(default_value) if raw is None or not str(raw).strip() else str(raw)
        return result
