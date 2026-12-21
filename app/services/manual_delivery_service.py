"""人工确认后的单岗位投递队列调度服务。"""
from __future__ import annotations

import logging
import threading
from typing import Any, Dict, Optional

from app import db

log = logging.getLogger(__name__)


class ManualDeliveryService:
    def __init__(self, db_path=None, playwright_manager=None):
        self._db_path = db_path
        self._manager = playwright_manager
        self._thread: Optional[threading.Thread] = None
        self._stop_event: Optional[threading.Event] = None
        self._lock = threading.Lock()

    def _path(self):
        return self._db_path

    def _deps(self):
        from app import deps
        return deps

    def _pw(self):
        return self._manager or self._deps().get_playwright_manager()

    def start(self, stop_event: threading.Event) -> threading.Thread:
        with self._lock:
            if self._thread is not None and self._thread.is_alive():
                return self._thread
            self._stop_event = stop_event

            def loop():
                while not stop_event.is_set():
                    try:
                        self.process_once()
                    except Exception as exc:
                        log.debug("[人工投递] 队列调度异常：%s", exc)
                    stop_event.wait(2.0)

            self._thread = threading.Thread(target=loop, name="manual-delivery-dispatcher", daemon=True)
            self._thread.start()
            return self._thread

    def _platform_busy(self, platform: str) -> bool:
        deps = self._deps()
        service_getter = {
            "boss": deps.get_boss_job_service,
            "liepin": deps.get_liepin_job_service,
            "zhilian": deps.get_zhilian_job_service,
        }.get(platform)
        try:
            if service_getter and service_getter().is_running():
                return True
        except Exception:
            pass
        try:
            if self._pw().is_platform_busy(platform):
                return True
        except Exception:
            pass
        return False

    def process_once(self) -> bool:
        """处理队列中的下一条任务；返回是否处理了任务。"""
        row = db.query_one(
            "SELECT * FROM manual_delivery_queue WHERE status='queued' ORDER BY id ASC LIMIT 1",
            path=self._path())
        if not row:
            return False
        platform = str(row.get("platform") or "").lower()
        if platform not in ("boss", "liepin", "zhilian"):
            self._finish_queue(row, "failed", f"不支持的平台：{platform}")
            self._update_evaluation(row.get("evaluation_id"), "failed", f"不支持的平台：{platform}")
            return True
        if self._platform_busy(platform):
            return False

        now = db.now_iso()
        db.execute("UPDATE manual_delivery_queue SET status='running', started_at=? WHERE id=? AND status='queued'",
                   (now, row["id"]), path=self._path())
        self._update_evaluation(row.get("evaluation_id"), "delivering", "")

        try:
            ok, message = self._execute(row, platform)
        except Exception as exc:
            ok, message = False, str(exc)
        if ok:
            self._finish_queue(row, "success", message)
            self._update_evaluation(row.get("evaluation_id"), "delivered", "")
            self._mark_platform_delivered(platform, row.get("job_key"))
            log.info("[人工投递] 成功：平台=%s 岗位=%s 说明=%s", platform, row.get("job_key"), message)
        else:
            self._finish_queue(row, "failed", message)
            self._update_evaluation(row.get("evaluation_id"), "failed", message)
            log.warning("[人工投递] 失败：平台=%s 岗位=%s 原因=%s", platform, row.get("job_key"), message)
        return True

    def _execute(self, row: Dict[str, Any], platform: str):
        deps = self._deps()
        pw = self._pw()
        try:
            if not pw.is_initialized(platform):
                pw.ensure_ready(platform)
        except Exception as exc:
            return False, f"浏览器初始化失败：{exc}"
        try:
            if not pw.is_logged_in(platform):
                return False, "对应平台尚未登录，请先在平台页面完成登录后重试"
        except Exception:
            pass

        page_getter = {
            "boss": pw.get_boss_page,
            "liepin": pw.get_liepin_page,
            "zhilian": pw.get_zhilian_page,
        }[platform]

        evaluation = db.query_one("SELECT * FROM job_evaluation WHERE id=?",
                                  (row.get("evaluation_id"),), path=self._path()) or {}
        greeting = ""
        if platform == "boss":
            greeting = str(evaluation.get("suggested_greeting") or "").strip()
            if not greeting:
                try:
                    cfg = deps.get_config_service().get_boss_config()
                    greeting = str(cfg.say_hi or "").strip() if cfg else ""
                except Exception:
                    greeting = ""

        from app.workers.manual import single_job

        def task():
            page = page_getter()
            if page is None:
                return False, "浏览器页面不可用"
            if platform == "boss":
                return single_job.deliver_boss(page, evaluation or row, greeting)
            if platform == "liepin":
                return single_job.deliver_liepin(page, evaluation or row, greeting)
            return single_job.deliver_zhilian(page, evaluation or row, greeting)

        result = pw.call_on_playwright(platform, task, timeout_ms=150000)
        if isinstance(result, tuple) and len(result) == 2:
            return bool(result[0]), str(result[1])
        return bool(result), "" if result else "投递未确认"

    def _finish_queue(self, row: Dict[str, Any], status: str, error: str) -> None:
        db.execute(
            "UPDATE manual_delivery_queue SET status=?, error_message=?, finished_at=? WHERE id=?",
            (status, str(error or "")[:500], db.now_iso(), row["id"]), path=self._path())

    def _update_evaluation(self, evaluation_id: Any, status: str, error: str) -> None:
        if not evaluation_id:
            return
        db.execute(
            "UPDATE job_evaluation SET status=?, error_message=?, updated_at=? WHERE id=?",
            (status, str(error or "")[:500], db.now_iso(), evaluation_id), path=self._path())

    def _mark_platform_delivered(self, platform: str, job_key: Any) -> None:
        deps = self._deps()
        try:
            if platform == "boss":
                deps.get_boss_service().update_delivery_status(str(job_key), None, "已投递")
            elif platform == "liepin":
                deps.get_liepin_service().mark_delivered(int(str(job_key)))
            elif platform == "zhilian":
                deps.get_zhilian_service().mark_delivered_by_job_id(str(job_key))
        except Exception as exc:
            log.debug("[人工投递] 回写平台投递状态失败（忽略）：%s", exc)
