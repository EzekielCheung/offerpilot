package com.offerpilot.worker.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

/**
 * 投递暂停闸门（断点续跑）。
 *
 * <p><b>要解决的问题（2026-12-03）：</b>投递跑起来之后，用户临时要回微信/接电话，
 * 想把程序"停一下"，回来再"接着投"。原来的「停止投递」是<b>终结性</b>的：
 * shouldStop 一旦置上，这一轮就 break 收尾，startGuard 释放，
 * 再点开始要从城市/关键词列表的第一项重新导航、重新翻页、重新扫描一遍 ——
 * 这既慢又在站点眼里多出一大串"重新搜索"的请求，反而是风控特征。</p>
 *
 * <p><b>做法：</b>不新写一套暂停协议，而是<b>复用 worker 里已有的 shouldStop 检查点</b>。
 * 三个 worker（Boss/Liepin/ZhiLian）在城市循环、关键词循环、卡片扫描、岗位投递、
 * RiskGuard 的岗位间/翻页间/换词间随机等待里，都已经在调 shouldStopCallback。
 * 本闸门把这个回调包一层：回调被触发时若处于暂停态，就在原地阻塞等待恢复；
 * 恢复后返回 false（不是停止），worker 于是从当前位置接着往下走 ——
 * 页面不重新导航、已扫描的岗位不重扫、已沟通的去重集合不丢，这就是"断点续跑"。</p>
 *
 * <p><b>两个必须处理的坑：</b></p>
 * <ol>
 *   <li><b>卡死看门狗：</b>投递跑在 Playwright 专用线程上，{@code PlaywrightManager}
 *       有 240 秒无心跳即 cancel future + 重建浏览器的看门狗。暂停往往就是几分钟，
 *       所以等待循环里必须持续打心跳（由调用方传入 heartbeat），否则人一回来发现
 *       浏览器被换掉、任务被判失败。等待期间也顺便打进度，让前端看得到"已暂停"。</li>
 *   <li><b>停止要能打断暂停：</b>暂停中用户改主意点了「停止投递」，shouldStop 会置 true，
 *       闸门必须立即放行返回，让 worker 走正常的停止收尾流程，不能把停止也一起挂住。</li>
 * </ol>
 *
 * <p>状态按平台存内存（ConcurrentHashMap）：暂停是"这一次运行中的临时态"，
 * 任务启动/收尾时都会 {@link #clear(String)} 复位；进程重启后不应残留暂停。
 * 三平台各自独立，暂停 Boss 不影响猎聘/智联。</p>
 */
@Slf4j
@Component
public class DeliveryPauseGate {

    /** 平台 -> 是否处于暂停态 */
    private final Map<String, Boolean> paused = new ConcurrentHashMap<>();
    /** 平台 -> 进入暂停的时刻，供 /status 展示已暂停多久 */
    private final Map<String, Long> pausedSince = new ConcurrentHashMap<>();

    /** 等待循环的心跳/检查周期：既要让停止及时生效，又不能空转太密 */
    private static final long TICK_MS = 500L;

    /** 标记暂停（幂等）。重复调用不重置暂停起始时刻。 */
    public void pause(String platform) {
        Long first = pausedSince.putIfAbsent(platform, System.currentTimeMillis());
        paused.put(platform, Boolean.TRUE);
        if (first == null) {
            log.info("[{}] 投递已暂停，任务将停在最近的检查点等待恢复（页面与进度保持原样）", platform);
        }
    }

    /** 解除暂停，worker 在下一个检查点自然继续。 */
    public void resume(String platform) {
        if (!isPaused(platform)) {
            return;
        }
        paused.put(platform, Boolean.FALSE);
        pausedSince.remove(platform);
        log.info("[{}] 投递已恢复，从断点继续", platform);
    }

    public boolean isPaused(String platform) {
        return Boolean.TRUE.equals(paused.get(platform));
    }

    /** 已暂停的毫秒数；没在暂停返回 0 */
    public long pausedForMillis(String platform) {
        Long since = pausedSince.get(platform);
        return since == null || !isPaused(platform) ? 0L : System.currentTimeMillis() - since;
    }

    /** 任务启动/收尾时复位，避免上一轮的暂停态带到下一轮 */
    public void clear(String platform) {
        paused.remove(platform);
        pausedSince.remove(platform);
    }

    /**
     * 若当前平台处于暂停态，原地阻塞等待恢复。
     *
     * <p>由 JobService 包装进 shouldStop 回调，所以 worker 现有的所有检查点
     * （岗位循环、关键词循环、RiskGuard 的随机等待等）自动成为暂停点。</p>
     *
     * @param platform  平台标识
     * @param shouldStop 原始停止判断；返回 true 表示用户点了停止，闸门应立即放行
     * @param heartbeat  打心跳的回调，避免 240 秒无进度触发卡死看门狗
     */
    public void awaitIfPaused(String platform, BooleanSupplier shouldStop, Runnable heartbeat) {
        if (!isPaused(platform)) {
            return;
        }
        log.info("[{}] 投递已在检查点暂停，等待用户恢复（期间持续打心跳，不会被判卡死）", platform);
        long lastNotice = 0L;
        while (isPaused(platform)) {
            // 停止指令优先：暂停中改主意点停止，要能立刻收尾
            if (shouldStop != null && shouldStop.getAsBoolean()) {
                log.info("[{}] 暂停期间收到停止指令，放行 worker 走停止收尾", platform);
                return;
            }
            if (heartbeat != null) {
                heartbeat.run();
            }
            // 每 30 秒一条日志，避免长时间暂停刷屏
            long waited = pausedForMillis(platform);
            if (waited - lastNotice >= 30_000L) {
                log.info("[{}] 已暂停 {} 秒，等待恢复中", platform, waited / 1000);
                lastNotice = waited;
            }
            try {
                Thread.sleep(TICK_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        log.info("[{}] 暂停结束，从断点继续投递", platform);
    }
}
