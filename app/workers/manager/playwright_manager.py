"""Playwright 浏览器管理器（对应原 PlaywrightManager）。

每个平台（boss / liepin / zhilian）各有一套独立的浏览器会话：
  - 独立的 Playwright 实例（独立 driver 连接）
  - 独立的持久化浏览器 profile（browser-data-<platform>[-a<id>][-edge]）
  - 专属单线程执行器（patchright sync API 只能在创建它的线程上调用）

平台之间完全隔离：可以同时投递、互不打断，一个浏览器关掉不影响其他平台。
"""
from __future__ import annotations

import concurrent.futures
import json
import logging
import queue
import shutil
import threading
import time
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Callable, Dict, List, Optional

from patchright.sync_api import sync_playwright

from app import config

log = logging.getLogger(__name__)


# ------------------------------------------------------------------
# 常量
# ------------------------------------------------------------------

# 默认超时时间（毫秒）
DEFAULT_TIMEOUT = 30000

# 任务在多长时间内没有任何进度打点，就判定该平台的 Playwright 线程已卡死（毫秒）
STALL_TIMEOUT_MS = 240_000

# 卡死看门狗的扫描周期（毫秒）
WATCHDOG_INTERVAL_MS = 15_000

# 短任务的等待上限（毫秒）：初始化/登录探测这类操作不该无限等
SHORT_TASK_TIMEOUT_MS = 120_000

# Playwright 调试端口
CDP_PORT = 7866

# 登录状态探针的超时（毫秒）。探针失败只代表"没看到"，绝不能拖住主流程
LOCATOR_PROBE_TIMEOUT = 5000

# 登录检测的节流参数
LOGIN_PROBE_INTERVAL_LOGGED_IN = 5_000
LOGIN_PROBE_INTERVAL_IDLE = 20_000
LOGIN_PROBE_INTERVAL_ACTIVE = 2_000
# 用户点过「登录」后，这段时间内视为"正在扫码"
LOGIN_REQUEST_WINDOW = 180_000

# 智联页头探针的超时：等不到就沿用上次结果，不能拖满 10 秒阻塞专属线程
ZHILIAN_HEADER_PROBE_TIMEOUT = 2_000

# wait_for_load_state 的超时（毫秒）
LOAD_STATE_TIMEOUT = 10_000

# Boss 登录态 Cookie：出现任意一个即视为已登录
BOSS_LOGIN_COOKIES = {"bst", "wt2", "zp_at", "geek_zp_token"}

# 平台 URL / 域名常量
BOSS_URL = "https://www.zhipin.com"
# 初始化时打开的落地页。不要用首页：实测首页要很久才返回，页面标签一直转圈，
# 期间任何 evaluate / locator 调用都可能无限期阻塞；岗位列表页在同一浏览器里秒开。
BOSS_ENTRY_URL = "https://www.zhipin.com/web/geek/jobs"
LIEPIN_URL = "https://www.liepin.com"
ZHILIAN_URL = "https://www.zhaopin.com"
BOSS_DOMAIN = "zhipin.com"
LIEPIN_DOMAIN = "liepin.com"
ZHILIAN_DOMAIN = "zhaopin.com"

DOMAIN_BY_PLATFORM = {
    "boss": BOSS_DOMAIN,
    "liepin": LIEPIN_DOMAIN,
    "zhilian": ZHILIAN_DOMAIN,
}

# Playwright 专用线程名前缀
PW_THREAD_PREFIX = "playwright-thread-"

# 浏览器启动参数（与原 Java 版本保持一致）
LAUNCH_ARGS = [
    "--start-maximized",
    # 固定中文环境，避免跟随系统语言产生不一致的浏览器指纹
    "--lang=zh-CN",
    "--disable-session-crashed-bubble",
    "--hide-crash-restore-bubble",
    "--no-first-run",
    "--no-default-browser-check",
    # TUN 模式下这两项对流量走向无效，但能保证浏览器自身不读系统代理，避免和用户的代理软件打架
    "--no-proxy-server",
    "--proxy-bypass-list=*",
    "--disable-blink-features=AutomationControlled",
]

# Python Playwright 要求的 sameSite 取值（兼容 Java 保存的大写形式）
_SAME_SITE_MAP = {
    "STRICT": "Strict",
    "LAX": "Lax",
    "NONE": "None",
}

# 未指定通道时使用配置中的默认通道
_UNSET = object()

# 单线程执行器的停止哨兵
_STOP = object()


@dataclass
class LoginStatusChange:
    """登录状态变化 DTO。"""

    platform: str
    isLoggedIn: bool
    timestamp: int

    @property
    def is_logged_in(self) -> bool:
        return self.isLoggedIn


def _now_ms() -> int:
    return int(time.time() * 1000)


def _first_line(exc: BaseException | None) -> str:
    """异常信息取第一行（Playwright 的多行 stack 塞进日志会很难读）。"""
    if exc is None:
        return "null"
    msg = str(exc)
    if not msg or not msg.strip():
        return exc.__class__.__name__
    idx = msg.find("\n")
    return msg[:idx].strip() if idx > 0 else msg.strip()


def _as_bool(value: Any, default: bool = False) -> bool:
    """兼容 Jackson asBoolean 的宽松布尔转换。"""
    if value is None:
        return default
    if isinstance(value, bool):
        return value
    if isinstance(value, (int, float)):
        return value != 0
    if isinstance(value, str):
        text = value.strip().lower()
        if text == "true":
            return True
        if text == "false":
            return False
        return default
    return bool(value)


# ------------------------------------------------------------------
# 单线程执行器
# ------------------------------------------------------------------


class _SingleThreadExecutor:
    """基于 queue.Queue + daemon 线程的单线程执行器。

    - submit(fn) 返回 concurrent.futures.Future；
    - shutdown_now() 丢弃队列中的未执行任务并通知线程退出；
    - 记录线程 ident/name，供判断"当前是否已在该平台专用线程上"。
    """

    def __init__(self, name: str):
        self.name = name
        self.thread_ident: Optional[int] = None
        self.thread_name: str = name
        self._queue: "queue.Queue[Any]" = queue.Queue()
        self._lock = threading.Lock()
        self._shutdown = False
        self.thread = threading.Thread(target=self._run, name=name, daemon=True)
        self.thread.start()

    def _run(self) -> None:
        self.thread_ident = threading.get_ident()
        while True:
            item = self._queue.get()
            if item is _STOP:
                return
            fn, future = item
            if not future.set_running_or_notify_cancel():
                # 任务在排队期间已被取消
                continue
            try:
                result = fn()
            except BaseException as exc:  # noqa: BLE001 - 需要把异常交给 Future
                future.set_exception(exc)
            else:
                future.set_result(result)

    def submit(self, fn: Callable[[], Any]) -> concurrent.futures.Future:
        future: concurrent.futures.Future = concurrent.futures.Future()
        with self._lock:
            if self._shutdown:
                raise RuntimeError("executor 已关闭")
            self._queue.put((fn, future))
        return future

    def execute(self, fn: Callable[[], Any]) -> None:
        self.submit(fn)

    def is_current_thread(self) -> bool:
        ident = self.thread_ident
        return ident is not None and threading.get_ident() == ident

    def shutdown_now(self) -> None:
        with self._lock:
            self._shutdown = True
        # 丢弃尚未执行的任务，并取消其 Future
        while True:
            try:
                item = self._queue.get_nowait()
            except queue.Empty:
                break
            if item is _STOP:
                continue
            _fn, future = item
            try:
                future.cancel()
            except Exception:
                pass
        try:
            self._queue.put_nowait(_STOP)
        except Exception:
            pass


# ------------------------------------------------------------------
# 每平台独立浏览器会话
# ------------------------------------------------------------------


class PlatformSession:
    """每平台独立浏览器会话：Playwright + 持久化 context + 唯一业务 Page + 专属线程。"""

    def __init__(self, manager: "PlaywrightManager", platform: str):
        self.manager = manager
        self.platform = platform
        # 当前会话绑定的账号；None 表示尚未解析（启动时 sync_active_account 会填）
        self.account_id: Optional[int] = None
        # 账号专属 profile 目录后缀；空串表示沿用旧的平台级 profile
        self.account_profile_dir: str = ""
        self.playwright = None
        self.context = None
        self.page = None
        self.started: bool = False
        self.closed: bool = False
        # 队列深度（排队中 + 执行中的任务数）
        self.queue_depth: int = 0
        self._depth_lock = threading.Lock()
        # 切换账号/卡死恢复时使用的同步锁（对应 Java synchronized(s)）
        self.lock = threading.RLock()
        # 专属单线程执行器；卡死恢复时会整体替换
        self.executor = _SingleThreadExecutor(f"{PW_THREAD_PREFIX}{platform}")
        # 当前在飞的任务（看门狗取消用）
        self.current_future: Optional[concurrent.futures.Future] = None
        # 最后一次进度打点时间：看门狗据此判断任务是否已经卡住
        self.last_heartbeat: int = _now_ms()

    # ----- 队列深度 -----

    def inc_queue(self) -> None:
        with self._depth_lock:
            self.queue_depth += 1

    def dec_queue(self) -> None:
        with self._depth_lock:
            self.queue_depth = max(0, self.queue_depth - 1)

    def get_queue_depth(self) -> int:
        with self._depth_lock:
            return self.queue_depth

    def set_queue_depth(self, value: int) -> None:
        with self._depth_lock:
            self.queue_depth = int(value)

    # ----- profile 目录 -----

    def user_data_dir(self) -> Path:
        account_suffix = self.account_profile_dir or ""
        return config.browser_data_dir(self.platform, account_suffix)

    # ----- 启动 / 关闭 -----

    def start(self) -> None:
        log.info("[%s] 正在启动独立浏览器（通道: %s）...", self.platform, config.BROWSER_CHANNEL)
        self.playwright = self.manager.create_playwright()
        self.manager.sanitize_profile_exit_state(self.user_data_dir())
        target_dir = self.user_data_dir()
        # 首次升级迁移：旧版是 4 平台共享 browser-data，拆分后每个平台复制一份。
        # 账号专属 profile 绝不能复制旧共享 profile —— 那会把别的账号 Cookie 带进来。
        if not self.account_profile_dir or not str(self.account_profile_dir).strip():
            self.manager.migrate_legacy_profile_if_needed(target_dir)
        try:
            self.context = self.launch_with_channel(target_dir)
        except Exception as exc:
            # 配置的通道在本机没装（比如设了 msedge 但只有 Chrome）：
            # 退到本机真实 Chrome，最后再退到自带 Chromium。
            log.warning("[%s] 用通道 %s 启动失败（%s），尝试回退到 chrome",
                        self.platform, config.BROWSER_CHANNEL, _first_line(exc))
            try:
                self.context = self.launch_with_channel(target_dir, "chrome")
                log.info("[%s] 已回退到本机 Chrome 启动", self.platform)
            except Exception as exc2:
                log.warning("[%s] Chrome 也启动失败（%s），回退到 Playwright 自带 Chromium",
                            self.platform, _first_line(exc2))
                self.context = self.launch_with_channel(target_dir, None)
        self.started = True
        self.closed = False
        self.context.on("close", self._on_context_close)

        # 持久化上下文自带的启动标签页不能复用（会无限转圈挂死），新建业务页后关掉
        startup_pages = list(self.context.pages)
        self.page = self.context.new_page()
        self.page.set_default_timeout(DEFAULT_TIMEOUT)
        for startup in startup_pages:
            try:
                startup.close()
            except Exception as exc:
                log.debug("[%s] 关闭启动空白页失败（忽略）: %s", self.platform, exc)
        log.info("✓ [%s] 浏览器已启动（独立 profile: %s）", self.platform, target_dir)

    def _on_context_close(self, *args: Any) -> None:
        self.closed = True
        log.warning("[%s] 检测到浏览器已关闭，该平台下次操作会自动重新初始化", self.platform)

    def launch_with_channel(self, user_data_dir: Path, channel: Any = _UNSET):
        """以指定通道启动持久化上下文；channel=None 表示用 Playwright 自带 Chromium。"""
        if channel is _UNSET:
            channel = config.BROWSER_CHANNEL
        options: Dict[str, Any] = {
            "headless": False,
            "slow_mo": 50,
            "no_viewport": True,
            "chromium_sandbox": True,
            # 与国内站点访问环境保持一致，降低时区 / Accept-Language 指纹异常
            "locale": "zh-CN",
            "timezone_id": "Asia/Shanghai",
            "args": list(LAUNCH_ARGS),
        }
        if channel is not None and str(channel).strip():
            options["channel"] = str(channel)
        return self.playwright.chromium.launch_persistent_context(str(user_data_dir), **options)

    def dispose_quietly(self) -> None:
        try:
            if self.page is not None:
                self.page.close()
        except Exception:
            pass
        try:
            if self.context is not None:
                self.context.close()
        except Exception:
            pass
        try:
            if self.playwright is not None:
                self.playwright.stop()
        except Exception:
            pass
        self.page = None
        self.context = None
        self.playwright = None
        self.started = False
        self.closed = True


# ------------------------------------------------------------------
# Playwright 管理器
# ------------------------------------------------------------------


class PlaywrightManager:
    """Playwright 管理器（单例，对应原 Spring Bean）。"""

    def __init__(self, cookie_service=None, account_service=None):
        self._cookie_service = cookie_service
        self._account_service = account_service

        self._sessions: Dict[str, PlatformSession] = {}
        self._sessions_lock = threading.RLock()
        self._ensure_lock = threading.RLock()

        # 兼容视图字段：由对应 PlatformSession 持有，session 重建时同步刷新
        self._boss_page = None
        self._liepin_page = None
        self._zhilian_page = None

        # 登录状态追踪（平台 -> 是否已登录）
        self._login_status: Dict[str, bool] = {}
        self._login_status_lock = threading.RLock()

        # 登录状态监听器
        self._login_status_listeners: List[Callable[[LoginStatusChange], None]] = []
        self._listeners_lock = threading.RLock()

        # 控制是否暂停各平台后台登录监控，避免与任务执行并发访问同一页面
        self._boss_monitoring_paused = False
        self._liepin_monitoring_paused = False
        self._zhilian_monitoring_paused = False

        # 各平台上一轮登录探测的时间戳，用于节流（platform -> epochMillis）
        self._last_login_probe_at: Dict[str, int] = {}

        # 用户最后一次点「登录」的时间戳。窗口期内才做高频探测。
        self._login_requested_at: Dict[str, int] = {}

    # ------------------------------------------------------------------
    # 依赖懒加载
    # ------------------------------------------------------------------

    def _cookie(self):
        if self._cookie_service is None:
            from app import deps
            self._cookie_service = deps.get_cookie_service()
        return self._cookie_service

    def _account(self):
        if self._account_service is None:
            from app import deps
            self._account_service = deps.get_account_service()
        return self._account_service

    # ------------------------------------------------------------------
    # 会话管理
    # ------------------------------------------------------------------

    def session(self, platform: str) -> PlatformSession:
        """按平台取会话（不存在则创建壳，start 时填充）。"""
        key = str(platform).lower()
        existing = self._sessions.get(key)
        if existing is not None:
            return existing
        with self._sessions_lock:
            s = self._sessions.get(key)
            if s is None:
                s = PlatformSession(self, key)
                self.sync_active_account(s)
                self._sessions[key] = s
            return s

    def sync_active_account(self, s: PlatformSession) -> None:
        """让会话的 profile 指向该平台当前激活账号。"""
        try:
            active = self._account().get_active(s.platform)
            if active is not None:
                s.account_id = active.get("id")
                s.account_profile_dir = active.get("profileDir") or ""
        except Exception as exc:
            log.debug("[%s] 读取激活账号失败，沿用默认 profile: %s", s.platform, exc)

    def switch_account(self, platform: str, account_id: int) -> None:
        """切换某平台的激活账号：关旧浏览器 → 换 profile → 重启会话 → 注入新账号 Cookie。"""
        account = self._account().get(account_id)
        if account is None:
            raise ValueError(f"账号不存在: {account_id}")
        account_platform = account.get("platform") or ""
        if account_platform.lower() != str(platform).lower():
            raise ValueError(f"账号 {account_id} 不属于平台 {platform}")
        s = self.session(platform)
        with s.lock:
            def switch_task():
                s.dispose_quietly()
                s.account_id = account.get("id")
                s.account_profile_dir = account.get("profileDir") or ""
                # 清掉上一个账号的探测节流与登录态，让新账号重新探测一次。
                # 否则旧号的 true 会残留：新号扫码成功时状态没跳变，通知和自动保存都不触发。
                key = s.platform
                self._last_login_probe_at.pop(key, None)
                self._login_requested_at.pop(key, None)
                with self._login_status_lock:
                    self._login_status.pop(key, None)
                s.start()
                self.refresh_page_fields()
                return None

            self.call_on_playwright(platform, switch_task, SHORT_TASK_TIMEOUT_MS)
            self.run_on_playwright(platform, lambda: self.setup_platform(s.platform))
            self._account().touch(account.get("id"))
            log.info("[%s] 已切换到账号「%s」(id=%s, profile 后缀=%s)", platform,
                     account.get("name"), account.get("id"), s.account_profile_dir)

    def on_playwright_thread(self, platform: str) -> bool:
        """当前线程是否是某平台的 Playwright 专用线程。"""
        s = self._sessions.get(str(platform).lower())
        if s is not None and s.executor.is_current_thread():
            return True
        return threading.current_thread().name == f"{PW_THREAD_PREFIX}{platform}"

    def call_on_playwright(self, platform: str, task: Callable[[], Any],
                           timeout_ms: int = 0) -> Any:
        """在指定平台的 Playwright 专用线程上执行并等待结果；已在该线程上时就地执行。"""
        s = self.session(platform)
        if s.executor.is_current_thread():
            return task()
        s.inc_queue()
        s.last_heartbeat = _now_ms()
        executor = s.executor

        def runner():
            s.last_heartbeat = _now_ms()
            return task()

        try:
            future = executor.submit(runner)
        except Exception:
            s.dec_queue()
            raise

        def _on_done(_fut: concurrent.futures.Future) -> None:
            # 执行器被替换（卡死恢复）后，旧任务的收尾不能影响新会话的队列深度
            if s.executor is executor:
                s.dec_queue()

        future.add_done_callback(_on_done)
        s.current_future = future

        deadline = None if timeout_ms is None or timeout_ms <= 0 else time.monotonic() + timeout_ms / 1000.0
        while True:
            if getattr(future, "_offerpilot_aborted", False):
                raise RuntimeError(f"Playwright任务因长时间无进度被中止[{s.platform}]")
            if deadline is None:
                wait = 0.5
            else:
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    try:
                        future.cancel()
                    except Exception:
                        pass
                    raise RuntimeError(f"Playwright任务等待超时[{s.platform}]")
                wait = min(0.5, remaining)
            try:
                return future.result(timeout=wait)
            except concurrent.futures.TimeoutError:
                if future.done():
                    # 任务本身抛出了 TimeoutError，按原异常向上抛
                    raise
                if getattr(future, "_offerpilot_aborted", False):
                    raise RuntimeError(f"Playwright任务因长时间无进度被中止[{s.platform}]")
                if deadline is not None and time.monotonic() >= deadline:
                    try:
                        future.cancel()
                    except Exception:
                        pass
                    raise RuntimeError(f"Playwright任务等待超时[{s.platform}]")
            except concurrent.futures.CancelledError as exc:
                if future.done() and not future.cancelled():
                    raise
                raise RuntimeError(f"Playwright任务因长时间无进度被中止[{s.platform}]") from exc

    def run_on_playwright(self, platform: str, task: Callable[[], Any]) -> None:
        """在指定平台的 Playwright 专用线程上执行并等待完成。"""
        def wrapper():
            task()
            return None

        self.call_on_playwright(platform, wrapper)

    def try_run_on_playwright(self, platform: str, task: Callable[[], Any]) -> bool:
        """给定时监控用：平台线程正忙时直接跳过这一轮，不排队、不阻塞调度线程。"""
        s = self.session(platform)
        if s.get_queue_depth() > 0:
            return False
        s.inc_queue()
        s.last_heartbeat = _now_ms()
        executor = s.executor

        def runner():
            try:
                s.last_heartbeat = _now_ms()
                try:
                    task()
                except Exception as exc:
                    log.debug("Playwright后台任务异常[%s]: %s", s.platform, exc)
            finally:
                pass

        try:
            future = executor.submit(runner)
        except Exception as exc:
            s.dec_queue()
            log.debug("Playwright后台任务提交失败[%s]: %s", s.platform, exc)
            return False

        def _on_done(_fut: concurrent.futures.Future) -> None:
            if s.executor is executor:
                s.dec_queue()

        future.add_done_callback(_on_done)
        return True

    def heartbeat(self, platform: Optional[str] = None) -> None:
        """打一次进度心跳（线程安全）。不传平台时给所有平台打心跳。"""
        now = _now_ms()
        if platform is None:
            with self._sessions_lock:
                values = list(self._sessions.values())
            for s in values:
                s.last_heartbeat = now
            return
        s = self._sessions.get(str(platform).lower())
        if s is not None:
            s.last_heartbeat = now

    def stall_watchdog(self) -> None:
        """卡死看门狗：周期性检查"有任务在飞、但很久没有进度打点"的平台。"""
        with self._sessions_lock:
            values = list(self._sessions.values())
        if not values:
            return
        now = _now_ms()
        for s in values:
            try:
                if s.get_queue_depth() <= 0:
                    continue
                idle = now - s.last_heartbeat
                if idle >= STALL_TIMEOUT_MS:
                    self.recover_stalled(s, idle)
            except Exception as exc:
                log.debug("[%s] 卡死检查异常: %s", s.platform, exc)

    def recover_stalled(self, s: PlatformSession, idle_ms: int) -> None:
        """中止卡死任务并重建该平台会话（必须换掉 executor）。"""
        with s.lock:
            # 双重检查：synchronized 期间可能已被另一轮恢复过
            if s.get_queue_depth() <= 0:
                return
            if _now_ms() - s.last_heartbeat < STALL_TIMEOUT_MS:
                return
            log.error("[%s] Playwright 任务已 %d 秒没有任何进度，判定线程卡死；中止任务并重建该平台浏览器",
                      s.platform, idle_ms // 1000)

            in_flight = s.current_future
            if in_flight is not None:
                try:
                    setattr(in_flight, "_offerpilot_aborted", True)
                except Exception:
                    pass
                try:
                    in_flight.cancel()
                except Exception:
                    pass
            stuck = s.executor
            s.executor = _SingleThreadExecutor(f"{PW_THREAD_PREFIX}{s.platform}")
            # 旧任务卡住时 finally 不会执行，queueDepth 会一直停在 >0，必须手动复位
            s.set_queue_depth(0)
            s.last_heartbeat = _now_ms()
            # 标记不可用，业务侧下一次 ensure_ready 就不会误判为"还好着"
            s.started = False
            s.closed = True
            stuck.shutdown_now()

            # 先把旧对象从会话上摘下来再异步关闭：旧连接的 close() 可能很慢，
            # 若让它和"新会话建立"同时写这几个字段，旧线程收尾时会把新 page 置空。
            old_playwright = s.playwright
            old_context = s.context
            old_page = s.page
            s.playwright = None
            s.context = None
            s.page = None

            rebuild = threading.Thread(
                target=self.rebuild_after_stall,
                args=(s, old_page, old_context, old_playwright),
                name=f"playwright-recover-{s.platform}",
                daemon=True,
            )
            rebuild.start()

    def rebuild_after_stall(self, s: PlatformSession, old_page, old_context, old_playwright) -> None:
        """卡死后的重建：关闭旧连接（限时）+ 启动新浏览器 + 重新注入 Cookie/导航。"""
        try:
            # 卡死状态下 close() 本身也可能不返回，丢到独立线程里限时等
            self.close_old_quietly(s.platform, old_page, old_context, old_playwright)

            def start_task():
                s.start()
                self.refresh_page_fields()
                return None

            self.call_on_playwright(s.platform, start_task, SHORT_TASK_TIMEOUT_MS)

            def setup_task():
                try:
                    self.setup_platform(s.platform)
                except Exception as exc:
                    log.warning("[%s] 重建后初始化页面失败（不影响后续手动发起任务）: %s", s.platform, exc)

            self.run_on_playwright(s.platform, setup_task)
            log.info("✓ [%s] 卡死后浏览器会话已重建", s.platform)
        except Exception as exc:
            log.error("[%s] 卡死后重建浏览器失败：%s。请手动关闭该平台残留的浏览器后重试", s.platform, exc)

    def close_old_quietly(self, platform: str, page, context, playwright) -> None:
        """关闭一组可能已经卡死的 Playwright 对象，最多等 5 秒。"""
        def closer():
            try:
                if page is not None:
                    page.close()
            except Exception:
                pass
            try:
                if context is not None:
                    context.close()
            except Exception:
                pass
            try:
                if playwright is not None:
                    playwright.stop()
            except Exception:
                pass

        closer_thread = threading.Thread(
            target=closer, name=f"playwright-dispose-{platform}", daemon=True)
        closer_thread.start()
        try:
            closer_thread.join(5.0)
        except Exception:
            return
        if closer_thread.is_alive():
            log.warning("[%s] 旧浏览器在 5 秒内未关闭，继续重建（旧进程可能残留；若新浏览器起不来请手动结束残留 Chrome）",
                        platform)

    # ------------------------------------------------------------------
    # profile 清理与迁移
    # ------------------------------------------------------------------

    def sanitize_profile_exit_state(self, user_data_dir: Path) -> None:
        """把持久化 profile 里的"上次崩溃退出"标记改回正常。"""
        preferences = Path(user_data_dir) / "Default" / "Preferences"
        if not preferences.is_file():
            return
        try:
            with preferences.open("r", encoding="utf-8") as fp:
                root = json.load(fp)
            if not isinstance(root, dict):
                return
            profile = root.get("profile")
            if not isinstance(profile, dict):
                return
            raw_exit_type = profile.get("exit_type", "")
            exit_type = "" if raw_exit_type is None else str(raw_exit_type)
            exited_cleanly = _as_bool(profile.get("exited_cleanly", True), True)
            if exit_type == "Normal" and exited_cleanly:
                return
            profile["exit_type"] = "Normal"
            profile["exited_cleanly"] = True
            with preferences.open("w", encoding="utf-8") as fp:
                json.dump(root, fp, ensure_ascii=False)
            log.info("已清除浏览器 profile 的崩溃退出标记（原 exit_type=%s），避免弹出\"要恢复页面吗？\"", exit_type)
        except Exception as exc:
            log.warning("清理 profile 退出状态失败（不影响启动）: %s", exc)

    def migrate_legacy_profile_if_needed(self, target_dir: Path) -> None:
        """首次拆分多浏览器时，把旧共享 profile 复制一份给该平台，保留登录态。"""
        target_dir = Path(target_dir)
        if target_dir.exists() or not config.LEGACY_SHARED_PROFILE.is_dir():
            return
        log.info("[%s] 首次多浏览器拆分：从旧共享 profile 复制登录态到 %s",
                 target_dir.name, target_dir)
        try:
            self.copy_tree(config.LEGACY_SHARED_PROFILE, target_dir, 0)
            log.info("✓ [%s] profile 迁移完成", target_dir.name)
        except Exception as exc:
            log.warning("[%s] profile 迁移失败（将以全新 profile 启动，需重新登录）: %s",
                        target_dir.name, exc)

    def copy_tree(self, source: Path, target: Path, depth: int) -> None:
        """递归复制目录，跳过缓存类目录。深度防爆。"""
        if depth > 8:
            return
        source = Path(source)
        target = Path(target)
        target.mkdir(parents=True, exist_ok=True)
        for entry in source.iterdir():
            name = entry.name
            if "Cache" in name or name == "Blob Storage" or name.startswith("."):
                continue
            dest = target / name
            if entry.is_dir():
                self.copy_tree(entry, dest, depth + 1)
            else:
                shutil.copy2(entry, dest)

    def create_playwright(self):
        """创建 Playwright 实例（patchright Python 包自带 driver，无需手工定位）。"""
        return sync_playwright().start()

    # ------------------------------------------------------------------
    # 初始化 / 重建
    # ------------------------------------------------------------------

    def init(self) -> None:
        """初始化所有平台的独立浏览器会话，各平台在自己的专用线程上并行启动。"""
        log.info("========================================")
        log.info("  初始化浏览器自动化引擎（每平台独立浏览器）")
        log.info("========================================")
        platforms = ["boss", "liepin", "zhilian"]
        futures: List[concurrent.futures.Future] = []
        with concurrent.futures.ThreadPoolExecutor(
                max_workers=len(platforms), thread_name_prefix="pw-init") as pool:
            for platform in platforms:
                futures.append(pool.submit(self._init_platform_safe, platform))
            for future in futures:
                try:
                    future.result()
                except Exception:
                    pass
        log.info("✓ 浏览器自动化引擎初始化完成（各平台独立启动）")
        log.info("========================================")

    def _init_platform_safe(self, platform: str) -> None:
        try:
            s = self.session(platform)
            self.start_session(s)
        except Exception as exc:
            log.error("[%s] 平台初始化失败（不影响其他平台）: %s", platform, _first_line(exc))

    def start_session(self, s: PlatformSession) -> None:
        """在平台自己的线程上启动会话并执行该平台的初始化。"""
        def start_task():
            if s.started and not s.closed:
                return None
            # 关闭失效的旧对象，重新拉起
            s.dispose_quietly()
            s.start()
            self.refresh_page_fields()
            return None

        # 显式上限：浏览器启动属于短任务，等超过 2 分钟说明连接或启动已经卡住
        self.call_on_playwright(s.platform, start_task, SHORT_TASK_TIMEOUT_MS)
        # 平台 setup（Cookie/导航/监控）跑在平台线程上
        self.run_on_playwright(s.platform, lambda: self.setup_platform(s.platform))

    def refresh_page_fields(self) -> None:
        with self._sessions_lock:
            boss = self._sessions.get("boss")
            liepin = self._sessions.get("liepin")
            zhilian = self._sessions.get("zhilian")
        if boss is not None:
            self._boss_page = boss.page
        if liepin is not None:
            self._liepin_page = liepin.page
        if zhilian is not None:
            self._zhilian_page = zhilian.page

    def setup_platform(self, platform: str) -> None:
        if platform == "boss":
            self.setup_boss_platform()
        elif platform == "liepin":
            self.setup_liepin_platform()
        elif platform == "zhilian":
            self.setup_zhilian_platform()
        else:
            log.warning("未知平台: %s", platform)

    # ------------------------------------------------------------------
    # 兼容视图属性 / getter
    # ------------------------------------------------------------------

    @property
    def bossPage(self):
        return self._boss_page

    @property
    def liepinPage(self):
        return self._liepin_page

    @property
    def zhilianPage(self):
        return self._zhilian_page

    @property
    def boss_page(self):
        return self._boss_page

    @property
    def liepin_page(self):
        return self._liepin_page

    @property
    def zhilian_page(self):
        return self._zhilian_page

    @property
    def sessions(self) -> Dict[str, PlatformSession]:
        return self._sessions

    def get_boss_page(self):
        return self._boss_page

    def get_liepin_page(self):
        return self._liepin_page

    def get_zhilian_page(self):
        return self._zhilian_page

    # ------------------------------------------------------------------
    # 页面探针工具
    # ------------------------------------------------------------------

    def is_visible_quick(self, locator) -> bool:
        """带超时的可见性探测（等不到就当作"没看到"）。"""
        try:
            return locator.is_visible(timeout=LOCATOR_PROBE_TIMEOUT)
        except Exception:
            return False

    def is_visible_now(self, locator) -> bool:
        """立即判断元素是否可见（不带等待超时）。"""
        try:
            first = locator.first
            return first.count() > 0 and first.is_visible()
        except Exception:
            return False

    def probe_url(self, page) -> str:
        """读页面 URL 用于日志，绝不让它抛出去。"""
        try:
            url = None if page is None else page.url
            return "?" if url is None else str(url)
        except Exception:
            return "?"

    # ------------------------------------------------------------------
    # Boss 平台初始化与登录检测
    # ------------------------------------------------------------------

    def setup_boss_platform(self) -> None:
        log.info("开始初始化Boss直聘平台...")
        # 尝试从数据库加载Boss平台Cookie到上下文
        try:
            cookie_entity = self._cookie().get_cookie_by_platform("boss")
            cookie_value = cookie_entity.get("cookieValue") if cookie_entity is not None else None
            if cookie_entity is not None and cookie_value is not None and str(cookie_value).strip():
                cookie_str = str(cookie_value)
                cookies = self.filter_cookies_by_domain(
                    self.parse_cookies_from_string(cookie_str), BOSS_DOMAIN)
                if cookies:
                    self.session("boss").context.add_cookies(
                        self._to_add_cookie_params(cookies, BOSS_DOMAIN))
                    log.info("已从数据库加载Boss Cookie并注入浏览器上下文，共 %d 条", len(cookies))
                else:
                    log.warning("解析Cookie失败，未能加载任何Cookie")
            else:
                log.info("数据库未找到Boss Cookie或值为空，跳过Cookie注入")
        except Exception as exc:
            log.warning("从数据库加载Boss Cookie失败: %s", exc)

        page = self._boss_page
        # 导航到Boss直聘岗位列表页（带重试机制）
        max_retries = 3
        navigate_success = False
        for attempt in range(1, max_retries + 1):
            try:
                page.goto(BOSS_ENTRY_URL, timeout=60000, wait_until="domcontentloaded")
                navigate_success = True
                break
            except Exception:
                # Playwright在并发导航时可能抛出异常，但页面实际已加载
                page_accessible = False
                try:
                    url = page.url
                    page_accessible = url is not None and "zhipin.com" in str(url)
                except Exception:
                    pass
                if page_accessible:
                    navigate_success = True
                    break
                if attempt < max_retries:
                    try:
                        time.sleep(2)
                    except Exception:
                        pass

        if not navigate_success:
            log.warning("Boss直聘页面导航失败")

        try:
            # 等待页面网络空闲，确保头部导航渲染完成
            try:
                page.wait_for_load_state("networkidle", timeout=LOAD_STATE_TIMEOUT)
            except Exception as exc:
                log.debug("等待Boss页面网络空闲失败: %s", exc)
        except Exception as exc:
            log.warning("Boss直聘页面导航失败: %s", exc)

        # 初始化登录状态并通知（如果有SSE连接会立即推送）
        self.set_login_status("boss", self.check_if_logged_in())
        # 设置登录状态监控
        self.setup_login_monitoring(page)

    def check_if_logged_in(self) -> bool:
        """检查Boss是否已登录。"""
        # 最可靠的信号是登录态 Cookie：不受页面渲染、跳转、加载速度影响。
        try:
            s = self.session("boss")
            if s.context is not None:
                for cookie in s.context.cookies([BOSS_URL]):
                    name = cookie.get("name") if isinstance(cookie, dict) else getattr(cookie, "name", None)
                    value = cookie.get("value") if isinstance(cookie, dict) else getattr(cookie, "value", None)
                    if name in BOSS_LOGIN_COOKIES and value is not None and str(value).strip():
                        return True
        except Exception:
            pass

        page = self._boss_page
        if page is None:
            return False

        # 更稳健的登录判断：优先检测用户头像/昵称是否可见
        try:
            user_label = page.locator("li.nav-figure span.label-text").first
            if self.is_visible_quick(user_label):
                return True
        except Exception:
            pass

        try:
            # 有些版本仅展示头像入口，无 label-text
            nav_figure = page.locator("li.nav-figure").first
            if self.is_visible_quick(nav_figure):
                return True
        except Exception:
            pass

        try:
            # 未登录时通常有"登录/注册"入口或按钮容器
            login_anchor = page.locator("li.nav-sign a, .btns").first
            if self.is_visible_quick(login_anchor):
                text = login_anchor.text_content(timeout=LOCATOR_PROBE_TIMEOUT)
                if text is not None and "登录" in str(text):
                    return False
        except Exception:
            pass

        # 无法明确检测到登录特征时，保守返回未登录
        return False

    def setup_login_monitoring(self, page) -> None:
        """设置Boss登录状态监控。"""
        def on_frame_navigated(frame):
            try:
                if frame == page.main_frame:
                    # 事件回调是在别的调用"进行中"被派发的，此时再去调 Playwright 属于重入；
                    # 除了暂停标志，还要避开前台任务运行期。
                    if not self._boss_monitoring_paused and not self.is_platform_busy("boss"):
                        # 服从节流，避免站内软跳转把探测次数放大
                        if self.should_probe_login("boss"):
                            self.check_login_status(page, "boss")
            except Exception as exc:
                log.debug("Boss页面导航事件处理异常: %s", exc)

        page.on("framenavigated", on_frame_navigated)
        log.info("boss平台登录状态监控已启用")

    # ------------------------------------------------------------------
    # 猎聘平台初始化与登录检测
    # ------------------------------------------------------------------

    def setup_liepin_platform(self) -> None:
        log.info("开始初始化猎聘平台...")
        # 尝试从数据库加载猎聘平台Cookie到上下文
        try:
            cookie_entity = self._cookie().get_cookie_by_platform("liepin")
            cookie_value = cookie_entity.get("cookieValue") if cookie_entity is not None else None
            if cookie_entity is not None and cookie_value is not None and str(cookie_value).strip():
                cookie_str = str(cookie_value)
                cookies = self.filter_cookies_by_domain(
                    self.parse_cookies_from_string(cookie_str), LIEPIN_DOMAIN)
                if cookies:
                    self.session("liepin").context.add_cookies(
                        self._to_add_cookie_params(cookies, LIEPIN_DOMAIN))
                    log.info("已从数据库加载猎聘 Cookie并注入浏览器上下文，共 %d 条", len(cookies))
                else:
                    log.warning("解析猎聘Cookie失败，未能加载任何Cookie")
            else:
                log.info("数据库未找到猎聘Cookie或值为空，跳过Cookie注入")
        except Exception as exc:
            log.warning("从数据库加载猎聘Cookie失败: %s", exc)

        page = self._liepin_page
        # 导航到猎聘首页（带重试机制）
        max_retries = 3
        navigate_success = False
        for attempt in range(1, max_retries + 1):
            try:
                page.goto(LIEPIN_URL, timeout=60000, wait_until="domcontentloaded")
                navigate_success = True
                break
            except Exception:
                page_accessible = False
                try:
                    url = page.url
                    page_accessible = url is not None and "liepin.com" in str(url)
                except Exception:
                    pass
                if page_accessible:
                    navigate_success = True
                    break
                if attempt < max_retries:
                    try:
                        time.sleep(2)
                    except Exception:
                        pass

        if not navigate_success:
            log.warning("猎聘页面导航失败")

        # 等待页面网络空闲，确保头部导航渲染完成
        try:
            page.wait_for_load_state("networkidle", timeout=LOAD_STATE_TIMEOUT)
        except Exception as exc:
            log.debug("等待猎聘页面网络空闲失败: %s", exc)

        # 初始化登录状态并通知（如果有SSE连接会立即推送）
        self.set_login_status("liepin", self.check_if_liepin_logged_in())
        # 设置登录状态监控
        self.setup_liepin_login_monitoring(page)

    def check_if_liepin_logged_in(self) -> bool:
        """检查猎聘是否已登录（纯只读探测，不允许 navigate / click）。"""
        page = self._liepin_page
        if page is None:
            return False
        try:
            # 先检查"登录/注册"入口是否可见，若可见则明确未登录
            try:
                login_entry = page.locator(
                    "#header-quick-menu-login, a[href*='login'], a[data-key='login'], "
                    "button[data-key='login'], text=/登录|注册/").first
                if self.is_visible_quick(login_entry):
                    log.debug("猎聘登录检测：登录入口可见，判定未登录")
                    return False
            except Exception:
                pass

            # 再检查已登录特征：用户信息容器或用户头像是否存在（无需强制可见）
            try:
                if page.locator("#header-quick-menu-user-info").count() > 0:
                    log.debug("猎聘登录检测：存在用户信息容器，判定已登录")
                    return True
            except Exception:
                pass

            try:
                if page.locator(
                        "img.header-quick-menu-user-photo, .header-quick-menu-user-photo").count() > 0:
                    log.debug("猎聘登录检测：存在用户头像元素，判定已登录")
                    return True
            except Exception:
                pass

            # 登录弹窗打开时页头的"登录/注册"入口会被遮挡，此时必须判未登录
            try:
                scan_login = page.locator("text=扫码登录").first
                if self.is_visible_quick(scan_login):
                    log.debug("猎聘登录检测：检测到登录弹窗，判定为未登录")
                    return False
            except Exception:
                pass
            try:
                sms_login = page.locator("text=验证码登录").first
                if self.is_visible_quick(sms_login):
                    log.debug("猎聘登录检测：检测到验证码登录弹窗，判定为未登录")
                    return False
            except Exception:
                pass

            # 兜底：若不存在登录入口且也未找到明确已登录特征，按已登录处理。
            # 但必须有前置条件：页面确实渲染出来了，否则空白页会被误判成已登录。
            try:
                login_entry_exists = page.locator(
                    "#header-quick-menu-login, a[href*='login']").count() > 0
                header_rendered = page.locator(
                    "#header-quick-menu-user-info, .header-quick-menu, header, .header").count() > 0
                if not login_entry_exists:
                    if header_rendered:
                        log.debug("猎聘登录检测：页头已渲染且无登录入口，兜底判定为已登录")
                        return True
                    # 页面还没渲染好：既不能说已登录，也不该翻转已有状态
                    with self._login_status_lock:
                        prev = self._login_status.get("liepin")
                    log.debug("猎聘登录检测：页头未渲染，沿用上次判定(%s)", prev)
                    return prev is True
            except Exception:
                pass

            # 默认未登录
            log.debug("猎聘登录检测：未匹配到明确特征，判定未登录")
            return False
        except Exception as exc:
            log.debug("猎聘登录检测异常: %s", exc)
            return False

    def setup_liepin_login_monitoring(self, page) -> None:
        """设置猎聘登录状态监控。"""
        def on_frame_navigated(frame):
            try:
                if frame == page.main_frame:
                    if not self._liepin_monitoring_paused and not self.is_platform_busy("liepin"):
                        if self.should_probe_login("liepin"):
                            self.check_liepin_login_status(page)
            except Exception as exc:
                log.debug("猎聘页面导航事件处理异常: %s", exc)

        page.on("framenavigated", on_frame_navigated)
        log.info("猎聘平台登录状态监控已启用")

    # ------------------------------------------------------------------
    # 智联招聘平台初始化与登录检测
    # ------------------------------------------------------------------

    def setup_zhilian_platform(self) -> None:
        log.info("开始初始化智联招聘平台...")
        # 尝试从数据库加载智联招聘平台Cookie到上下文
        try:
            cookie_entity = self._cookie().get_cookie_by_platform("zhilian")
            cookie_value = cookie_entity.get("cookieValue") if cookie_entity is not None else None
            if cookie_entity is not None and cookie_value is not None and str(cookie_value).strip():
                cookie_str = str(cookie_value)
                cookies = self.filter_cookies_by_domain(
                    self.parse_cookies_from_string(cookie_str), ZHILIAN_DOMAIN)
                if cookies:
                    self.session("zhilian").context.add_cookies(
                        self._to_add_cookie_params(cookies, ZHILIAN_DOMAIN))
                    log.info("已从数据库加载智联招聘 Cookie并注入浏览器上下文，共 %d 条", len(cookies))
                else:
                    log.warning("解析智联招聘Cookie失败，未能加载任何Cookie")
            else:
                log.info("数据库未找到智联招聘Cookie或值为空，跳过Cookie注入")
        except Exception as exc:
            log.warning("从数据库加载智联招聘Cookie失败: %s", exc)

        page = self._zhilian_page
        # 导航到智联招聘首页（带重试机制）
        max_retries = 3
        navigate_success = False
        for attempt in range(1, max_retries + 1):
            try:
                page.goto(ZHILIAN_URL, timeout=60000, wait_until="domcontentloaded")
                navigate_success = True
                break
            except Exception:
                page_accessible = False
                try:
                    url = page.url
                    page_accessible = url is not None and "zhaopin.com" in str(url)
                except Exception:
                    pass
                if page_accessible:
                    navigate_success = True
                    break
                if attempt < max_retries:
                    try:
                        time.sleep(2)
                    except Exception:
                        pass

        if not navigate_success:
            log.warning("智联招聘页面导航失败")

        # 等待页面加载完成
        try:
            page.wait_for_load_state("networkidle", timeout=LOAD_STATE_TIMEOUT)
        except Exception as exc:
            log.debug("等待智联页面网络空闲失败: %s", exc)

        # 初始化登录状态并通知（如果有SSE连接会立即推送）
        self.set_login_status("zhilian", self.check_if_zhilian_logged_in())
        # 设置登录状态监控
        self.setup_zhilian_login_monitoring(page)

    def check_if_zhilian_logged_in(self) -> bool:
        """检查智联招聘是否已登录。"""
        try:
            page = self._zhilian_page
            if page is None:
                return False

            # 前置守卫：页面必须确实停在智联站点、且不在登录页。
            page_url = None
            try:
                page_url = page.url
            except Exception:
                pass
            if page_url is None or "zhaopin.com" not in str(page_url) \
                    or "passport.zhaopin.com" in str(page_url):
                log.debug("智联招聘：页面不在站点首页(当前URL=%s)，判定为未登录", page_url)
                return False

            # 探针必须等"页头骨架"，绝不能等"未登录入口"（未登录入口在扫码成功后必然消失）。
            header_ready = False
            try:
                page.wait_for_selector(
                    ".home-header__right, header.home-header",
                    state="visible",
                    timeout=ZHILIAN_HEADER_PROBE_TIMEOUT,
                )
                header_ready = True
            except Exception:
                pass
            if not header_ready:
                # 登录成功后站点有时会把页面停在个人中心子站，子站页头结构跟首页不同
                if "i.zhaopin.com" in str(page_url) or "c.zhaopin.com" in str(page_url):
                    log.debug("智联招聘：当前在个人中心子站(%s)，判定为已登录", page_url)
                    return True
                # 页头确实没渲染出来：维持上一次的判定结果，避免状态抖动
                with self._login_status_lock:
                    prev = self._login_status.get("zhilian")
                log.debug("智联招聘：页头未在超时内渲染，沿用上次判定(%s)", prev)
                return prev is True

            # 未登录只有一个可靠标志：页头仍然挂着可见的"登录/注册"入口
            login_button_exists = (
                self.is_visible_now(page.locator("a.home-header__c-no-login"))
                or self.is_visible_now(page.locator(".home-header__right >> text=登录/注册"))
            )
            if login_button_exists:
                return False

            log.debug("智联招聘：页头未见『登录/注册』入口，判定为已登录")
            return True
        except Exception as exc:
            log.warning("智联招聘：检查登录状态异常: %s", exc)
            return False

    def setup_zhilian_login_monitoring(self, page) -> None:
        """设置智联招聘登录状态监控。"""
        def on_frame_navigated(frame):
            try:
                if frame == page.main_frame:
                    if not self._zhilian_monitoring_paused and not self.is_platform_busy("zhilian"):
                        if self.should_probe_login("zhilian"):
                            self.check_zhilian_login_status(page)
            except Exception as exc:
                log.debug("智联页面导航事件处理异常: %s", exc)

        page.on("framenavigated", on_frame_navigated)
        log.info("智联招聘平台登录状态监控已启用")

    # ------------------------------------------------------------------
    # 登录状态检查回调
    # ------------------------------------------------------------------

    def check_zhilian_login_status(self, page) -> None:
        try:
            is_logged_in = self.check_if_zhilian_logged_in()
            with self._login_status_lock:
                previous_status = self._login_status.get("zhilian")
            if is_logged_in:
                if previous_status is None or not previous_status:
                    self.on_zhilian_login_success()
                # 已登录就自动落库：覆盖扫码登录、Cookie 续期、切号后状态未跳变等场景
                self.auto_save_cookies_if_changed("zhilian")
        except Exception as exc:
            log.debug("检查智联招聘平台登录状态时发生异常: %s", exc)

    def check_liepin_login_status(self, page) -> None:
        try:
            is_logged_in = self.check_if_liepin_logged_in()
            with self._login_status_lock:
                previous_status = self._login_status.get("liepin")
            if is_logged_in:
                if previous_status is None or not previous_status:
                    self.on_liepin_login_success()
                # 已登录就自动落库
                self.auto_save_cookies_if_changed("liepin")
        except Exception as exc:
            log.debug("检查猎聘平台登录状态时发生异常: %s", exc)

    def check_login_status(self, page, platform: str) -> None:
        try:
            is_logged_in = False
            if platform == "boss":
                # 统一复用更稳健的Boss登录判断逻辑
                is_logged_in = self.check_if_logged_in()
            with self._login_status_lock:
                previous_status = self._login_status.get(platform)
            if is_logged_in:
                if previous_status is None or not previous_status:
                    self.on_login_success(platform)
                # 已登录就自动落库
                self.auto_save_cookies_if_changed(platform)
        except Exception as exc:
            log.debug("检查%s平台登录状态时发生异常: %s", platform, exc)

    def on_zhilian_login_success(self) -> None:
        log.info("智联招聘平台登录成功")
        self.set_login_status("zhilian", True)
        self.save_zhilian_cookies_to_database("自动保存")

    def on_liepin_login_success(self) -> None:
        log.info("猎聘平台登录成功")
        self.set_login_status("liepin", True)
        self.save_liepin_cookies_to_database("自动保存")

    def on_login_success(self, platform: str) -> None:
        log.info("%s平台登录成功", platform)
        self.set_login_status(platform, True)
        if platform == "boss":
            self.save_boss_cookies_to_database("自动保存")

    # ------------------------------------------------------------------
    # 主动触发登录
    # ------------------------------------------------------------------

    def trigger_zhilian_login(self) -> None:
        """主动触发智联招聘登录：点击二维码入口并等待登录成功跳转。"""
        try:
            # 浏览器被手动关掉后 ensure_ready 会重新拉起（该调用本身线程安全）
            self.ensure_ready("zhilian")

            def task() -> None:
                page = self._zhilian_page
                if page is None:
                    raise RuntimeError("智联招聘页面未初始化")
                # 打标：接下来一段时间内允许高频探测，尽快捕获扫码成功
                self.mark_login_requested("zhilian")

                # 导航到智联首页，确保DOM就绪
                page.goto(ZHILIAN_URL, timeout=60000, wait_until="domcontentloaded")

                # 如果看到未登录入口，尝试打开二维码登录面板
                no_login_anchor = page.locator("a.home-header__c-no-login").first
                if self.is_visible_quick(no_login_anchor):
                    # 点页头「登录/注册」，让站点自己弹出登录面板
                    try:
                        no_login_anchor.click(timeout=10_000)
                        log.info("已点击智联「登录/注册」入口")
                    except Exception as exc:
                        log.debug("点击智联登录入口失败: %s", exc)
                    # 等登录面板渲染，给站点一点时间
                    try:
                        page.wait_for_selector(
                            "div.passport-login, #J_loginWrap, div[class*='qrcode'], "
                            "img[src*='qrcode'], div.zppp-panel-normal-bar__img",
                            timeout=15_000,
                        )
                    except Exception:
                        pass
                    # 默认可能是短信/密码登录，尽量切到二维码
                    qr_toggle = page.locator("div.zppp-panel-normal-bar__img").first
                    if self.is_visible_quick(qr_toggle):
                        try:
                            qr_toggle.click(timeout=5_000)
                            log.info("已切换到智联二维码登录，等待用户扫码...")
                        except Exception as exc:
                            log.debug("切换智联二维码登录失败（不影响手动扫码）: %s", exc)
                    else:
                        log.info("智联登录面板已打开（未找到二维码切换按钮），请在浏览器窗口里扫码")
                else:
                    log.info("未检测到未登录入口，可能已登录或在其他页面")
                # 登录成功后由后台监控自动保存 Cookie 并推送状态，这里不再长阻塞等待

            self.call_on_playwright("zhilian", task)
        except Exception as exc:
            log.error("触发智联登录流程失败: %s", exc, exc_info=True)
            raise RuntimeError("触发智联登录流程失败") from exc

    def trigger_liepin_login(self) -> None:
        """触发猎聘登录：打开猎聘首页并点击"登录/注册"入口，剩下的交给用户扫码。"""
        try:
            # 同上：浏览器被关闭后先重建，避免点登录没反应（该调用本身线程安全）
            self.ensure_ready("liepin")

            def task() -> None:
                page = self._liepin_page
                if page is None:
                    raise RuntimeError("猎聘页面未初始化")
                # 打标：接下来一段时间内允许高频探测，尽快捕获扫码成功
                self.mark_login_requested("liepin")
                page.goto("https://www.liepin.com/", timeout=60000, wait_until="domcontentloaded")
                try:
                    time.sleep(2.5)
                except Exception:
                    pass

                entry = page.locator("text=登录/注册").first
                if entry.count() > 0 and self.is_visible_quick(entry):
                    entry.click(timeout=10000)
                    log.info("已点击猎聘「登录/注册」入口，请在浏览器弹窗里扫码")
                else:
                    log.warning("未找到猎聘「登录/注册」入口，请在浏览器窗口里手动点右上角登录")

                # 弹窗默认可能是验证码登录，尽量切到二维码（只在用户显式点「登录」时执行一次）
                try:
                    time.sleep(0.8)
                    qr_switch = page.locator(".switch-type-mask-img-box").first
                    if self.is_visible_quick(qr_switch):
                        qr_switch.click(timeout=5000)
                        log.info("已切换到猎聘二维码登录，等待用户扫码...")
                    else:
                        # 兼容新版页面：图片资源名包含 qrcode-btn，需要点其父级按钮
                        qr_img = page.locator("img[src*='qrcode-btn']").first
                        if qr_img.count() > 0 and self.is_visible_quick(qr_img):
                            try:
                                qr_img.click(timeout=5000)
                            except Exception:
                                parent_btn = qr_img.locator("xpath=ancestor::button[1]").first
                                if parent_btn.count() > 0 and self.is_visible_quick(parent_btn):
                                    parent_btn.click(timeout=5000)
                            log.info("已通过二维码按钮切换到猎聘扫码登录")
                except Exception as exc:
                    log.debug("猎聘二维码切换失败（不影响扫码）: %s", exc)

            self.call_on_playwright("liepin", task)
        except Exception as exc:
            log.error("触发猎聘登录失败: %s", exc, exc_info=True)
            raise RuntimeError("触发猎聘登录失败") from exc

    def trigger_boss_login(self) -> None:
        """触发Boss直聘登录：打开Boss登录页并尽量切换到二维码扫码。"""
        try:
            # 同上：浏览器被关闭后先重建，避免点登录没反应（该调用本身线程安全）
            self.ensure_ready("boss")

            def task() -> None:
                page = self._boss_page
                if page is None:
                    raise RuntimeError("Boss页面未初始化")
                # 打标：接下来一段时间内允许高频探测，尽快捕获扫码成功
                self.mark_login_requested("boss")

                page.goto(BOSS_URL + "/web/user/?ka=header-login",
                          timeout=60000, wait_until="domcontentloaded")
                try:
                    time.sleep(1.5)
                except Exception:
                    pass

                # 尝试切换到二维码登录（默认可能是短信/密码登录），多级选择器兜底
                switched = False
                try:
                    qr_switch = page.locator(".btn-sign-switch.ewm-switch").first
                    if self.is_visible_quick(qr_switch):
                        qr_switch.click()
                        switched = True
                except Exception:
                    pass
                if not switched:
                    try:
                        tip = page.get_by_text("APP扫码登录").first
                        if self.is_visible_quick(tip):
                            tip.click()
                            switched = True
                    except Exception:
                        pass
                if not switched:
                    try:
                        legacy = page.locator("li.sign-switch-tip").first
                        if self.is_visible_quick(legacy):
                            legacy.click()
                            switched = True
                    except Exception:
                        pass
                log.info("已点击 Boss 登录入口并切换到扫码登录，请在浏览器窗口扫码"
                         if switched
                         else "已打开 Boss 登录页（未找到二维码切换按钮，请在浏览器手动切换），请扫码登录")
                # 登录成功的检测交给后台登录监控

            self.call_on_playwright("boss", task)
        except Exception as exc:
            log.error("触发Boss登录失败: %s", exc, exc_info=True)
            raise RuntimeError("触发Boss登录失败") from exc

    # ------------------------------------------------------------------
    # 登录探测节流
    # ------------------------------------------------------------------

    def mark_login_requested(self, platform: str) -> None:
        """标记"用户刚点过登录"，让后台监控进入高频探测窗口。"""
        self._login_requested_at[str(platform).lower()] = _now_ms()

    def in_login_request_window(self, platform: str) -> bool:
        """判断该平台是否处于"用户刚点过登录"的高频探测窗口内。"""
        at = self._login_requested_at.get(str(platform).lower())
        if at is None:
            return False
        return _now_ms() - at < LOGIN_REQUEST_WINDOW

    def should_probe_login(self, platform: str) -> bool:
        """登录探测节流：按平台当前状态决定本轮是否真的去探测。"""
        key = str(platform).lower()
        now = _now_ms()
        with self._login_status_lock:
            logged_in = self._login_status.get(key)
        if self.in_login_request_window(key):
            interval = LOGIN_PROBE_INTERVAL_ACTIVE
        elif logged_in is True:
            interval = LOGIN_PROBE_INTERVAL_LOGGED_IN
        else:
            interval = LOGIN_PROBE_INTERVAL_IDLE
        last = self._last_login_probe_at.get(key)
        if last is not None and now - last < interval:
            return False
        self._last_login_probe_at[key] = now
        return True

    # ------------------------------------------------------------------
    # Cookie 持久化 / 清理
    # ------------------------------------------------------------------

    def _to_add_cookie_params(self, cookies: List[Dict[str, Any]], default_domain: str) -> List[Dict[str, Any]]:
        """把解析后的 Cookie 字典转换为 patchright add_cookies 需要的结构。"""
        params: List[Dict[str, Any]] = []
        for cookie in cookies or []:
            if not isinstance(cookie, dict):
                continue
            name = cookie.get("name")
            value = cookie.get("value")
            if name is None or value is None:
                continue
            param: Dict[str, Any] = {"name": str(name), "value": str(value)}
            domain = cookie.get("domain")
            if domain is not None and str(domain).strip():
                param["domain"] = str(domain)
                param["path"] = str(cookie.get("path") or "/")
            elif cookie.get("url"):
                param["url"] = str(cookie.get("url"))
            else:
                # domain 为空时用 url 形式，Playwright 要求二者至少提供一个
                param["url"] = f"https://{default_domain}"
            expires = cookie.get("expires")
            if expires is not None:
                try:
                    param["expires"] = float(expires)
                except (TypeError, ValueError):
                    pass
            if cookie.get("httpOnly") is not None:
                param["httpOnly"] = _as_bool(cookie.get("httpOnly"))
            if cookie.get("secure") is not None:
                param["secure"] = _as_bool(cookie.get("secure"))
            same_site = cookie.get("sameSite")
            if same_site:
                mapped = _SAME_SITE_MAP.get(str(same_site).upper())
                if mapped:
                    param["sameSite"] = mapped
            params.append(param)
        return params

    def save_zhilian_cookies_to_database(self, remark: str) -> None:
        """保存智联招聘Cookie到数据库。"""
        def task():
            try:
                s = self.session("zhilian")
                cookies = self.filter_cookies_by_domain(s.context.cookies(), ZHILIAN_DOMAIN)
                cookie_json = json.dumps(cookies, ensure_ascii=False)
                result = self._cookie().save_or_update_cookie("zhilian", cookie_json, remark)
                if result:
                    log.info("保存智联招聘Cookie成功，共 %d 条，remark=%s", len(cookies), remark)
            except Exception as exc:
                log.warning("保存智联招聘Cookie失败: %s", exc)

        try:
            self.call_on_playwright("zhilian", task, SHORT_TASK_TIMEOUT_MS)
        except Exception as exc:
            log.warning("保存智联招聘Cookie失败: %s", exc)

    def save_zhilian_cookies_to_db(self, remark: str) -> None:
        """主动保存智联招聘Cookie到数据库（用于调试/验证）。"""
        self.save_zhilian_cookies_to_database(remark)

    def save_liepin_cookies_to_database(self, remark: str) -> None:
        """保存猎聘Cookie到数据库。"""
        def task():
            try:
                s = self.session("liepin")
                cookies = self.filter_cookies_by_domain(s.context.cookies(), LIEPIN_DOMAIN)
                cookie_json = json.dumps(cookies, ensure_ascii=False)
                result = self._cookie().save_or_update_cookie("liepin", cookie_json, remark)
                if result:
                    log.info("保存猎聘Cookie成功，共 %d 条，remark=%s", len(cookies), remark)
            except Exception as exc:
                log.warning("保存猎聘Cookie失败: %s", exc)

        try:
            self.call_on_playwright("liepin", task, SHORT_TASK_TIMEOUT_MS)
        except Exception as exc:
            log.warning("保存猎聘Cookie失败: %s", exc)

    def save_liepin_cookies_to_db(self, remark: str) -> None:
        """主动保存猎聘Cookie到数据库（用于调试/验证）。"""
        self.save_liepin_cookies_to_database(remark)

    def save_boss_cookies_to_database(self, remark: str) -> None:
        """统一的Boss Cookie保存方法（使用JSON序列化）。"""
        def task():
            try:
                s = self.session("boss")
                cookies = self.filter_cookies_by_domain(s.context.cookies(), BOSS_DOMAIN)
                cookie_json = json.dumps(cookies, ensure_ascii=False)
                result = self._cookie().save_or_update_cookie("boss", cookie_json, remark)
                if result:
                    log.info("保存Boss Cookie成功，共 %d 条，remark=%s", len(cookies), remark)
            except Exception as exc:
                log.warning("保存Boss Cookie失败: %s", exc)

        try:
            self.call_on_playwright("boss", task, SHORT_TASK_TIMEOUT_MS)
        except Exception as exc:
            log.warning("保存Boss Cookie失败: %s", exc)

    def save_boss_cookies_to_db(self, remark: str) -> None:
        """主动保存 Boss Cookie 到数据库（用于调试/验证）。"""
        self.save_boss_cookies_to_database(remark)

    def auto_save_cookies_if_changed(self, platform: str) -> None:
        """登录态自动落库：每次登录探测确认已登录时调用，内容变化才写库。"""
        key = str(platform).lower()
        domain = DOMAIN_BY_PLATFORM.get(key)
        if domain is None:
            return

        def task():
            try:
                s = self._sessions.get(key)
                if s is None or s.context is None:
                    return
                cookie_json = json.dumps(
                    self.filter_cookies_by_domain(s.context.cookies(), domain),
                    ensure_ascii=False,
                )
                active = self._account().get_active(key)
                if active is None or cookie_json == active.get("cookieValue"):
                    return
                if self._account().save_cookie(key, cookie_json, "自动保存"):
                    log.info("[%s] 登录态已自动保存（账号：%s）", key, active.get("name"))
            except Exception as exc:
                log.debug("[%s] 自动保存登录态失败（不影响投递）: %s", key, exc)

        try:
            self.call_on_playwright(key, task, SHORT_TASK_TIMEOUT_MS)
        except Exception as exc:
            log.debug("[%s] 自动保存登录态失败（不影响投递）: %s", key, exc)

    def save_cookies_to_db(self, platform: str, remark: str) -> None:
        """统一按平台保存 Cookie 到数据库。"""
        key = str(platform).lower()
        if key == "boss":
            self.save_boss_cookies_to_database(remark)
        elif key == "liepin":
            self.save_liepin_cookies_to_database(remark)
        elif key == "zhilian":
            self.save_zhilian_cookies_to_database(remark)
        else:
            raise ValueError(f"Unsupported platform: {platform}")

    def clear_zhilian_cookies(self) -> None:
        """清理智联招聘上下文中的Cookie。"""
        def task():
            s = self._sessions.get("zhilian")
            if s is None or not s.started or s.closed or s.context is None:
                # 浏览器未运行：清 profile 持久化 Cookie，否则下次启动自动恢复登录态
                self.delete_profile_cookie_files("zhilian")
                return None
            # 独立浏览器直接全清，不会影响其他平台
            try:
                s.context.clear_cookies()
                log.info("已清理智联招聘浏览器上下文Cookie")
            except Exception as exc:
                log.warning("[zhilian] 清理上下文Cookie失败（浏览器可能已关闭）: %s", exc)
                return None

            # 清完 cookie 把页面拉回首页：否则页面仍停在登录后的个人中心，
            # 登录监控会立刻把状态判回"已登录"。
            page = self._zhilian_page
            if page is not None:
                try:
                    page.goto("https://www.zhaopin.com", timeout=30000, wait_until="networkidle")
                    # 等登录入口渲染出来，避免监控线程在页面空白期又判成"已登录"
                    try:
                        page.wait_for_selector("a.home-header__c-no-login", timeout=10000)
                    except Exception:
                        pass
                    log.info("已退出登录并把智联页面刷新回首页")
                except Exception as ne:
                    log.warning("退出登录后刷新智联首页失败: %s", ne)
            return None

        self.call_on_playwright("zhilian", task)

    def clear_liepin_cookies(self) -> None:
        """清理猎聘上下文中的Cookie。"""
        def task():
            s = self._sessions.get("liepin")
            if s is not None and s.started and not s.closed and s.context is not None:
                try:
                    s.context.clear_cookies()
                    log.info("已清理猎聘浏览器上下文中的所有Cookie")
                except Exception as exc:
                    log.warning("[liepin] 清理上下文Cookie失败（浏览器可能已关闭）: %s", exc)
                    return None
                # 清完 cookie 把页面拉回首页：否则页面 DOM 仍停留在登录后状态
                page = self._liepin_page
                if page is not None:
                    try:
                        page.goto(LIEPIN_URL, timeout=30000, wait_until="domcontentloaded")
                        log.info("已退出登录并把猎聘页面刷新回首页")
                    except Exception as ne:
                        log.warning("退出登录后刷新猎聘首页失败: %s", ne)
            else:
                self.delete_profile_cookie_files("liepin")
            return None

        self.call_on_playwright("liepin", task)

    def clear_boss_cookies(self) -> None:
        """清理Boss上下文中的Cookie（用于退出登录）。"""
        def task():
            s = self._sessions.get("boss")
            if s is not None and s.started and not s.closed and s.context is not None:
                try:
                    s.context.clear_cookies()
                    log.info("已清理Boss浏览器上下文中的所有Cookie")
                except Exception as exc:
                    log.warning("[boss] 清理上下文Cookie失败（浏览器可能已关闭）: %s", exc)
                    return None
                # 同猎聘：拉回登录页，避免登录监控按残留 DOM 立刻判回"已登录"
                page = self._boss_page
                if page is not None:
                    try:
                        page.goto(BOSS_URL + "/web/user/?ka=header-login",
                                  timeout=30000, wait_until="domcontentloaded")
                        log.info("已退出登录并把Boss页面切回登录页")
                    except Exception as ne:
                        log.warning("退出登录后刷新Boss登录页失败: %s", ne)
            else:
                # 浏览器未运行：清 profile 持久化 Cookie，否则下次启动自动恢复登录态
                self.delete_profile_cookie_files("boss")
            return None

        self.call_on_playwright("boss", task)

    # ------------------------------------------------------------------
    # 监控暂停 / 恢复
    # ------------------------------------------------------------------

    def pause_zhilian_monitoring(self) -> None:
        self._zhilian_monitoring_paused = True
        log.debug("智联招聘登录监控已暂停")

    def resume_zhilian_monitoring(self) -> None:
        self._zhilian_monitoring_paused = False
        log.debug("智联招聘登录监控已恢复")

    def pause_liepin_monitoring(self) -> None:
        self._liepin_monitoring_paused = True
        log.debug("猎聘登录监控已暂停")

    def resume_liepin_monitoring(self) -> None:
        self._liepin_monitoring_paused = False
        log.debug("猎聘登录监控已恢复")

    def pause_boss_monitoring(self) -> None:
        self._boss_monitoring_paused = True
        log.debug("Boss登录监控已暂停")

    def resume_boss_monitoring(self) -> None:
        self._boss_monitoring_paused = False
        log.debug("Boss登录监控已恢复")

    # ------------------------------------------------------------------
    # 定时任务（由主程序后台线程定期调用）
    # ------------------------------------------------------------------

    def scheduled_login_check(self) -> None:
        """定时检查登录状态（是否真正探测由 should_probe_login 按平台分级决定）。"""
        if not self._sessions:
            return
        # 每个平台在各自专用线程上检测；该平台线程正忙就跳过这一轮
        if self._liepin_page is not None and not self._liepin_monitoring_paused \
                and self.should_probe_login("liepin"):
            def liepin_task():
                try:
                    self.check_liepin_login_status(self._liepin_page)
                except Exception as exc:
                    log.debug("猎聘登录检测异常: %s", exc)

            self.try_run_on_playwright("liepin", liepin_task)

        if self._boss_page is not None and not self._boss_monitoring_paused \
                and self.should_probe_login("boss"):
            def boss_task():
                try:
                    self.check_login_status(self._boss_page, "boss")
                except Exception as exc:
                    log.debug("Boss登录检测异常: %s", exc)

            self.try_run_on_playwright("boss", boss_task)

        if self._zhilian_page is not None and not self._zhilian_monitoring_paused \
                and self.should_probe_login("zhilian"):
            def zhilian_task():
                try:
                    self.check_zhilian_login_status(self._zhilian_page)
                except Exception as exc:
                    log.debug("智联登录检测异常: %s", exc)

            self.try_run_on_playwright("zhilian", zhilian_task)

    # ------------------------------------------------------------------
    # 销毁
    # ------------------------------------------------------------------

    def destroy(self) -> None:
        """关闭所有平台的独立浏览器会话。"""
        with self._sessions_lock:
            values = list(self._sessions.values())
        log.info("开始关闭Playwright管理器（共 %d 个平台会话）...", len(values))
        for s in values:
            try:
                # patchright sync 对象只能在创建它的线程上关闭，因此提交到平台线程执行
                self.call_on_playwright(s.platform, s.dispose_quietly, 10_000)
                s.executor.shutdown_now()
                log.info("[%s] 会话已关闭", s.platform)
            except Exception as exc:
                log.error("[%s] 关闭会话时发生错误: %s", s.platform, exc)
                try:
                    s.executor.shutdown_now()
                except Exception:
                    pass
        with self._sessions_lock:
            self._sessions.clear()
        log.info("Playwright管理器关闭完成！")

    # ------------------------------------------------------------------
    # 可用性 / 忙碌状态
    # ------------------------------------------------------------------

    def is_playwright_busy(self) -> bool:
        """任意平台会话是否有前台任务在跑（投递、初始化等）。"""
        with self._sessions_lock:
            values = list(self._sessions.values())
        return any(s.get_queue_depth() > 0 for s in values)

    def is_platform_busy(self, platform: str) -> bool:
        """指定平台的 Playwright 线程是否正忙。"""
        s = self._sessions.get(str(platform).lower())
        return s is not None and s.get_queue_depth() > 0

    def is_initialized(self, platform: Optional[str] = None) -> bool:
        """检查平台会话是否已初始化；不传平台时任一平台可用即返回 True。"""
        if platform is None:
            with self._sessions_lock:
                values = list(self._sessions.values())
            for s in values:
                if not s.started or s.closed or s.page is None:
                    continue
                try:
                    if not s.page.is_closed():
                        return True
                except Exception:
                    continue
            return False

        s = self._sessions.get(str(platform).lower())
        if s is None or not s.started or s.closed or s.page is None:
            return False
        # 只判断 page != null 不够：浏览器窗口被关掉/进程崩溃后 page 对象仍非空，
        # 但 is_closed() 已经是 True。
        try:
            return not s.page.is_closed()
        except Exception:
            return False

    def ensure_ready(self, platform: Optional[str] = None) -> None:
        """确保指定平台（或不传时的所有平台）浏览器可用，已关闭则只重建该平台。"""
        with self._ensure_lock:
            if platform is not None:
                if self.is_initialized(platform):
                    return
                log.warning("[%s] 浏览器不可用（已关闭或未初始化），正在重新初始化该平台...", platform)
                s = self.session(platform)

                def start_task():
                    s.dispose_quietly()
                    s.start()
                    self.refresh_page_fields()
                    return None

                self.call_on_playwright(platform, start_task, SHORT_TASK_TIMEOUT_MS)
                self.run_on_playwright(platform, lambda: self.setup_platform(s.platform))
            else:
                # 兼容旧调用：确保所有平台可用
                for p in ("boss", "liepin", "zhilian"):
                    if not self.is_initialized(p):
                        self.ensure_ready(p)

    def get_cdp_port(self) -> int:
        return CDP_PORT

    # ------------------------------------------------------------------
    # 登录状态与监听器
    # ------------------------------------------------------------------

    def add_login_status_listener(self, listener: Callable[[LoginStatusChange], None]) -> None:
        with self._listeners_lock:
            self._login_status_listeners.append(listener)

    def remove_login_status_listener(self, listener: Callable[[LoginStatusChange], None]) -> None:
        with self._listeners_lock:
            try:
                self._login_status_listeners.remove(listener)
            except ValueError:
                pass

    def is_logged_in(self, platform: str) -> bool:
        with self._login_status_lock:
            return bool(self._login_status.get(str(platform).lower(), False))

    def set_login_status(self, platform: str, is_logged_in: bool) -> None:
        """手动设置平台登录状态（状态真正变化时更新账号状态并触发通知）。"""
        key = str(platform).lower()
        is_logged_in = bool(is_logged_in)
        with self._login_status_lock:
            previous_status = self._login_status.get(key)
            if previous_status is not None and previous_status == is_logged_in:
                return
            self._login_status[key] = is_logged_in

        # 账号管理页要显示每个账号的登录状态；DB 写入失败不能影响通知
        try:
            active = self._account().get_active(key)
            if active is not None:
                self._account().mark_status(
                    active.get("id"), "logged_in" if is_logged_in else "logged_out")
        except Exception as exc:
            log.debug("[%s] 更新账号登录状态失败: %s", key, exc)

        # 注意：这里不做任何页面引导，登录引导统一由用户点「登录」触发
        change = LoginStatusChange(
            platform=key,
            isLoggedIn=is_logged_in,
            timestamp=_now_ms(),
        )
        with self._listeners_lock:
            listeners = list(self._login_status_listeners)
        for listener in listeners:
            try:
                listener(change)
            except Exception:
                log.error("通知登录状态监听器失败: platform=%s, isLoggedIn=%s",
                          key, is_logged_in, exc_info=True)

    # ------------------------------------------------------------------
    # Cookie 解析与过滤
    # ------------------------------------------------------------------

    def parse_cookies_from_string(self, cookie_json: str) -> List[Dict[str, Any]]:
        """从 JSON 字符串解析 Cookie 列表（容错解析，跳过缺 name/value 的项）。"""
        cookies: List[Dict[str, Any]] = []
        try:
            if cookie_json is None or not str(cookie_json).strip():
                return cookies
            data = json.loads(cookie_json)
            if isinstance(data, dict):
                data = [data]
            if not isinstance(data, list):
                log.error("解析Cookie JSON失败: 顶层不是数组")
                return cookies

            for node in data:
                if not isinstance(node, dict):
                    continue
                name = node.get("name")
                value = node.get("value")
                # name 和 value 是必需的
                if name is None or value is None:
                    continue
                cookie: Dict[str, Any] = {"name": str(name), "value": str(value)}

                # 设置可选字段
                if node.get("domain") is not None:
                    cookie["domain"] = str(node.get("domain"))
                if node.get("path") is not None:
                    cookie["path"] = str(node.get("path"))
                if node.get("expires") is not None:
                    try:
                        cookie["expires"] = float(node.get("expires"))
                    except (TypeError, ValueError):
                        pass
                if node.get("httpOnly") is not None:
                    cookie["httpOnly"] = _as_bool(node.get("httpOnly"))
                if node.get("secure") is not None:
                    cookie["secure"] = _as_bool(node.get("secure"))
                if node.get("sameSite") is not None:
                    same_site = str(node.get("sameSite") or "")
                    if same_site:
                        mapped = _SAME_SITE_MAP.get(same_site.upper())
                        if mapped:
                            cookie["sameSite"] = mapped
                        else:
                            log.debug("忽略未知 sameSite 值: %s", same_site)

                cookies.append(cookie)

            log.debug("成功解析Cookie，共 %d 条", len(cookies))
        except Exception as exc:
            log.error("解析Cookie JSON失败: %s", exc, exc_info=True)

        return cookies

    def filter_cookies_by_domain(self, cookies: Optional[List[Dict[str, Any]]],
                                 domain_suffix: str) -> List[Dict[str, Any]]:
        """仅保留 domain 匹配指定后缀的 Cookie。"""
        if not cookies:
            return []
        suffix = (domain_suffix or "").lower()
        filtered: List[Dict[str, Any]] = []
        for cookie in cookies:
            if cookie is None or not isinstance(cookie, dict):
                continue
            domain = cookie.get("domain")
            if domain is None or not str(domain).strip():
                continue
            domain_lower = str(domain).lower()
            if domain_lower == suffix or domain_lower.endswith("." + suffix):
                filtered.append(cookie)
        return filtered

    # ------------------------------------------------------------------
    # 探测页 / 接管页
    # ------------------------------------------------------------------

    def delete_profile_cookie_files(self, platform: str) -> None:
        """删除浏览器 profile 里持久化的 Cookie 数据库文件（浏览器未运行时才能删）。"""
        s = self._sessions.get(str(platform).lower())
        if s is None:
            return
        directory = s.user_data_dir()
        # 新版 Chrome 在 Default/Network/Cookies，旧版在 Default/Cookies
        for cookie_file in (
            directory / "Default" / "Network" / "Cookies",
            directory / "Default" / "Cookies",
        ):
            try:
                if cookie_file.is_file():
                    cookie_file.unlink()
                    log.info("[%s] 已删除 profile 持久化Cookie文件: %s", platform, cookie_file)
            except Exception as exc:
                log.warning("[%s] 删除 profile Cookie文件失败（可能浏览器仍在运行）: %s", platform, exc)

    def new_probe_page(self, platform: str):
        """在指定平台的浏览器里新开一个临时探测页（诊断用，调用方负责关闭）。"""
        key = str(platform).lower()
        if self._sessions.get(key) is None:
            raise RuntimeError(f"[{platform}] 浏览器上下文未初始化")

        def task():
            s = self._sessions.get(key)
            if s is None or s.context is None:
                raise RuntimeError(f"[{platform}] 浏览器上下文未初始化")
            return s.context.new_page()

        return self.call_on_playwright(key, task, SHORT_TASK_TIMEOUT_MS)

    def adopt_page(self, platform: str, page) -> bool:
        """把某个已经存在的标签页"扶正"为该平台的业务页。"""
        if page is None:
            return False
        s = self.session(platform)
        if s is None or s.context is None:
            return False
        try:
            def task():
                try:
                    if page.is_closed():
                        return False
                    if page.context != s.context:
                        # 不是同一个浏览器里的页，接管它会让线程归属变得混乱
                        log.warning("[%s] 待接管的页面不属于本平台浏览器上下文，放弃接管", platform)
                        return False
                    old = s.page
                    s.page = page
                    self.refresh_page_fields()
                    log.info("[%s] 已接管新标签页作为业务页：%s（旧页保留：%s）", platform,
                             self.probe_url(page), "-" if old is None else self.probe_url(old))
                    return True
                except Exception as exc:
                    log.warning("[%s] 接管新标签页失败：%s", platform, exc)
                    return False

            return bool(self.call_on_playwright(platform, task, SHORT_TASK_TIMEOUT_MS))
        except Exception as exc:
            log.warning("[%s] 接管新标签页异常（忽略）：%s", platform, exc)
            return False


# 兼容通过 PlaywrightManager.PlatformSession 访问内部会话类
PlaywrightManager.PlatformSession = PlatformSession
