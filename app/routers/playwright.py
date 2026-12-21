"""Playwright 管理控制器（对应原 PlaywrightController）。"""
from __future__ import annotations

import logging
import time
from typing import Any, Dict

from fastapi import APIRouter, Query
from fastapi.responses import JSONResponse

from app import deps

log = logging.getLogger(__name__)
router = APIRouter(prefix="/api/playwright", tags=["playwright"])


@router.get("/status")
def get_status():
    pm = deps.get_playwright_manager()
    return {
        "initialized": pm.is_initialized(),
        "cdpPort": pm.get_cdp_port(),
        "hasBossPage": pm.get_boss_page() is not None,
        "hasBrowser": pm.is_initialized("boss"),
        "bossLoggedIn": pm.is_logged_in("boss"),
    }


@router.get("/fingerprint")
def fingerprint():
    pm = deps.get_playwright_manager()
    js = """
    () => {
        const uaData = navigator.userAgentData;
        return {
            'navigator.webdriver': String(navigator.webdriver),
            'userAgent': navigator.userAgent,
            'navigator.platform': navigator.platform,
            'uaData.platform': uaData ? uaData.platform : '(缺失-异常)',
            'uaData.brands': uaData && uaData.brands
                ? uaData.brands.map(b => b.brand + ' ' + b.version).join(', ')
                : '(缺失-异常)',
            'cdc_残留': Object.keys(window).filter(k => k.startsWith('cdc_')).join(',') || '(无)',
            'url': location.href
        };
    }
    """
    try:
        raw = pm.call_on_playwright("boss", lambda: pm.get_boss_page().evaluate(js))
        return {"success": True, "fingerprint": raw}
    except Exception as exc:
        return JSONResponse(status_code=500, content={"success": False, "error": str(exc)})


@router.get("/diagnose")
def diagnose(url: str = Query(default="https://www.zhipin.com/web/geek/jobs?query=Java&city=101020100")):
    pm = deps.get_playwright_manager()
    out: Dict[str, Any] = {}
    probe_js = """
    () => ({
      readyState: document.readyState,
      title: document.title,
      url: location.href,
      bodyLength: document.body ? document.body.innerHTML.length : 0,
      jobCards: document.querySelectorAll('li.job-card-box, li.job-card-wrapper').length,
      listContainers: document.querySelectorAll('ul.rec-job-list, ul.job-list-box, .job-list-box').length,
      pending: performance.getEntriesByType('resource')
                 .filter(r => r.responseEnd === 0).map(r => r.name).slice(0, 8)
    })
    """

    def task():
        for target in ("https://www.zhipin.com", url):
            result: Dict[str, Any] = {}
            probe = None
            start = int(time.time() * 1000)
            try:
                probe = pm.new_probe_page("boss")
                probe.set_default_timeout(20_000)
                probe.goto(target, timeout=20_000, wait_until="domcontentloaded")
                result["navigateMs"] = int(time.time() * 1000) - start
                probe.wait_for_timeout(5_000)
                result["currentUrl"] = probe.url
                result["probe"] = probe.evaluate(probe_js)
            except Exception as exc:
                result["elapsedMs"] = int(time.time() * 1000) - start
                msg = str(exc)
                result["error"] = msg.split("\n")[0] if msg else repr(exc)
            finally:
                if probe is not None:
                    try:
                        probe.close()
                    except Exception:
                        pass
            out[target] = result
        return None

    try:
        pm.call_on_playwright("boss", task)
        out["success"] = True
    except Exception as exc:
        out["success"] = False
        out["error"] = str(exc)
    return out


@router.get("/test-navigate")
def test_navigate():
    pm = deps.get_playwright_manager()
    try:
        pm.run_on_playwright("boss", lambda: pm.get_boss_page().goto("https://www.zhipin.com"))
        title = pm.call_on_playwright("boss", lambda: pm.get_boss_page().title())
        url = pm.call_on_playwright("boss", lambda: pm.get_boss_page().url)
        return {"success": "true", "title": title, "url": url}
    except Exception as exc:
        return JSONResponse(status_code=500, content={"success": "false", "error": str(exc)})
