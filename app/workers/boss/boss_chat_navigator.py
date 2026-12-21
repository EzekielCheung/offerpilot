"""岗位详情 → 沟通弹窗 → 聊天页导航器（对应原 BossChatNavigator.java）。

不在此处输入或发送消息，只负责点击沟通入口、识别弹窗类型并把结果按
「是否已发出」与「是否此前已沟通过」分开表达。

2026-12-06 重构要点：
- 旧实现把「留在此页」+「继续沟通」当作"此前已沟通过"，但 Boss 投递成功通知
  也恰好是这两个按钮（标题「已向BOSS发送消息」），会误判成已沟通。
- 现在改为按弹窗标题/正文分流，并用 Outcome 区分 SENT / SENT_UNCONFIRMED /
  ALREADY_CHAT / NOT_CLICKED。
"""
from __future__ import annotations

import logging
import re
import time
from dataclasses import dataclass
from enum import Enum
from typing import Callable, List, Optional

from patchright.sync_api import Locator, Page

log = logging.getLogger(__name__)


def _now_ms() -> float:
    """单调时钟毫秒（对应 System.nanoTime() 换算毫秒）。"""
    return time.monotonic() * 1000.0


class DialogKind(Enum):
    """弹窗类型 —— 只有这三类，判不出来就明确说判不出来，不猜。"""

    # 「已向BOSS发送消息」：本次投递成功的结果通知
    SUCCESS_NOTIFY = "SUCCESS_NOTIFY"
    # 明确写了"已沟通过"之类的措辞：此前聊过
    ALREADY_CHAT = "ALREADY_CHAT"
    # 认不出：按"已发出但未确认"处理，绝不判成已沟通
    UNKNOWN = "UNKNOWN"


class Outcome(Enum):
    """一次点击的结果语义。"""

    # 消息已发出，且有确认证据（成功通知弹窗 / 进入聊天页）
    SENT = "SENT"
    # 点击已执行，但没有拿到任何确认信号 —— 投递不可逆，仍按已发出记账
    SENT_UNCONFIRMED = "SENT_UNCONFIRMED"
    # 明确此前已沟通过，本次未发出
    ALREADY_CHAT = "ALREADY_CHAT"
    # 压根没点击（停止指令 / 重复沟通开关关闭）
    NOT_CLICKED = "NOT_CLICKED"

    def sent(self) -> bool:
        """这次点击是否应当记账（投递不可逆：点下去就等于发出去了）。"""
        return self in (Outcome.SENT, Outcome.SENT_UNCONFIRMED)


@dataclass
class Chat:
    """已进入聊天页的结果。"""

    page: Page
    input: Locator
    repeat: bool


@dataclass
class Dialog:
    """识别到的沟通弹窗。"""

    button: Locator
    kind: DialogKind
    title: str
    text: str


@dataclass
class OpenResult:
    """open() 的返回值：聊天页（可选）与结果语义。"""

    chat: Optional[Chat]
    outcome: Optional[Outcome]
    evidence: str

    def sent(self) -> bool:
        return self.outcome is not None and self.outcome.sent()

    def unconfirmed(self) -> bool:
        """已点击但没有确认信号：要记账，同时打 warn 提醒可能有识别缺口。"""
        return self.outcome == Outcome.SENT_UNCONFIRMED

    def already_chat(self) -> bool:
        return self.outcome == Outcome.ALREADY_CHAT


class BossChatNavigator:
    """岗位详情 → 沟通弹窗 → 聊天页。不在此处输入或发送消息。"""

    INPUT = "div#chat-input.chat-input[contenteditable='true'], textarea.input-area"

    # 弹窗容器（2026-12-06 按真实 DOM 修正）
    DIALOG_CONTAINER = ".dialog-container:visible, .greet-boss-pop:visible, .dialog-con:visible"
    # 按钮在容器内的定位（实测 class 为 btn-sure，不同版式下也可能是 a.sure-btn）
    DIALOG_SURE_BTN = ".btn-sure:visible, a.sure-btn:visible, [class*='sure-btn']:visible"
    DIALOG_TITLE = ".dialog-title, .greet-boss-title, [class*='dialog-title'], [class*='greet-boss-title']"

    # 先定位可见的“留在此页”，再取同时包含两个按钮的最近共同祖先。
    # 排除 body/html，不能退化为全页面点击同名的岗位按钮。
    STAY = ":text-is('留在此页'):visible"
    CONFIRM_CONTAINER = (
        "xpath=ancestor::*[not(self::body or self::html) and .//*[normalize-space(.)='继续沟通']][1]"
    )

    # 投递成功通知的专属文案（2026-12-06 采样原文标题：已向BOSS发送消息）
    SUCCESS_NOTIFY_MARK = "已向BOSS发送消息"

    # 真正的"此前已沟通过"措辞（12-06 实测：已沟通岗位第二次点击直接跳对话，不弹窗；留着兜底）
    ALREADY_CHAT_MARKS = ["已沟通过", "此前已沟通", "重复沟通", "已经沟通"]

    # Boss「剩余沟通机会」提示的识别词
    QUOTA_HINT_MARK = "次沟通机会"

    def __init__(self, origin: Page, job_context: str = ""):
        self.origin = origin
        self.job_context = "" if job_context is None else job_context
        self.popups: List[Page] = []

        def _on_popup(page: Page) -> None:
            self.popups.append(page)

        self._on_popup = _on_popup
        try:
            origin.on("popup", self._on_popup)
        except Exception as exc:  # pragma: no cover
            log.debug("注册弹窗监听失败：%s", exc)

    # 支持 with 语法（对应 Java try-with-resources）
    def __enter__(self) -> "BossChatNavigator":
        return self

    def __exit__(self, exc_type, exc_val, exc_tb) -> None:
        self.close()

    # ==================== 主流程 ====================

    def open(
        self,
        button: Locator,
        repeat: bool,
        allow_repeat: bool,
        stop: Optional[Callable[[], bool]],
        timeout_ms: int,
    ) -> OpenResult:
        def _is_stopped() -> bool:
            if stop is None:
                return False
            try:
                return bool(stop())
            except Exception:
                return False

        if _is_stopped():
            return OpenResult(None, Outcome.NOT_CLICKED, "收到停止指令")
        # 上层已从按钮文案认出"继续沟通"：这是"该 BOSS 已沟通过"的证据，
        # 但这条路径不会点击，所以不是"已发出"。
        if repeat and not allow_repeat:
            return OpenResult(None, Outcome.ALREADY_CHAT, "按钮文案显示「继续沟通」")

        deadline = _now_ms() + timeout_ms
        entry_url = self._page_url(self.origin)
        click_at = _now_ms()
        click_attempted = False
        try:
            button.click(timeout=min(timeout_ms, 5_000))
            click_attempted = True
        except Exception as navigation_error:
            # 点击后页面切换也会抛异常，不能据此认为"没点下去" —— 投递不可逆。
            click_attempted = True
            log.debug("点击岗位按钮时发生页面切换，继续检查聊天入口：%s", navigation_error)

        log.info(
            "[沟通] 已点击沟通入口 | %s | 按钮%s | 点击耗时 %dms | 点击后 popups=%d | 详情页=%s",
            self.job_context,
            self._sample_button_state(button),
            self._ms_since(click_at),
            len(self.popups),
            self._short_url(entry_url),
        )

        # 点击已执行但还没任何确认信号：先按"已发出但未确认"，后面拿到证据再升级为 SENT。
        outcome = Outcome.SENT_UNCONFIRMED if click_attempted else Outcome.NOT_CLICKED
        evidence = "仅点击，无确认信号" if click_attempted else "未执行点击"

        # 弹框只在点击后的1秒内检测；聊天页面加载仍使用独立的总超时。
        confirmation_deadline = min(deadline, _now_ms() + 1_000)
        confirmation_page: Optional[Page] = None
        confirmation_url: Optional[str] = None
        confirmed = False
        # 「还剩 N 次沟通机会」提示框：点掉之后聊天页可能是自动打开的，也可能需要再点一次入口
        hint_dismissed_at = 0.0
        reclicked = False
        # 提示框检测节流：读 body 正文是重操作，循环 100ms 一次时不能每轮都读
        next_hint_check_at = 0.0
        first_sample_done = False

        while _now_ms() < deadline:
            if _is_stopped():
                return OpenResult(None, outcome, evidence + " ; 收到停止指令")
            now = _now_ms()
            check_hint = now >= next_hint_check_at
            if check_hint:
                next_hint_check_at = now + 400
            candidates: List[Page] = list(self.popups)
            if all(self._is_closed(p) for p in candidates):
                candidates.append(self.origin)
            if not first_sample_done:
                first_sample_done = True
                log.debug(
                    "[采样] 首轮扫描 | 距点击 %dms | popups=%d | 详情页参与弹窗扫描=%s | 窗口=%s",
                    self._ms_since(click_at),
                    len(self.popups),
                    any(p is self.origin for p in candidates),
                    self._popup_urls(),
                )

            # 2026-11-29 修：origin 恒参与提示框检查（提示框弹在详情页 origin 上）
            hint_hit = False
            if check_hint:
                hint_pages: List[Page] = list(candidates)
                if not self._is_closed(self.origin) and self.origin not in hint_pages:
                    hint_pages.append(self.origin)
                for hp in hint_pages:
                    if not self._is_closed(hp) and self._dismiss_quota_hint(hp):
                        hint_dismissed_at = _now_ms()
                        hint_hit = True
            if hint_hit:
                continue

            for candidate in candidates:
                if self._is_closed(candidate):
                    continue
                try:
                    dialog = (
                        self._find_dialog(candidate)
                        if (not confirmed and _now_ms() < confirmation_deadline)
                        else None
                    )
                    if dialog is not None:
                        if not confirmed:
                            log.info(
                                "[弹窗] 命中 | 类型=%s | 标题=「%s」 | 距点击 %dms | 页面=%s | 含成功通知=%s | %s | 正文=「%s」",
                                dialog.kind.name,
                                dialog.title,
                                self._ms_since(click_at),
                                "详情页" if candidate is self.origin else "新窗口",
                                self.SUCCESS_NOTIFY_MARK in dialog.text,
                                self.job_context,
                                self._shorten(dialog.text, 260),
                            )

                            if dialog.kind == DialogKind.SUCCESS_NOTIFY:
                                # 2026-12-06 核心修复（P0-1）：
                                # 「已向BOSS发送消息」= 本次投递成功通知，绝不置"已沟通"，按已发出处理。
                                outcome = Outcome.SENT
                                evidence = "成功通知：「" + dialog.title + "」"
                                confirmed = True
                                confirmation_page = candidate
                                confirmation_url = self._page_url(candidate)
                                remaining_ms = confirmation_deadline - _now_ms()
                                if self._click_quietly(dialog.button, remaining_ms):
                                    log.info(
                                        "识别为投递成功通知，已点击【继续沟通】进入聊天页（本次已发出） | %s",
                                        self.job_context,
                                    )
                                else:
                                    # 点不动也不影响记账：消息在点击「立即沟通」那一刻就发出去了
                                    log.info(
                                        "识别为投递成功通知，但【继续沟通】未点动；消息已发出，按已发出记账 | %s",
                                        self.job_context,
                                    )
                                continue

                            if dialog.kind == DialogKind.ALREADY_CHAT:
                                outcome = Outcome.ALREADY_CHAT
                                evidence = "确认框：「" + dialog.title + "」"
                                if not allow_repeat:
                                    log.info(
                                        "命中已沟通确认框（标题「%s」），重复沟通开关为关闭，跳过本岗位（不会点击确认） | %s",
                                        dialog.title,
                                        self.job_context,
                                    )
                                    return OpenResult(None, Outcome.ALREADY_CHAT, evidence)
                                confirmed = True
                                confirmation_page = candidate
                                confirmation_url = self._page_url(candidate)
                                remaining_ms = confirmation_deadline - _now_ms()
                                if not self._click_quietly(dialog.button, remaining_ms):
                                    log.warn(
                                        "弹框确认未在1秒检测窗口内完成，跳过当前岗位 | %s",
                                        self.job_context,
                                    )
                                    return OpenResult(None, Outcome.ALREADY_CHAT, evidence)
                                log.info(
                                    "已点击已沟通确认框内的【继续沟通】，等待聊天页跳转 | %s",
                                    self.job_context,
                                )
                                continue

                            # UNKNOWN：标题既不是成功通知也不是已沟通 ——
                            # 默认按"已发出但未确认"记账，且不点击（点错可能变成重复沟通）。
                            outcome = Outcome.SENT_UNCONFIRMED
                            evidence = "未识别弹窗：「" + dialog.title + "」"
                            confirmed = True
                            confirmation_page = candidate
                            confirmation_url = self._page_url(candidate)
                            log.warn(
                                "命中未识别弹窗，按【已发出但未确认】记账，不判为已沟通、不点击确认 | %s | 正文=「%s」",
                                self.job_context,
                                self._shorten(dialog.text, 260),
                            )
                            continue
                        continue
                    if (
                        confirmed
                        and candidate is confirmation_page
                        and self._page_url(candidate) == confirmation_url
                    ):
                        continue
                    if repeat and candidate is self.origin and self._page_url(candidate) == entry_url:
                        continue
                    # 每轮新建定位器，避免导航后继续使用旧 frame 的输入框。
                    input_locator = candidate.locator(self.INPUT).first
                    if input_locator.is_visible() and input_locator.is_editable(timeout=500):
                        log.debug(
                            "[采样] 进入聊天页 | 页面=%s | 距点击 %dms | popups=%d",
                            "详情页" if candidate is self.origin else "新窗口",
                            self._ms_since(click_at),
                            len(self.popups),
                        )
                        return OpenResult(
                            Chat(candidate, input_locator, repeat),
                            Outcome.SENT,
                            evidence + " ; 已进入聊天页",
                        )
                except Exception as navigation_error:
                    log.debug("聊天页正在切换，继续等待：%s", navigation_error)

            pump: Optional[Page] = None
            if not self._is_closed(self.origin):
                pump = self.origin
            else:
                for p in self.popups:
                    if not self._is_closed(p):
                        pump = p
                        break
            if pump is None:
                # 所有窗口都没了：放弃本岗位（不再空等超时）
                log.warn("聊天页所有窗口都已关闭，放弃本岗位（不再空等超时） | %s", self.job_context)
                return OpenResult(None, outcome, evidence + " ; 窗口全部关闭")
            try:
                pump.wait_for_timeout(100)
            except Exception as navigation_error:
                log.debug("等待聊天页时页面已切换：%s", navigation_error)

        # 兜底：整个超时窗口内提示框可能比入口按钮晚出现，或点掉后又弹了一次
        if not reclicked and not self._is_closed(self.origin):
            reclicked = True
            if hint_dismissed_at > 0:
                try:
                    button.click(timeout=3_000)
                except Exception as e:
                    log.debug("提示框点掉后重点入口失败：%s", e)
            retry_deadline = _now_ms() + 5_000
            while _now_ms() < retry_deadline:
                if _is_stopped():
                    return OpenResult(None, outcome, evidence + " ; 收到停止指令")
                # 重试窗口里同样要判弹窗：它可能晚于 1 秒窗口才出现。
                for candidate in list(self.popups):
                    if self._is_closed(candidate):
                        continue
                    try:
                        dialog = self._find_dialog(candidate)
                        if dialog is not None:
                            if dialog.kind == DialogKind.SUCCESS_NOTIFY:
                                outcome = Outcome.SENT
                                evidence = "成功通知（重试窗口）：「" + dialog.title + "」"
                                self._click_quietly(dialog.button, 3_000)
                            elif dialog.kind == DialogKind.ALREADY_CHAT:
                                outcome = Outcome.ALREADY_CHAT
                                evidence = "确认框（重试窗口）：「" + dialog.title + "」"
                                if not allow_repeat:
                                    log.info(
                                        "重试窗口内命中已沟通确认框，重复沟通开关为关闭，跳过本岗位（不会点击确认） | %s",
                                        self.job_context,
                                    )
                                    return OpenResult(None, Outcome.ALREADY_CHAT, evidence)
                            else:
                                outcome = Outcome.SENT_UNCONFIRMED
                                evidence = "未识别弹窗（重试窗口）：「" + dialog.title + "」"
                                log.warn(
                                    "重试窗口命中未识别弹窗，按【已发出但未确认】记账 | %s | 正文=「%s」",
                                    self.job_context,
                                    self._shorten(dialog.text, 260),
                                )
                    except Exception:
                        pass
                for candidate in list(self.popups):
                    if self._is_closed(candidate):
                        continue
                    try:
                        if self._dismiss_quota_hint(candidate):
                            continue
                        input_locator = candidate.locator(self.INPUT).first
                        if input_locator.is_visible() and input_locator.is_editable(timeout=500):
                            log.debug(
                                "[采样] 重试窗口进入聊天页 | 距点击 %dms | popups=%d",
                                self._ms_since(click_at),
                                len(self.popups),
                            )
                            log.info("提示框点掉后重新进入聊天页成功 | %s", self.job_context)
                            return OpenResult(
                                Chat(candidate, input_locator, repeat),
                                Outcome.SENT,
                                evidence + " ; 重试进入聊天页",
                            )
                    except Exception:
                        pass
                # 重试窗口里 detail 页（origin）也要扫，弹窗就在这一页上
                if not self._is_closed(self.origin) and self._dismiss_quota_hint(self.origin):
                    log.info("重试窗口内点掉详情页上的提示框 | %s", self.job_context)
                    continue
                try:
                    self.origin.wait_for_timeout(100)
                except Exception:
                    pass

        if outcome.sent():
            log.warn(
                "[沟通] 未进入聊天页，但点击已生效，按【%s】记账 | %s | 证据：%s",
                outcome.name,
                self.job_context,
                evidence,
            )
        else:
            log.warn(
                "[沟通] 等待聊天页超时且无发出证据 | %s | 结果=%s | popups=%d | 详情页存活=%s",
                self.job_context,
                outcome.name,
                len(self.popups),
                not self._is_closed(self.origin),
            )
        return OpenResult(None, outcome, evidence + " ; 未进入聊天页")

    # ==================== 采样辅助（只读，不参与任何判定） ====================

    @staticmethod
    def _ms_since(start_ms: float) -> int:
        return int(_now_ms() - start_ms)

    @staticmethod
    def _page_url(page: Page) -> str:
        try:
            url = page.url
            return "" if url is None else url
        except Exception:
            return ""

    @staticmethod
    def _is_closed(page: Page) -> bool:
        try:
            return page.is_closed()
        except Exception:
            return True

    @staticmethod
    def _short_url(url: Optional[str]) -> str:
        if url is None:
            return "null"
        return url[:130] + "…" if len(url) > 130 else url

    @staticmethod
    def _shorten(text: Optional[str], max_len: int) -> str:
        if text is None:
            return "null"
        one = re.sub(r"\s+", " ", text).strip()
        return one[:max_len] + "…" if len(one) > max_len else one

    def _click_quietly(self, locator: Optional[Locator], timeout_ms: float) -> bool:
        if locator is None:
            return False
        try:
            budget = max(300.0, min(timeout_ms if timeout_ms > 0 else 3_000.0, 3_000.0))
            locator.click(timeout=budget)
            return True
        except Exception as e:
            log.debug("点击弹窗按钮失败（忽略）：%s", e)
            return False

    def _popup_urls(self) -> str:
        if not self.popups:
            return "无"
        parts: List[str] = []
        for popup in self.popups:
            try:
                parts.append("[已关闭]" if self._is_closed(popup) else self._short_url(self._page_url(popup)))
                parts.append(" ; ")
            except Exception:
                parts.append("[读取失败] ; ")
        return "".join(parts)

    @staticmethod
    def _sample_button_state(button: Locator) -> str:
        try:
            state = button.evaluate(
                r"""
                (el) => {
                  const text = ((el.innerText || el.textContent || '').replace(/\s+/g, ' ')).trim();
                  const href = el.getAttribute('href') || '';
                  return '文案「' + text + '」 class=' + String(el.className || '')
                         + (href ? ' href=' + href : '');
                }
                """
            )
            return str(state)
        except Exception as e:
            return "读取按钮失败(" + str(e) + ")"

    # ==================== 弹窗定位与分类 ====================

    def _find_dialog(self, page: Page) -> Optional[Dialog]:
        dialog = self._find_dialog_by_container(page)
        if dialog is not None:
            return dialog
        return self._find_dialog_by_stay_fallback(page)

    def _find_dialog_by_container(self, page: Page) -> Optional[Dialog]:
        containers = page.locator(self.DIALOG_CONTAINER)
        try:
            count = containers.count()
        except Exception:
            return None
        for i in range(count):
            container = containers.nth(i)
            try:
                if not container.is_visible():
                    continue
                text = self._safe_inner_text(container)
                if not text:
                    continue
                sure = container.locator(self.DIALOG_SURE_BTN).first
                if not self._exists(sure):
                    continue
                if self._safe_text(sure) != "继续沟通":
                    continue
                return Dialog(sure, self._classify(text), self._title_of(container, text), text)
            except Exception:
                continue
        return None

    def _find_dialog_by_stay_fallback(self, page: Page) -> Optional[Dialog]:
        try:
            stays = page.locator(self.STAY)
            count = stays.count()
            for i in range(count):
                container = stays.nth(i).locator(self.CONFIRM_CONTAINER)
                confirm = container.locator(
                    "xpath=.//*[normalize-space(.)='继续沟通'][not(.//*[normalize-space(.)='继续沟通'])]"
                ).first
                if not self._exists(confirm) or not confirm.is_visible():
                    continue
                text = self._safe_inner_text(container)
                if not text:
                    continue
                return Dialog(confirm, self._classify(text), self._title_of(container, text), text)
        except Exception:
            pass
        return None

    def _classify(self, text: Optional[str]) -> DialogKind:
        """按正文分类。顺序很重要：成功通知优先。"""
        if text is None or text == "":
            return DialogKind.UNKNOWN
        if self.SUCCESS_NOTIFY_MARK in text:
            return DialogKind.SUCCESS_NOTIFY
        for mark in self.ALREADY_CHAT_MARKS:
            if mark in text:
                return DialogKind.ALREADY_CHAT
        return DialogKind.UNKNOWN

    def _title_of(self, container: Locator, fallback_text: str) -> str:
        """取标题节点文本；取不到就退化成正文首行。"""
        try:
            title = container.locator(self.DIALOG_TITLE).first
            if self._exists(title):
                t = self._safe_text(title)
                if t:
                    return self._shorten(t, 60)
        except Exception:
            pass
        one = re.sub(r"\s+", " ", fallback_text).strip()
        cut = one.find(" ")
        head = one[:cut] if cut > 0 else one
        return self._shorten(head, 60)

    @staticmethod
    def _exists(locator: Locator) -> bool:
        try:
            return locator.count() > 0
        except Exception:
            return False

    @staticmethod
    def _safe_text(locator: Locator) -> str:
        try:
            text = locator.text_content()
            return "" if text is None else re.sub(r"\s+", " ", text).strip()
        except Exception:
            return ""

    @staticmethod
    def _safe_inner_text(locator: Locator) -> str:
        try:
            text = locator.inner_text(timeout=800)
            return "" if text is None else re.sub(r"\s+", " ", text).strip()
        except Exception:
            return ""

    def _dismiss_quota_hint(self, page: Page) -> bool:
        """点掉「今天已与 M 位BOSS沟通，还剩 N 次沟通机会。」提示框。"""
        try:
            result = page.evaluate(
                r"""
                (mark) => {
                  const body = document.body;
                  if (!body) return 'no-body';
                  const text = body.innerText || '';
                  if (!text.includes(mark)) return 'no-mark';
                  const visible = (el) => {
                    if (!el.getClientRects().length) return false;
                    const cs = window.getComputedStyle(el);
                    return cs.visibility !== 'hidden' && cs.display !== 'none' && cs.opacity !== '0';
                  };
                  let scope = null;
                  for (const sel of ['.dialog-container', '.dialog-con', '[class*="dialog"]']) {
                    const nodes = Array.from(document.querySelectorAll(sel)).filter(visible);
                    if (nodes.length) { scope = nodes[nodes.length - 1]; break; }
                  }
                  const root = scope || body;
                  const nodes = Array.from(root.querySelectorAll('button, a, span, div, input'));
                  const hits = nodes.filter(el => visible(el) && (el.textContent || '').trim() === '好');
                  if (!hits.length) return scope ? 'no-btn' : 'no-btn-anywhere';
                  const inner = hits.filter(el =>
                    !Array.from(el.children).some(c => (c.textContent || '').trim() === '好'));
                  const target = (inner.length ? inner : hits).pop();
                  target.click();
                  return 'clicked:' + (scope ? 'dialog' : 'page');
                }
                """,
                self.QUOTA_HINT_MARK,
            )
            outcome = "no-result" if result is None else str(result)
            if outcome.startswith("clicked"):
                log.info(
                    "已点掉「剩余沟通机会」提示框（来源 %s），继续进入聊天页 | %s",
                    outcome[8:] if len(outcome) > 8 else "?",
                    self.job_context,
                )
                return True
            if outcome.startswith("no-btn"):
                log.warn(
                    "命中「次沟通机会」提示但找不到可点的「好」按钮（%s），弹窗结构见下 | %s",
                    outcome,
                    self.job_context,
                )
                try:
                    html = str(
                        page.evaluate(
                            r"""
                            () => {
                              const d = document.querySelector('.dialog-container, .dialog-con, [class*="dialog"]');
                              return d ? d.outerHTML.slice(0, 600) : 'NO-DIALOG-NODE';
                            }
                            """
                        )
                    )
                    log.warn("弹窗 DOM（诊断用，前 600 字符）：%s", html)
                except Exception:
                    pass
            return False
        except Exception as e:
            log.debug("点掉提示框失败：%s", e)
            return False

    # ==================== 收尾 ====================

    def close(self) -> None:
        try:
            if not self._is_closed(self.origin):
                self.origin.remove_listener("popup", self._on_popup)
        except Exception as close_error:
            log.debug("注销弹窗监听失败（页面已关闭）：%s", close_error)
        # 只清理由当前岗位点击产生的新窗口，不影响其他招聘平台标签页。
        for popup in self.popups:
            self._close_page(popup)
        self._close_page(self.origin)

    @staticmethod
    def _close_page(page: Page) -> None:
        try:
            if not page.is_closed():
                page.close()
        except Exception as error:
            log.debug("关闭本轮聊天页失败：%s", error)
