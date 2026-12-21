"""回归测试：SSE 跨线程投递唤醒、登录触发线程归属。"""
from __future__ import annotations

import asyncio
import threading
import time
import unittest
from types import SimpleNamespace
from unittest.mock import patch

from app.services.sse_registry import SseEmitterRegistry


class SseCrossThreadTest(unittest.TestCase):
    def test_broadcast_sync_wakes_event_loop_promptly(self):
        async def scenario():
            registry = SseEmitterRegistry("regression")
            conn = registry.create()

            def producer():
                time.sleep(0.2)
                registry.broadcast_sync("progress", "hello")

            th = threading.Thread(target=producer, name="producer-thread", daemon=True)
            th.start()
            t0 = time.monotonic()
            event, data = await asyncio.wait_for(conn.queue.get(), timeout=1.5)
            elapsed = time.monotonic() - t0
            registry.remove(conn)
            return event, data, elapsed

        event, data, elapsed = asyncio.run(scenario())
        self.assertEqual(("progress", "hello"), (event, data))
        # 修复前会一直等到 wait_for 超时（5s/15s）；修复后应在 ~0.2s 就送达
        self.assertLess(elapsed, 1.0, f"跨线程 SSE 投递延迟过高：{elapsed:.3f}s")


class _FakeLocator:
    def __init__(self):
        self.first = self

    def count(self):
        return 0

    def is_visible(self, **kwargs):
        return False

    def click(self, **kwargs):
        return None


class _FakePage:
    def __init__(self, name):
        self.name = name
        self.goto_threads = []

    def goto(self, url, **kwargs):
        self.goto_threads.append(threading.current_thread().name)

    def locator(self, selector):
        return _FakeLocator()

    def get_by_text(self, text):
        return _FakeLocator()

    def wait_for_selector(self, *args, **kwargs):
        return None


class TriggerLoginThreadTest(unittest.TestCase):
    def test_trigger_login_methods_run_page_ops_via_call_on_playwright(self):
        from app.workers.manager import playwright_manager as pm_mod

        pm = pm_mod.PlaywrightManager(cookie_service=object(), account_service=object())
        pages = {
            "boss": _FakePage("boss"),
            "liepin": _FakePage("liepin"),
            "zhilian": _FakePage("zhilian"),
        }
        pm._boss_page = pages["boss"]
        pm._liepin_page = pages["liepin"]
        pm._zhilian_page = pages["zhilian"]

        calls = []
        pm.ensure_ready = lambda platform=None: None

        def fake_call(platform, task, timeout_ms=0):
            calls.append(platform)
            result = {}
            error = {}

            def run():
                try:
                    result["value"] = task()
                except Exception as exc:  # noqa: BLE001
                    error["exc"] = exc

            th = threading.Thread(target=run, name=f"playwright-thread-{platform}", daemon=True)
            th.start()
            th.join(5)
            if "exc" in error:
                raise error["exc"]
            return result.get("value")

        pm.call_on_playwright = fake_call
        caller_thread = threading.current_thread().name
        with patch.object(pm_mod.time, "sleep", lambda *a, **k: None):
            pm.trigger_boss_login()
            pm.trigger_liepin_login()
            pm.trigger_zhilian_login()

        self.assertEqual(["boss", "liepin", "zhilian"], calls)
        for platform, page in pages.items():
            self.assertTrue(page.goto_threads, f"{platform} 的页面未执行 goto")
            self.assertTrue(all(t == f"playwright-thread-{platform}" for t in page.goto_threads),
                            f"{platform} 页面操作未在专用线程执行: {page.goto_threads}")
            self.assertNotIn(caller_thread, page.goto_threads)


if __name__ == "__main__":
    unittest.main()
