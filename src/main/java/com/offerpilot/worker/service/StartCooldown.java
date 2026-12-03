package com.offerpilot.worker.service;

import com.offerpilot.application.entity.AccountEntity;
import com.offerpilot.application.service.AccountScope;
import com.offerpilot.application.service.AccountService;
import com.offerpilot.application.service.ConfigService;
import com.offerpilot.application.service.PlatformStateStore;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * 启动冷却：同一平台短时间内反复启停，站点会判定为机器行为。
 *
 * <p>实测背景：猎聘一天只发了 17 次沟通，但任务被启动了 15 次，
 * 每次启动都要重新打开搜索页、翻页、逐个打开聊天窗口，
 * 这种"反复重启"比沟通次数更容易触发风控。</p>
 *
 * <p><b>2026-11-26 第二次口径调整：把"拒绝启动"改成"自动延后启动"。</b></p>
 * <ul>
 *   <li>之前的实现是直接返回错误，用户看到的是"点了开始投递没反应/弹一句要等几分钟"，
 *       体感非常差。现在的语义是：<b>不拒绝，只是延后</b> —— 调用方等待剩余时间后
 *       自动继续启动，用户点一次就开始，中途不会再被打断。</li>
 *   <li>冷却窗口 3 分钟；任务收尾后 45 秒内不允许立刻重启（掐掉"刚结束就重启"的震荡）。</li>
 *   <li>如果用户不想等，仍然可以在界面上点停止 —— 等待过程按秒切片，能立即响应。</li>
 * </ul>
 *
 * <p><b>2026-11-28 新增"封禁冷却"。</b>上面那套 3 分钟窗口治的是"反复启停"这种小动作，
 * 对<b>账号级拦截</b>完全不够：Boss 在 11-28 20:26 被跳转到
 * {@code /web/passport/zp/403.html?code=32}，这不是滑块验证，是站点在说
 * "这个账号/这台机器现在不许访问"。这类标记不会因为重启进程而解除，
 * 实测 5 分钟内又发了十几条请求，只是给风控加证据。</p>
 *
 * <p>所以封禁冷却和普通冷却分成两套：</p>
 * <ul>
 *   <li>普通冷却：3 分钟内存窗口，防连点；</li>
 *   <li>封禁冷却：命中 403 / 账号异常后写入，<b>按平台记、落 config 表持久化</b>，
 *       默认 8 小时。它必须扛得住进程重启 —— 内存变量一重启就没了，
 *       用户关掉程序重开以为"解除"了，其实站点那边还记着。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class StartCooldown {

    /** 冷却窗口：距上次启动不足 3 分钟则延后启动 */
    private static final long COOLDOWN_MILLIS = TimeUnit.MINUTES.toMillis(3);

    /**
     * 任务结束后的静默间隔：刚收尾就重启最容易把"反复启停"的特征暴露给站点。
     */
    private static final long RESTART_GAP_MILLIS = TimeUnit.SECONDS.toMillis(45);

    /**
     * 封禁冷却默认时长：8 小时（建议区间 6~12 小时的中值）。
     * <p>依据：Boss 的 403 是账号级拦截，实测这种标记通常要跨一个自然日才解除；
     * 取 8 小时是"当天被打断、次日再试"的经验折中，短了会重复撞墙，长了会白等。</p>
     */
    public static final long BAN_COOLDOWN_MILLIS = TimeUnit.HOURS.toMillis(8);

    /** 封禁冷却在 config 表的键前缀：BAN_COOLDOWN_<platform> = 解除时间戳|原因 */
    private static final String BAN_KEY_PREFIX = "BAN_COOLDOWN_";

    private final ConfigService configService;
    /** 封禁冷却改走结构化表（2026-12-03），configService 仅保留给兼容读取 */
    private final PlatformStateStore platformStateStore;
    /** 封禁状态也要写到当前账号上，供账号管理页展示 */
    private final AccountService accountService;
    /** 内存冷却镜像也按账号隔离，否则 A 号被封会挡住刚切过去的 B 号 */
    private final AccountScope accountScope;

    private String scope(String platform) {
        return accountScope == null ? platform : accountScope.key(platform);
    }

    private final Map<String, Long> lastStartAt = new ConcurrentHashMap<>();
    /** 上次任务结束时间（收尾时写入），用于拦"刚结束就重启" */
    private final Map<String, Long> lastFinishAt = new ConcurrentHashMap<>();

    /**
     * 每个平台的"启动许可"锁。
     * <p><b>2026-11-26 修正：解决并发放行。</b>旧实现是「先算剩余等待时间 → 各自 sleep → 各自放行」，
     * 用户连点 3 次开始，3 个线程会算出几乎相同的剩余时间、在同一时刻一起睡醒，
     * 于是同一个平台被 3 个线程同时启动 —— 结果是三个线程抢同一个 Page 反复 navigate，
     * Playwright 直接把浏览器搞崩，任务一两分钟就"自己停了"。</p>
     */
    private final Map<String, Object> platformLocks = new ConcurrentHashMap<>();

    /**
     * 正在"等待冷却 → 即将启动"的平台集合。
     * <p>同一平台同一时刻只允许一个启动流程。用户连点多次开始，第二次及以后直接判为重复请求，
     * 既不会排队（排队会在 3 分钟后又起一轮），也不会并发放行。</p>
     */
    private final Map<String, Boolean> acquiring = new ConcurrentHashMap<>();

    /** 封禁冷却的解除时刻（内存镜像；权威值在 config 表） */
    private final Map<String, Long> banUntil = new ConcurrentHashMap<>();

    private Object lockOf(String platform) {
        return platformLocks.computeIfAbsent(platform, k -> new Object());
    }

    /**
     * 申请启动许可：<b>对首个请求不会拒绝</b>，必要时先睡够冷却时间再放行；
     * 对重复请求直接拒绝。
     *
     * @param platform     平台标识（boss/liepin/zhilian）
     * @param platformName 平台中文名，用于打日志
     * @param shouldStop   停止指令回调；等待期间用户点停止会立即放弃启动
     * @return true 表示已拿到许可、可以启动；false 表示重复请求或等待期间用户点了停止
     */
    public boolean acquireAndWait(String platform, String platformName,
                                  java.util.function.BooleanSupplier shouldStop) {
        return acquireAndWait(platform, platformName, shouldStop, null);
    }

    /**
     * 带"即将等待"通知的重载。
     *
     * <p>延后启动最长要等 3 分钟，这期间什么都不说，用户只会看到按钮翻回「开始投递」，
     * 以为启动失败了 —— 所以把剩余秒数回调出去，让上层写进进度消息。</p>
     *
     * @param onWait 即将进入等待时回调一次，参数是还需要等待的秒数；可为 null
     */
    public boolean acquireAndWait(String platform, String platformName,
                                  java.util.function.BooleanSupplier shouldStop,
                                  java.util.function.LongConsumer onWait) {
        // 重复启动直接拦掉：连点两次开始按钮不该起两个任务
        if (acquiring.putIfAbsent(platform, Boolean.TRUE) != null) {
            log.info("[{}] 已有启动流程在进行中，忽略这次重复启动请求", platform);
            return false;
        }
        try {
            // 封禁冷却要**拒绝**，不能像普通冷却那样"睡够了就放行"：
            // 8 小时的睡眠会让任务界面一直显示"运行中"，用户以为它在干活，
            // 实际什么都没发。这里必须直接拒绝并把剩余时间说清楚。
            long banMs = banRemainingMs(platform);
            if (banMs > 0) {
                log.warn("[{}] 账号仍在封禁冷却期，拒绝启动：还需 {} 小时 {} 分钟",
                        platform, banMs / 3_600_000L, (banMs / 60_000L) % 60);
                return false;
            }

            long waitMs = remainingWaitMs(platform);
            if (waitMs > 0) {
                long waitSec = waitMs / 1000;
                log.info("[{}] 距上次启停太近，自动延后 {} 秒后启动（不拒绝，无需手动重试）",
                        platform, waitSec);
                if (onWait != null) {
                    try {
                        onWait.accept(waitSec);
                    } catch (Exception ignore) {
                        // 通知失败不能影响启动本身
                    }
                }
                sleepSliced(waitMs, shouldStop);
                if (shouldStop != null && shouldStop.getAsBoolean()) {
                    log.info("[{}] 等待冷却期间收到停止指令，放弃启动", platform);
                    release(platform);
                    return false;
                }
            }
            // 打时间戳：并发来到的重复请求会看到新的 lastStartAt，从而被后面的冷却拦住
            lastStartAt.put(scope(platform), System.currentTimeMillis());
            return true;
        } finally {
            acquiring.remove(platform);
        }
    }

    /** 还需要等多少毫秒才能启动（0 表示可以立即启动；不含封禁冷却） */
    public long remainingWaitMs(String platform) {
        long now = System.currentTimeMillis();
        long wait = 0L;

        Long lastStart = lastStartAt.get(scope(platform));
        if (lastStart != null) {
            long elapsed = now - lastStart;
            if (elapsed < COOLDOWN_MILLIS) {
                wait = Math.max(wait, COOLDOWN_MILLIS - elapsed);
            }
        }

        Long lastFinish = lastFinishAt.get(scope(platform));
        if (lastFinish != null) {
            long elapsed = now - lastFinish;
            if (elapsed < RESTART_GAP_MILLIS) {
                wait = Math.max(wait, RESTART_GAP_MILLIS - elapsed);
            }
        }
        return wait;
    }

    // ===================== 封禁冷却 =====================

    /**
     * 记一次封禁冷却。<b>命中 403 / 账号行为异常时由业务侧调用。</b>
     *
     * <p>写 config 表而不是内存 Map，是因为这里最需要扛住"用户关掉程序重开"：
     * 内存变量一重启就没了，用户以为"重启就解除了"，反手又去撞一次，
     * 而站点那边的账号标记其实还在。</p>
     *
     * @param platform    平台标识
     * @param durationMs  冷却时长；传 0 或负数则用默认 8 小时
     * @param reason      写进库里的原因，供前端和下次启动时提示
     */
    public void markBanned(String platform, long durationMs, String reason) {
        long ms = durationMs > 0 ? durationMs : BAN_COOLDOWN_MILLIS;
        long until = System.currentTimeMillis() + ms;
        platformStateStore.saveBan(platform, until, reason);
        try {
            AccountEntity active = accountService.getActive(platform);
            if (active != null) {
                accountService.markBan(active.getId(), until, reason);
            }
        } catch (Exception e) {
            log.debug("[{}] 更新账号封禁信息失败: {}", platform, e.getMessage());
        }
        log.warn("[{}] 已记录封禁冷却：{} 小时后解除（原因：{}）",
                platform, ms / 3_600_000L, reason);
        // 内存兜底：即使写库失败，本次进程内也要拦住
        banUntil.put(scope(platform), until);
    }

    /** 该平台还有多久解封（0 表示没有生效中的封禁冷却） */
    public long banRemainingMs(String platform) {
        String key = scope(platform);
        Long mem = banUntil.get(key);
        if (mem != null) {
            long remain = mem - System.currentTimeMillis();
            if (remain > 0) {
                return remain;
            }
            banUntil.remove(key);
        }
        // 内存没有就查结构化表：覆盖"上次进程写了封禁、这次重启进来"的情况
        try {
            PlatformStateStore.BanState st = platformStateStore.readBan(platform);
            if (st == null || st.untilTs <= 0) {
                return 0L;
            }
            long remain = st.untilTs - System.currentTimeMillis();
            if (remain > 0) {
                banUntil.put(key, st.untilTs);
                return remain;
            }
            return 0L;
        } catch (Exception e) {
            log.debug("[{}] 读取封禁冷却失败（按无封禁处理）：{}", platform, e.getMessage());
            return 0L;
        }
    }

    /** 当前封禁冷却的原因（没有则返回 null），仅用于界面提示 */
    public String banReason(String platform) {
        try {
            PlatformStateStore.BanState st = platformStateStore.readBan(platform);
            return st == null ? null : st.reason;
        } catch (Exception e) {
            return null;
        }
    }

    /** 手动解除封禁冷却（用户确认站点已经恢复时可调） */
    public void clearBan(String platform) {
        banUntil.remove(scope(platform));
        platformStateStore.clearBan(platform);
        try {
            AccountEntity active = accountService.getActive(platform);
            if (active != null) {
                accountService.markBan(active.getId(), 0L, "");
            }
        } catch (Exception e) {
            log.debug("[{}] 清除账号封禁信息失败: {}", platform, e.getMessage());
        }
        log.info("[{}] 封禁冷却已手动解除", platform);
    }

    /**
     * 兼容旧签名：返回 null 表示允许启动，否则返回原因。
     * <p>保留给还没改成"自动延后"的调用点；新代码请用
     * {@link #acquireAndWait(String, String, java.util.function.BooleanSupplier)}。</p>
     */
    public String acquire(String platform, String platformName) {
        long waitMs = remainingWaitMs(platform);
        if (waitMs > 0) {
            long remainSec = waitMs / 1000;
            log.warn("[{}] 启动被冷却拦截：还需等待 {} 秒", platform, remainSec);
            return String.format("%s 请 %d 分 %d 秒后再开始（频繁启停容易触发平台风控）",
                    platformName, remainSec / 60, remainSec % 60);
        }
        lastStartAt.put(scope(platform), System.currentTimeMillis());
        return null;
    }

    /** 按 1 秒切片休眠，响应停止指令 */
    private void sleepSliced(long millis, java.util.function.BooleanSupplier shouldStop) {
        long deadline = System.currentTimeMillis() + millis;
        while (System.currentTimeMillis() < deadline) {
            if (shouldStop != null && shouldStop.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(Math.min(1000L, Math.max(1L, deadline - System.currentTimeMillis())));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /**
     * 任务收尾（正常结束/异常/用户停止）时调用，记录结束时刻。
     */
    public void markFinished(String platform) {
        lastFinishAt.put(scope(platform), System.currentTimeMillis());
    }

    /** 任务启动失败（未登录/浏览器不可用等）时退回许可，避免占掉一次冷却窗口 */
    public void release(String platform) {
        lastStartAt.remove(scope(platform));
    }
}
