package com.offerpilot.worker.service;

import com.microsoft.playwright.Page;
import com.offerpilot.worker.dto.JobProgressMessage;
import com.offerpilot.worker.manager.PlaywrightManager;
import lombok.extern.slf4j.Slf4j;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * 三平台投递服务的公共骨架（模板方法）。
 *
 * <p><b>为什么要抽（2026-12-03）：</b>Boss / 猎聘 / 智联 三个 JobService 原本各 600 行，
 * 其中约 80% 逐字相同：启动互斥门、isRunning/shouldStop/stopRequested 状态机、
 * 启动冷却、守护循环（空转闸/连续失败闸/轮间休整）、封禁收尾写冷却、
 * 断点续跑的暂停/恢复、/status 快照。加一个功能（比如这次的暂停）要在三个文件里
 * 各写一遍，漏一处就变成"三个平台行为不一致"——日志里反复出现的那类问题正是这么来的。</p>
 *
 * <p><b>做法：</b>基类持有全部运行状态和公共流程，{@link #executeDelivery} 是 final 模板方法；
 * 平台差异通过 11 个抽象钩子下沉到子类：页面获取、监控暂停/恢复、配置加载、
 * 单轮投递执行、轮次文案、收尾文案、黑名单整理、status 附加字段、是否支持日上限等。
 * 子类只保留"和别人不一样的那部分"。</p>
 *
 * <p><b>刻意保留的语义</b>（不要因为抽类就"顺手优化"掉）：</p>
 * <ul>
 *   <li>isRunning 在<b>整个自动续跑期间</b>保持 true，只在 finally 落回 false——前端按钮
 *       不翻回「开始投递」靠的就是这一点；</li>
 *   <li>shouldStop 在最后复位、stopRequested 保留到落库——第三态（被停止 vs 自然跑完）靠它；</li>
 *   <li>暂停中打心跳、停止先解暂停——见 {@link DeliveryPauseGate}；</li>
 *   <li>封禁是硬停：优先用站点给出的解封时刻写冷却，不续跑、不扫黑名单。</li>
 * </ul>
 */
@Slf4j
public abstract class AbstractJobService<C> implements JobPlatformService {

    // ===== 公共常量（三平台统一口径）=====
    /** 自动续跑的轮间休整 */
    protected static final long AUTO_CONTINUE_REST_MS = 3 * 60 * 1000L;
    /** 轮次上限：按用户要求取消，靠空转闸和封禁冷却兜底 */
    protected static final int AUTO_CONTINUE_MAX_ROUNDS = Integer.MAX_VALUE;
    /** 连续多少轮 0 产出就收尾（池子投空时避免永远空转） */
    protected static final int MAX_IDLE_ROUNDS = 3;
    /** 连续多少轮整轮抛异常就收尾（避免热重试） */
    protected static final int MAX_CONSECUTIVE_FAILS = 3;
    /** 启动保护期：挡住"双击开始，第二下点在停止上" */
    protected static final long STARTUP_GUARD_MS = 3000L;

    // ===== 公共依赖 =====
    protected final PlaywrightManager playwrightManager;
    protected final StartCooldown startCooldown;
    protected final TaskStateStore taskStateStore;
    protected final DeliveryPauseGate pauseGate;

    // ===== 公共状态 =====
    protected volatile boolean isRunning = false;
    protected volatile boolean shouldStop = false;
    /** 本轮是否被用户主动点停止：落库第三态用；shouldStop 会在收尾复位，它不会 */
    protected volatile boolean stopRequested = false;
    protected volatile long runStartedAt = 0L;
    /** Boss 用：任务已经跑了多久（启动冷却前就要置位） */
    protected volatile long runningSince = 0L;
    protected volatile boolean autoContinue = true;
    protected volatile int autoContinueRound = 0;
    protected volatile int autoContinueCountdown = 0;
    /** 本次任务的进度回调引用，供 pause/resume 主动推状态消息 */
    protected volatile Consumer<JobProgressMessage> progressCallbackRef;
    /** 启动互斥门：覆盖从检查浏览器到任务真正结束的整个生命周期 */
    protected final AtomicBoolean startGuard = new AtomicBoolean(false);

    protected AbstractJobService(PlaywrightManager playwrightManager, StartCooldown startCooldown,
                                 TaskStateStore taskStateStore, DeliveryPauseGate pauseGate) {
        this.playwrightManager = playwrightManager;
        this.startCooldown = startCooldown;
        this.taskStateStore = taskStateStore;
        this.pauseGate = pauseGate;
    }

    // ===================== 平台差异钩子 =====================

    /** 平台中文名，用于启动冷却提示 */
    protected abstract String platformDisplayName();

    /** 日志里的平台前缀 */
    protected abstract String logPrefix();

    /**
     * 启动前置检查（Boss 的封禁冷却）。
     *
     * @return null 表示放行；非 null 表示拒绝启动并把这个原因写进任务状态
     */
    protected String checkStartPrecondition() {
        return null;
    }

    /** 获取平台页面；第 2 轮起会被重新调用以拿到可能换过的新标签页 */
    protected abstract Page obtainPage(Consumer<JobProgressMessage> progress);

    /** 暂停后台登录监控，避免与投递并发操作同一 Page */
    protected abstract void pauseMonitoring();

    /** 恢复后台登录监控 */
    protected abstract void resumeMonitoring();

    /** 加载平台配置 */
    protected abstract C loadConfig(Consumer<JobProgressMessage> progress);

    /**
     * 执行一轮投递。子类负责：取 prototype Bean、注入页面/配置/去重集合、
     * 包装暂停感知的停止回调、跑在 Playwright 专用线程、识别 403。
     *
     * <p>普通异常请直接抛出，基类按"连续失败闸"处理；命中封禁时返回
     * {@code blocked=true} 的 outcome（不要抛），基类会硬停并写冷却。</p>
     */
    protected abstract RoundOutcome runOneRound(Page page, C config,
                                                Consumer<JobProgressMessage> progress);

    /** 单轮收尾文案 */
    protected abstract String buildRoundMessage(RoundOutcome outcome);

    /** 整轮收尾文案（封禁文案需自行带上 cooldownText） */
    protected abstract String buildSummary(SummaryContext ctx);

    /** 投递结束后的黑名单整理；封禁时基类不会调用 */
    protected abstract void afterDelivery(Page page, C config, Consumer<JobProgressMessage> progress);

    /** 该平台是否支持"今日上限"硬停（Boss、智联支持，猎聘不支持） */
    protected boolean supportsDailyLimit() {
        return false;
    }

    /**
     * 连续多少轮 0 产出后判定"候选池已投空"并收尾。
     *
     * <p>默认 {@link #MAX_IDLE_ROUNDS}（3 轮）。但"轮"的含金量各平台不同：
     * 智联/Boss 一轮会跑完全部关键词，3 轮 = 完整扫了 3 遍；
     * 猎聘把「关键词 × 城市」拆成 60 个组合、每轮只跑 10 个，
     * 3 轮才 30 个组合就被判投空，剩下一半组合永远跑不到 ——
     * 表现就是"投着投着不动了"。猎聘覆盖本方法，改成跑完一整圈才开始计数。</p>
     */
    protected int maxIdleRounds() {
        return MAX_IDLE_ROUNDS;
    }

    /** status 附加字段（封禁信息、第三态等） */
    protected void addStatusExtras(Map<String, Object> status) {
    }

    /** stopDelivery 之后的平台特有动作（Boss 的强制复位看门狗） */
    protected void afterStopSignal() {
    }

    // ===================== 模板方法：投递主流程 =====================

    @Override
    public final void executeDelivery(Consumer<JobProgressMessage> progress) {
        if (isRunning) {
            progress.accept(JobProgressMessage.warning(getPlatformName(), "任务已在运行中"));
            return;
        }
        if (!startGuard.compareAndSet(false, true)) {
            log.info("[{}] 已有启动/投递流程在进行中，忽略这次重复启动请求", getPlatformName());
            progress.accept(JobProgressMessage.warning(getPlatformName(), "任务正在启动中，请勿重复点击"));
            return;
        }
        progressCallbackRef = progress;
        // 清掉上一轮可能残留的暂停态
        pauseGate.clear(getPlatformName());
        beforeExecute();

        String deliveredSummary = "已结束";
        boolean stateMarked = false;
        int totalDelivered = 0;
        int totalScanned = 0;
        int totalAlreadyJudged = 0;
        int duplicateSkips = 0;
        int roundsDone = 0;
        boolean limitHit = false;
        boolean reachLocalQuota = false;
        boolean idleHit = false;
        int idleRounds = 0;
        int consecutiveFails = 0;
        boolean blockedHit = false;
        String blockedDetail = null;
        long blockedUntil = 0L;
        String cooldownText = "";

        try {
            // 前置检查必须早于 ensureReady：账号被拒时连浏览器都不该拉起
            String abortReason = checkStartPrecondition();
            if (abortReason != null) {
                progress.accept(JobProgressMessage.warning(getPlatformName(), abortReason));
                deliveredSummary = abortReason;
                return;
            }

            progress.accept(JobProgressMessage.info(getPlatformName(), "检查浏览器状态..."));
            playwrightManager.ensureReady(getPlatformName());
            Page page = obtainPage(progress);
            if (page == null) {
                progress.accept(JobProgressMessage.error(getPlatformName(), logPrefix() + "页面未初始化"));
                return;
            }
            if (!playwrightManager.isLoggedIn(getPlatformName())) {
                progress.accept(JobProgressMessage.error(getPlatformName(), "请先登录" + platformDisplayName()));
                return;
            }

            progress.accept(JobProgressMessage.info(getPlatformName(), "检查启停节奏..."));
            // isRunning 必须在等待冷却之前置 true：等待期间 /status 报 false 会把按钮
            // 翻回「开始投递」，用户连点、连停都失效。
            shouldStop = false;
            // 每轮启动都复位：否则上一轮点过停止，这一轮自然跑完也会被记成"被停止"。
            stopRequested = false;
            isRunning = true;
            if (!startCooldown.acquireAndWait(getPlatformName(), platformDisplayName(),
                    this::shouldStop,
                    waitSec -> progress.accept(JobProgressMessage.info(getPlatformName(),
                            String.format("距上次启停太近，%d 秒后自动启动（等待期间可点停止取消）", waitSec))))) {
                progress.accept(JobProgressMessage.info(getPlatformName(), "已在等待期间取消启动"));
                return;
            }

            autoContinueRound = 0;
            runStartedAt = System.currentTimeMillis();
            runningSince = runStartedAt;
            taskStateStore.markRunning(getPlatformName());
            stateMarked = true;

            pauseMonitoring();
            C config = loadConfig(progress);
            progress.accept(JobProgressMessage.info(getPlatformName(), "配置加载成功"));

            // ===== 守护循环：一轮跑完接着下一轮 =====
            while (true) {
                roundsDone++;
                if (shouldStop()) {
                    stopRequested = true;
                    break;
                }

                // 第 2 轮起重新拿页面：上轮可能因过验证换到了新标签
                if (roundsDone > 1) {
                    try {
                        playwrightManager.ensureReady(getPlatformName());
                        page = obtainPage(progress);
                        if (page == null) {
                            progress.accept(JobProgressMessage.error(getPlatformName(), logPrefix() + "页面未初始化"));
                            break;
                        }
                    } catch (Exception e) {
                        log.error("[{}] 第 {} 轮开始前重建浏览器失败", getPlatformName(), roundsDone, e);
                        progress.accept(JobProgressMessage.error(getPlatformName(),
                                String.format("第 %d 轮开始前准备浏览器失败: %s", roundsDone, e.getMessage())));
                        consecutiveFails++;
                        if (!autoContinue || consecutiveFails >= MAX_CONSECUTIVE_FAILS) {
                            deliveredSummary = consecutiveFails >= MAX_CONSECUTIVE_FAILS
                                    ? String.format("连续 %d 轮准备浏览器失败，已停止自动续跑（最后一次: %s）",
                                            consecutiveFails, e.getMessage())
                                    : String.format("第 %d 轮开始前准备浏览器失败: %s", roundsDone, e.getMessage());
                            break;
                        }
                        continue;
                    }
                }

                progress.accept(JobProgressMessage.info(getPlatformName(),
                        roundsDone == 1 ? "开始投递任务..."
                                : String.format("开始第 %d 轮投递（自动续跑）...", roundsDone)));

                RoundOutcome outcome;
                try {
                    outcome = runOneRound(page, config, progress);
                } catch (Exception e) {
                    log.error("[{}] 第 {} 轮投递失败", getPlatformName(), roundsDone, e);
                    progress.accept(JobProgressMessage.error(getPlatformName(),
                            String.format("第 %d 轮投递失败: %s", roundsDone, e.getMessage())));
                    consecutiveFails++;
                    if (!autoContinue || consecutiveFails >= MAX_CONSECUTIVE_FAILS) {
                        deliveredSummary = consecutiveFails >= MAX_CONSECUTIVE_FAILS
                                ? String.format("连续 %d 轮投递失败，已停止自动续跑（最后一次: %s）",
                                        consecutiveFails, e.getMessage())
                                : String.format("第 %d 轮投递失败: %s", roundsDone, e.getMessage());
                        break;
                    }
                    continue;
                }

                // 封禁是硬停：优先级高于上限/停止/空转
                if (outcome.blocked) {
                    blockedHit = true;
                    blockedDetail = outcome.blockedDetail;
                    blockedUntil = outcome.blockedUntil;
                    if (outcome.fatalMessage != null) {
                        progress.accept(JobProgressMessage.error(getPlatformName(), outcome.fatalMessage));
                    }
                    break;
                }

                totalDelivered += Math.max(0, outcome.delivered);
                totalScanned += Math.max(0, outcome.scanned);
                totalAlreadyJudged += Math.max(0, outcome.alreadyJudged);
                duplicateSkips += Math.max(0, outcome.duplicateSkips);
                consecutiveFails = 0;

                log.info("[{}] 第 {} 轮结束：{}", getPlatformName(), roundsDone, buildRoundMessage(outcome));
                progress.accept(JobProgressMessage.info(getPlatformName(),
                        String.format("第 %d 轮结束：%s", roundsDone, buildRoundMessage(outcome))));

                if (supportsDailyLimit() && outcome.reachedLimit) {
                    limitHit = true;
                    reachLocalQuota = outcome.localQuotaReached;
                    break;
                }
                if (shouldStop()) {
                    stopRequested = true;
                    break;
                }

                idleRounds = outcome.delivered <= 0 ? idleRounds + 1 : 0;
                boolean underRoundCap = autoContinueRound + 1 < AUTO_CONTINUE_MAX_ROUNDS;
                // 只取一次：子类实现可能会读配置库，不要在条件与分支里各调一遍
                int maxIdle = maxIdleRounds();
                if (!autoContinue || !underRoundCap || idleRounds >= maxIdle) {
                    if (!autoContinue) {
                        progress.accept(JobProgressMessage.info(getPlatformName(), "已关闭自动续跑，本次任务收尾"));
                    } else if (idleRounds >= maxIdle) {
                        log.info("[{}] 连续 {} 轮 0 投递，判定候选池已投空，主动收尾",
                                getPlatformName(), idleRounds);
                        progress.accept(JobProgressMessage.info(getPlatformName(),
                                String.format("连续 %d 轮没有新岗位可投，自动收尾", idleRounds)));
                        idleHit = true;
                    } else {
                        progress.accept(JobProgressMessage.info(getPlatformName(),
                                String.format("已自动续跑 %d 轮，达到轮次上限，收尾交回手动判断",
                                        AUTO_CONTINUE_MAX_ROUNDS)));
                    }
                    break;
                }

                autoContinueRound++;
                progress.accept(JobProgressMessage.info(getPlatformName(),
                        String.format("第 %d 轮已跑完，%d 分钟后自动开始第 %d 轮（点「停止投递」可随时取消）",
                                roundsDone, Math.max(1, autoContinueRestMs() / 60000), roundsDone + 1)));
                if (!sleepForAutoContinue()) {
                    stopRequested = true;
                    break;
                }
            }

            // 封禁冷却：优先用站点给出的解封时刻，读不到才回落默认 8 小时
            if (blockedHit) {
                String reason = logPrefix() + "账号级封禁（403）"
                        + (blockedDetail == null || blockedDetail.isBlank() ? "" : "：" + blockedDetail);
                long now = System.currentTimeMillis();
                long cooldownMs = (blockedUntil > now + 60_000L)
                        ? (blockedUntil - now)
                        : StartCooldown.BAN_COOLDOWN_MILLIS;
                startCooldown.markBanned(getPlatformName(), cooldownMs, reason);
                long hours = cooldownMs / 3_600_000L;
                long mins = (cooldownMs / 60_000L) % 60;
                cooldownText = hours > 0 ? String.format("%d 小时 %d 分", hours, mins)
                        : String.format("%d 分钟", mins);
            }

            SummaryContext ctx = new SummaryContext();
            ctx.roundsDone = roundsDone;
            ctx.totalDelivered = totalDelivered;
            ctx.totalScanned = totalScanned;
            ctx.totalAlreadyJudged = totalAlreadyJudged;
            ctx.duplicateSkips = duplicateSkips;
            ctx.blockedHit = blockedHit;
            ctx.limitHit = limitHit;
            ctx.reachLocalQuota = reachLocalQuota;
            ctx.stopRequested = stopRequested;
            ctx.idleHit = idleHit;
            ctx.idleRounds = idleRounds;
            ctx.cooldownText = cooldownText;
            deliveredSummary = buildSummary(ctx);
            progress.accept(blockedHit
                    ? JobProgressMessage.warning(getPlatformName(), deliveredSummary)
                    : JobProgressMessage.success(getPlatformName(), deliveredSummary));

            // 封禁时不扫黑名单：账号正被拒绝，多一个请求都在加深标记
            if (blockedHit) {
                log.info("[{}] 账号处于封禁状态，跳过黑名单扫描（不再发额外请求）", getPlatformName());
            } else {
                afterDelivery(page, config, progress);
            }
        } catch (Exception e) {
            // 兜底：封禁异常若在循环外抛出，也要写冷却，否则下次启动立刻再撞一次
            if (blockedHit) {
                startCooldown.markBanned(getPlatformName(), StartCooldown.BAN_COOLDOWN_MILLIS,
                        logPrefix() + "账号级封禁（403）"
                                + (blockedDetail == null || blockedDetail.isBlank() ? "" : "：" + blockedDetail));
            }
            log.error("[{}] 投递任务执行失败", getPlatformName(), e);
            deliveredSummary = "投递失败: " + e.getMessage();
            progress.accept(JobProgressMessage.error(getPlatformName(), deliveredSummary));
        } finally {
            autoContinueCountdown = 0;
            isRunning = false;
            shouldStop = false;
            runningSince = 0L;
            // 清掉暂停态与回调引用，别让"暂停"残留到下一轮
            pauseGate.clear(getPlatformName());
            progressCallbackRef = null;
            // 必须最后释放启动门：任务真的结束了才允许下一次启动
            startGuard.set(false);
            startCooldown.markFinished(getPlatformName());
            if (stateMarked) {
                taskStateStore.markFinished(getPlatformName(),
                        stopRequested ? TaskStateStore.STATE_STOPPED : TaskStateStore.STATE_FINISHED,
                        deliveredSummary);
            }
            try {
                resumeMonitoring();
            } catch (Exception ignored) {
            }
        }
    }

    /**
     * 任务启动前的平台特有初始化（Boss/猎聘：从库里加载跨轮去重集合）。
     * 在抢到启动门之后、进入流程之前调用，重复启动不会触发。
     */
    protected void beforeExecute() {
    }

    /** 单轮执行结果：各平台把"自己特有的计数"填进来，用不到的留 0 */
    public static class RoundOutcome {
        public int delivered;
        /** 猎聘：本轮扫描数 */
        public int scanned;
        /** 猎聘：因本轮已判定而跳过的数量 */
        public int alreadyJudged;
        /** 智联：因库里已投递而跳过的数量 */
        public int duplicateSkips;
        public boolean reachedLimit;
        public boolean localQuotaReached;
        public boolean blocked;
        public String blockedDetail;
        public long blockedUntil;
        /** 命中封禁时立即推给前端的提示；可为 null */
        public String fatalMessage;

        public static RoundOutcome of(int delivered) {
            RoundOutcome o = new RoundOutcome();
            o.delivered = delivered;
            return o;
        }
    }

    /** 整轮收尾文案的上下文 */
    public static class SummaryContext {
        public int roundsDone;
        public int totalDelivered;
        public int totalScanned;
        public int totalAlreadyJudged;
        public int duplicateSkips;
        public boolean blockedHit;
        public boolean limitHit;
        public boolean reachLocalQuota;
        public boolean stopRequested;
        public boolean idleHit;
        public int idleRounds;
        public String cooldownText;
    }

    // ===================== 公共方法 =====================

    /**
     * 轮间休整时长。默认 {@link #AUTO_CONTINUE_REST_MS}（3 分钟）。
     * <p>子类可覆盖：猎聘连续轮转时验证页出现得更频繁，休整拉长到 5-9 分钟随机，
     * 避免"每 3 分钟准点重新开搜"这种过于规律的节奏。</p>
     */
    protected long autoContinueRestMs() {
        return AUTO_CONTINUE_REST_MS;
    }

    /** 轮间休整：暂停时倒计时冻结，恢复后不补等；停止可随时打断 */
    protected final boolean sleepForAutoContinue() {
        long deadline = System.currentTimeMillis() + autoContinueRestMs();
        while (System.currentTimeMillis() < deadline) {
            pauseGate.awaitIfPaused(getPlatformName(), this::shouldStop,
                    () -> playwrightManager.heartbeat(getPlatformName()));
            if (shouldStop()) {
                autoContinueCountdown = 0;
                return false;
            }
            if (System.currentTimeMillis() >= deadline) {
                break;
            }
            autoContinueCountdown = (int) ((deadline - System.currentTimeMillis()) / 1000);
            try {
                Thread.sleep(1000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                autoContinueCountdown = 0;
                return false;
            }
        }
        autoContinueCountdown = 0;
        return true;
    }

    /** 暂停投递：任务保持运行中，只让 worker 停在最近检查点等待恢复 */
    public final boolean pauseDelivery() {
        if (!isRunning) {
            log.info("[{}] 没有运行中的任务，暂停请求忽略", getPlatformName());
            return false;
        }
        pauseGate.pause(getPlatformName());
        Consumer<JobProgressMessage> cb = progressCallbackRef;
        if (cb != null) {
            cb.accept(JobProgressMessage.warning(getPlatformName(),
                    "投递已暂停，任务停在最近的检查点等待恢复；期间不会重新导航、不会重复投递"));
        }
        return true;
    }

    /** 恢复投递：worker 在下一个检查点自然继续 */
    public final boolean resumeDelivery() {
        if (!pauseGate.isPaused(getPlatformName())) {
            return false;
        }
        pauseGate.resume(getPlatformName());
        Consumer<JobProgressMessage> cb = progressCallbackRef;
        if (cb != null) {
            cb.accept(JobProgressMessage.success(getPlatformName(), "投递已恢复，从断点继续"));
        }
        return true;
    }

    @Override
    public final void stopDelivery() {
        if (!isRunning) {
            return;
        }
        log.info("[{}] 收到停止投递任务的请求", getPlatformName());
        // 停止要能打断暂停：先解除暂停，否则 worker 卡在闸门里看不到 shouldStop
        pauseGate.resume(getPlatformName());
        stopRequested = true;
        shouldStop = true;
        afterStopSignal();
    }

    /** 是否处于启动保护期 */
    public final boolean isWithinStartupGuard() {
        return isRunning && runStartedAt > 0
                && System.currentTimeMillis() - runStartedAt < STARTUP_GUARD_MS;
    }

    /** 任务已经跑了多久（毫秒）；没在跑返回 0 */
    public final long runningForMillis() {
        long since = runningSince;
        return since == 0L ? 0L : System.currentTimeMillis() - since;
    }

    /** 手动解除本平台封禁冷却 */
    public final void clearBanCooldown() {
        startCooldown.clearBan(getPlatformName());
        log.info("[{}] 封禁冷却已被手动清除（用户确认已更换账号或站点限制已解除）", getPlatformName());
    }

    @Override
    public final Map<String, Object> getStatus() {
        Map<String, Object> status = new HashMap<>();
        status.put("platform", getPlatformName());
        status.put("isRunning", isRunning);
        status.put("isLoggedIn", playwrightManager.isLoggedIn(getPlatformName()));
        // 暂停中仍算"运行中"，前端据此把按钮切成「继续投递」
        status.put("paused", pauseGate.isPaused(getPlatformName()));
        status.put("pausedForMillis", pauseGate.pausedForMillis(getPlatformName()));
        TaskStateStore.RunState last = taskStateStore.lastRun(getPlatformName());
        if (last != null) {
            status.put("lastRunState", last.state);
            status.put("lastRunStartedAt", last.startedAt);
            status.put("lastRunFinishedAt", last.finishedAt);
            status.put("lastRunReason", last.reason);
        }
        status.put("interrupted", taskStateStore.consumeInterruptedFlag(getPlatformName()));
        status.put("autoContinue", autoContinue);
        status.put("autoContinueRound", autoContinueRound);
        status.put("autoContinueCountdown", autoContinueCountdown);
        status.put("autoContinueMaxRounds", AUTO_CONTINUE_MAX_ROUNDS);
        addStatusExtras(status);
        return status;
    }

    public final void setAutoContinue(boolean enabled) {
        this.autoContinue = enabled;
        log.info("[{}] 自动续跑已{}", getPlatformName(), enabled ? "开启" : "关闭");
    }

    public final boolean isAutoContinue() {
        return autoContinue;
    }

    @Override
    public final boolean isRunning() {
        return isRunning;
    }

    /** 供 worker 检查点调用 */
    public final boolean shouldStop() {
        return shouldStop;
    }

    /**
     * 包装暂停感知的停止回调：worker 在每个检查点调它，暂停时原地阻塞等恢复。
     * 子类在 runOneRound 里设置给 worker 时统一用这个方法。
     */
    protected final java.util.function.Supplier<Boolean> pauseAwareStopChecker() {
        java.util.function.BooleanSupplier rawStop = this::shouldStop;
        return () -> {
            pauseGate.awaitIfPaused(getPlatformName(), rawStop,
                    () -> playwrightManager.heartbeat(getPlatformName()));
            return shouldStop();
        };
    }
}
