"""三平台单岗位（用户确认后）投递实现。

复用各平台页面上的投递/沟通按钮与既有风控节奏；每次调用由平台专用
Playwright 线程执行，调用方负责确保平台任务空闲且账号已登录。
"""
from __future__ import annotations

import logging
import time
from typing import Any, Dict, Optional, Tuple

log = logging.getLogger(__name__)


def _sleep(seconds: float) -> None:
    time.sleep(seconds)


def _first_visible(page: Any, selectors: list[str], timeout_s: float = 8.0):
    deadline = time.time() + timeout_s
    while time.time() < deadline:
        for selector in selectors:
            try:
                loc = page.locator(selector)
                count = loc.count()
                for i in range(min(count, 5)):
                    node = loc.nth(i)
                    try:
                        if node.is_visible():
                            return node
                    except Exception:
                        continue
            except Exception:
                continue
        _sleep(0.4)
    return None


def _safe_text(node: Any) -> str:
    try:
        text = node.inner_text()
        return str(text or "").strip()
    except Exception:
        return ""


def _send_chat_message(page: Any, input_locator: Any, message: str) -> bool:
    if not message:
        return True
    try:
        inp = input_locator.first
        inp.click(timeout=8000)
        try:
            tag = inp.evaluate("el => el.tagName.toLowerCase()")
        except Exception:
            tag = ""
        if tag == "textarea":
            inp.fill(message)
        else:
            inp.evaluate(
                "(el, msg) => { el.innerText = msg; el.dispatchEvent(new Event('input', {bubbles: true})); }",
                message,
            )
        send_btn = page.locator("div.send-message, button[type='send'].btn-send, button.btn-send").first
        if send_btn.count() > 0:
            send_btn.click(timeout=8000)
            _sleep(1.0)
            return True
        return False
    except Exception as exc:
        log.warning("[人工投递] 发送招呼语失败：%s", exc)
        return False


def deliver_boss(page: Any, row: Dict[str, Any], greeting: str = "") -> Tuple[bool, str]:
    url = str(row.get("job_url") or "").strip()
    if not url:
        return False, "缺少岗位链接"
    from app.workers.boss.boss_chat_navigator import BossChatNavigator

    page.goto(url, wait_until="domcontentloaded", timeout=30000)
    _sleep(1.5)
    btn = _first_visible(page, ["a.btn-startchat", "a.op-btn-chat"], timeout_s=10.0)
    if btn is None:
        return False, "未找到立即沟通按钮（可能需要登录、岗位已下线或已沟通）"
    text = _safe_text(btn)
    if "已沟通" in text or "已投递" in text:
        return True, "该岗位此前已沟通，已标记为已投递"
    if "继续沟通" in text:
        return True, "该岗位此前已沟通（继续沟通），已标记为已投递"
    job_context = f"公司：{row.get('company_name') or ''} | 岗位：{row.get('job_title') or ''}"
    with BossChatNavigator(page, job_context) as navigator:
        result = navigator.open(btn, False, False, lambda: False, 20000)
        if result.sent():
            note = "投递成功"
            chat = result.chat
            if chat is not None and greeting:
                ok = _send_chat_message(chat.page, chat.input, greeting)
                if not ok:
                    note = "已建立沟通，但招呼语未发送成功"
                try:
                    chat.page.close()
                except Exception:
                    pass
            return True, note
        if result.already_chat():
            return True, "该岗位此前已沟通，已标记为已投递"
        return False, f"投递未确认：{result.evidence}"


def deliver_liepin(page: Any, row: Dict[str, Any], greeting: str = "") -> Tuple[bool, str]:
    url = str(row.get("job_url") or "").strip()
    if not url:
        return False, "缺少岗位链接"
    page.goto(url, wait_until="domcontentloaded", timeout=30000)
    _sleep(2.0)
    btn = _first_visible(
        page,
        [
            "[data-tlg-elem-id='c_pc_search_job_detail_card_chat_btn']",
            "button:has-text('聊一聊')",
            "a:has-text('聊一聊')",
            "button[class*='chat']",
            "button[class*='talk']",
        ],
        timeout_s=10.0,
    )
    if btn is None:
        body_text = ""
        try:
            body_text = str(page.locator("body").inner_text())[:500]
        except Exception:
            pass
        if "继续沟通" in body_text or "已沟通" in body_text:
            return True, "该岗位此前已沟通，已标记为已投递"
        return False, "未找到聊一聊按钮（可能需要登录或岗位已下线）"
    text = _safe_text(btn)
    if "继续沟通" in text or "已沟通" in text:
        return True, "该岗位此前已沟通，已标记为已投递"
    btn.click(timeout=8000)
    _sleep(2.0)
    return True, "已点击聊一聊，投递成功"


def deliver_zhilian(page: Any, row: Dict[str, Any], greeting: str = "") -> Tuple[bool, str]:
    url = str(row.get("job_url") or "").strip()
    if not url:
        return False, "缺少岗位链接"
    page.goto(url, wait_until="domcontentloaded", timeout=30000)
    _sleep(2.0)
    btn = _first_visible(
        page,
        [
            "button.job-detail-summary__apply",
            "button:has-text('立即投递')",
            "a:has-text('立即投递')",
        ],
        timeout_s=10.0,
    )
    if btn is None:
        return False, "未找到立即投递按钮（可能需要登录或岗位已下线）"
    text = _safe_text(btn)
    if "已投递" in text or "继续沟通" in text:
        return True, "该岗位此前已投递，已标记为已投递"
    btn.click(timeout=10000)
    _sleep(2.0)
    # 关闭投递后浮层，避免残留遮罩
    try:
        page.evaluate(
            "() => { document.querySelectorAll('.deliver-greeting-modal__mask, .deliver-greeting-modal')"
            ".forEach(el => { el.style.display='none'; el.style.pointerEvents='none'; }); }"
        )
    except Exception:
        pass
    return True, "投递成功"
