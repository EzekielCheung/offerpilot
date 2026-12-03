package com.offerpilot.worker.panel;

import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * 静态桥：让投递流程（RiskGuard 等工具类）能反向触发面板刷新，而不用把
 * PlaywrightManager 注进去——那条依赖是反的，还会绕出循环依赖。
 *
 * <p>失败一律吞掉：面板是锦上添花的功能，任何时候都不能因为它影响投递。</p>
 */
public final class PanelDrainer {

    private static volatile Consumer<String> drainHook = platform -> {
    };

    /** platform -> 是否需要用户注意（登录待扫码 / 验证页等待中） */
    private static volatile BiConsumer<String, Boolean> attentionHook = (platform, on) -> {
    };

    private PanelDrainer() {
    }

    public static void install(Consumer<String> drain, BiConsumer<String, Boolean> attention) {
        drainHook = drain;
        attentionHook = attention;
    }

    /** 借等待间隙刷新面板；只能在对应平台的 Playwright 线程上调用（内部会再校验一次） */
    public static void drain(String platform) {
        try {
            drainHook.accept(platform);
        } catch (Exception ignore) {
            // 面板刷新失败不影响投递
        }
    }

    /** 标记该平台需要用户介入（登录二维码、验证页），客户端据此自动弹出画面窗口 */
    public static void markAttention(String platform, boolean on) {
        try {
            attentionHook.accept(platform, on);
        } catch (Exception ignore) {
            // 同上
        }
    }
}
