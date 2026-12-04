package com.offerpilot.worker.browser;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import lombok.extern.slf4j.Slf4j;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 到 Electron 进程的唯一 CDP 连接。
 *
 * <p>重构后三个平台页面都是 Electron 里的 WebContentsView，不再各自启动一个 Edge 进程。
 * Java 侧只保留一条 Playwright 连接：{@code connectOverCDP("http://127.0.0.1:9333")}，
 * 三个平台会话共享它并按 URL 认领自己的 page。</p>
 *
 * <p>为什么不做成 Spring Bean 注入：{@code PlaywrightManager} 的初始化带驱动探测和
 * 环境变量注入（patchright），晚于普通 Bean 的构造；在这里用懒加载单例，首次调用时
 * 才建连接，顺序最可控。</p>
 */
@Slf4j
public final class ElectronCdpConnection {

    /** 与 electron/src/main/constants.ts 的 CDP_PORT 必须一致 */
    public static final String CDP_ENDPOINT = "http://127.0.0.1:9333";

    private static final AtomicReference<Playwright> PLAYWRIGHT = new AtomicReference<>();
    private static final AtomicReference<Browser> BROWSER = new AtomicReference<>();

    private ElectronCdpConnection() {
    }

    /** 建立（或复用）到 Electron 的连接；返回的 Browser 由本类持有，调用方不要 close */
    public static synchronized Browser connect() {
        return connect(java.util.Map.of());
    }

    /** 带 driver 环境变量的连接（patchright driver 自带 node 时需要） */
    public static synchronized Browser connect(java.util.Map<String, String> driverEnv) {
        Browser existing = BROWSER.get();
        if (existing != null && existing.isConnected()) {
            return existing;
        }
        String cliDir = System.getProperty("playwright.cli.dir");
        if (cliDir == null || cliDir.isBlank()) {
            throw new IllegalStateException("patchright driver 未初始化，不能连接 Electron CDP");
        }

        Playwright playwright = driverEnv.isEmpty()
                ? Playwright.create()
                : Playwright.create(new Playwright.CreateOptions().setEnv(driverEnv));
        Browser browser = playwright.chromium().connectOverCDP(CDP_ENDPOINT);
        PLAYWRIGHT.set(playwright);
        BROWSER.set(browser);
        log.info("已连接 Electron CDP: {}（contexts={}）", CDP_ENDPOINT, browser.contexts().size());
        return browser;
    }

    /** 按平台标记找到 Electron 里对应的空白页面（导航前页面 URL 里带 offerpilot-<platform>） */
    public static Page findPage(String platform) {
        Browser browser = connect();
        String marker = "offerpilot-" + platform;

        // 第一次认领：页面还是带标记的空白页
        for (BrowserContext context : browser.contexts()) {
            for (Page page : context.pages()) {
                try {
                    if (page.url().contains(marker)) {
                        return page;
                    }
                } catch (Exception ignore) {
                    // 页面正在导航，跳过
                }
            }
        }

        // 重建认领：页面已导航到目标站，按域名认
        String domain = switch (platform) {
            case "boss" -> "zhipin.com";
            case "liepin" -> "liepin.com";
            case "zhilian" -> "zhaopin.com";
            default -> null;
        };
        if (domain != null) {
            for (BrowserContext context : browser.contexts()) {
                for (Page page : context.pages()) {
                    try {
                        if (page.url().contains(domain)) {
                            return page;
                        }
                    } catch (Exception ignore) {
                        // 同上
                    }
                }
            }
        }
        throw new IllegalStateException("Electron 里找不到 " + marker + " 页面");
    }

    /** Electron 重启后旧连接失效，调用方需要重新 connect */
    public static synchronized void invalidate() {
        try {
            Browser browser = BROWSER.getAndSet(null);
            if (browser != null) browser.close();
        } catch (Exception ignore) {
            // 进程可能已经没了
        }
        try {
            Playwright playwright = PLAYWRIGHT.getAndSet(null);
            if (playwright != null) playwright.close();
        } catch (Exception ignore) {
            // 同上
        }
    }
}
