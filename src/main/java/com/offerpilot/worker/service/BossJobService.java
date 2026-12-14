package com.offerpilot.worker.service;

import com.microsoft.playwright.Page;
import com.offerpilot.application.service.BossService;
import com.offerpilot.application.service.ConfigService;
import com.offerpilot.worker.boss.Boss;
import com.offerpilot.worker.boss.BossConfig;
import com.offerpilot.worker.dto.JobProgressMessage;
import com.offerpilot.worker.manager.PlaywrightManager;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Boss直聘任务服务。
 *
 * <p>公共流程在 {@link AbstractJobService}；这里只保留 Boss 特有部分：
 * 启动前的封禁冷却检查、跨轮"已沟通"去重集合、今日上限与本地日额度、
 * 停止后 15 秒强制复位看门狗。</p>
 */
@Slf4j
@Service
public class BossJobService extends AbstractJobService<BossConfig> {

    private static final String PLATFORM = "boss";

    private final ConfigService configService;
    private final ObjectProvider<Boss> bossProvider;
    private final BossService bossService;
    private final com.offerpilot.application.service.LocalFilterService localFilterService;

    public BossJobService(PlaywrightManager playwrightManager, StartCooldown startCooldown,
                          TaskStateStore taskStateStore, DeliveryPauseGate pauseGate,
                          ConfigService configService, ObjectProvider<Boss> bossProvider,
                          BossService bossService,
                          com.offerpilot.application.service.LocalFilterService localFilterService) {
        super(playwrightManager, startCooldown, taskStateStore, pauseGate);
        this.configService = configService;
        this.bossProvider = bossProvider;
        this.bossService = bossService;
        this.localFilterService = localFilterService;
    }

    /**
     * 空转阈值按"跑完整圈"折算（2026-12-09，2026-12-14 增加薪资维度）。语义同智联：组合总量上千、
     * 一轮只跑 {@link Boss#MAX_COMBOS_PER_ROUND} 个，默认 3 轮空转会把任务提前收掉。
     */
    @Override
    protected int maxIdleRounds() {
        try {
            BossConfig cfg = configService.getBossConfig();
            int kw = cfg.getKeywords() == null ? 0 : cfg.getKeywords().size();
            int city = (cfg.getCityCode() == null || cfg.getCityCode().isEmpty()) ? 1 : cfg.getCityCode().size();
            // 维度取自【平台筛选配置】而不是本地判定配置 —— 搜索归平台配置管。
            // Boss 的 experience/degree 本身就是 List<String>，直接用 size。
            int exp = (cfg.getExperience() == null || cfg.getExperience().isEmpty()) ? 1 : cfg.getExperience().size();
            int deg = (cfg.getDegree() == null || cfg.getDegree().isEmpty()) ? 1 : cfg.getDegree().size();
            // 薪资多选参与组合展开；「不限」(0) 时按 1 档（不限）计算
            int sal = (cfg.getSalary() == null || cfg.getSalary().isEmpty()
                    || cfg.getSalary().contains(com.offerpilot.worker.utils.Constant.UNLIMITED_CODE))
                    ? 1 : cfg.getSalary().size();
            // 活跃度不参与组合展开（Boss 搜索 URL 没有活跃度参数），这里也不计入
            int total = Math.max(1, kw * city * exp * deg * sal);
            int rounds = (int) Math.ceil(total / (double) Boss.MAX_COMBOS_PER_ROUND);
            return Math.max(MAX_IDLE_ROUNDS, rounds + 2);
        } catch (Exception e) {
            return MAX_IDLE_ROUNDS;
        }
    }

    /** 本次任务的「已沟通」集合，跨轮共享（Boss 是 prototype） */
    private Set<String> chattedEncryptIds;

    /** 停止指令发出后，等待任务自行退出的宽限时间 */
    private static final long FORCE_RESET_GRACE_MS = 15_000L;

    @Override
    protected String platformDisplayName() {
        return "Boss直聘";
    }

    @Override
    protected String logPrefix() {
        return "Boss";
    }

    @Override
    protected boolean supportsDailyLimit() {
        return true;
    }

    @Override
    protected String checkStartPrecondition() {
        long banMs = startCooldown.banRemainingMs(PLATFORM);
        if (banMs <= 0) {
            return null;
        }
        String reason = startCooldown.banReason(PLATFORM);
        String msg = String.format(
                "Boss账号处于封禁冷却期，还需 %d 小时 %d 分钟（原因：%s）。期间不会发起任何投递，请勿反复点开始",
                banMs / 3_600_000L, (banMs / 60_000L) % 60,
                reason == null || reason.isBlank() ? "账号被限制访问" : reason);
        log.warn("[{}] 拒绝启动：{}", PLATFORM, msg);
        return msg;
    }

    @Override
    protected void beforeExecute() {
        chattedEncryptIds = new HashSet<>(bossService.listChattedEncryptIds());
        log.info("Boss 已沟通岗位去重集合初始化完成：{} 条", chattedEncryptIds.size());
    }

    @Override
    protected Page obtainPage(Consumer<JobProgressMessage> progress) {
        return playwrightManager.getBossPage();
    }

    @Override
    protected void pauseMonitoring() {
        playwrightManager.pauseBossMonitoring();
    }

    @Override
    protected void resumeMonitoring() {
        playwrightManager.resumeBossMonitoring();
    }

    @Override
    protected BossConfig loadConfig(Consumer<JobProgressMessage> progress) {
        return configService.getBossConfig();
    }

    @Override
    protected RoundOutcome runOneRound(Page page, BossConfig config,
                                       Consumer<JobProgressMessage> progress) {
        Boss boss = bossProvider.getObject();
        boss.setPage(page);
        boss.setChattedEncryptIds(chattedEncryptIds);
        boss.setConfig(config);
        boss.setProgressCallback((message, current, total) -> {
            if (current != null && total != null) {
                progress.accept(JobProgressMessage.progress(PLATFORM, message, current, total));
            } else {
                progress.accept(JobProgressMessage.info(PLATFORM, message));
            }
        });
        // 断点续跑：暂停时原地阻塞，恢复后返回原始 shouldStop 接着走
        boss.setShouldStopCallback(pauseAwareStopChecker());
        boss.prepare();

        try {
            int delivered = playwrightManager.callOnPlaywright(PLATFORM, boss::execute);
            RoundOutcome outcome = RoundOutcome.of(delivered);
            outcome.reachedLimit = boss.isDailyLimitReached();
            outcome.localQuotaReached = boss.isLocalQuotaReached();
            outcome.alreadyJudged = boss.getPreSkippedAlreadyChat();
            // execute() 内部可能把封禁异常消化成"正常返回"，这里必须再读一次标志
            fillBlocked(outcome, boss.isAccountBlocked(), boss.getAccountBlockedUrl(),
                    boss.getAccountBlockedUntil());
            return outcome;
        } catch (Exception e) {
            if (boss.isAccountBlocked()) {
                RoundOutcome outcome = RoundOutcome.of(0);
                fillBlocked(outcome, true, boss.getAccountBlockedUrl(), boss.getAccountBlockedUntil());
                outcome.fatalMessage = "Boss账号被限制访问（403），本次任务立即停止，请勿重启重试";
                return outcome;
            }
            throw e;
        }
    }

    private static void fillBlocked(RoundOutcome outcome, boolean blocked,
                                    String detail, long until) {
        if (blocked) {
            outcome.blocked = true;
            outcome.blockedDetail = detail;
            outcome.blockedUntil = until;
        }
    }

    @Override
    protected String buildRoundMessage(RoundOutcome outcome) {
        if (outcome.reachedLimit) {
            return String.format("已发起%d个聊天后撞上今日上限", outcome.delivered);
        }
        return String.format("发起%d个聊天", outcome.delivered);
    }

    @Override
    protected String buildSummary(SummaryContext ctx) {
        String dedupNote = ctx.totalAlreadyJudged > 0
                ? String.format("（另跳过%d个已沟通岗位，未打开详情页）", ctx.totalAlreadyJudged)
                : "";
        if (ctx.blockedHit) {
            return String.format("Boss账号被限制访问（403），已停止（本次共 %d 轮、发起%d个聊天）；"
                            + "已记 %s 封禁冷却，期间请勿重启重试",
                    ctx.roundsDone, ctx.totalDelivered, ctx.cooldownText);
        }
        if (ctx.limitHit) {
            return ctx.reachLocalQuota
                    ? String.format("已达设定的日投递上限（本地口径 150 个），任务收尾（本次共发起%d个聊天）",
                            ctx.totalDelivered)
                    : String.format("Boss今日沟通次数已达上限，任务结束（本次共发起%d个聊天）",
                            ctx.totalDelivered);
        }
        if (ctx.stopRequested) {
            return String.format("任务已手动停止，共 %d 轮、发起%d个聊天%s",
                    ctx.roundsDone, ctx.totalDelivered, dedupNote);
        }
        if (ctx.idleHit) {
            return String.format("连续 %d 轮无新岗位可投，已自动收尾（本次共 %d 轮、发起%d个聊天%s）",
                    ctx.idleRounds, ctx.roundsDone, ctx.totalDelivered, dedupNote);
        }
        return String.format("投递任务完成，共 %d 轮、共发起%d个聊天%s",
                ctx.roundsDone, ctx.totalDelivered, dedupNote);
    }

    @Override
    protected void afterDelivery(Page page, BossConfig config,
                                 Consumer<JobProgressMessage> progress) {
        // Boss 不在投递收尾时扫聊天记录：它要走一遍会话列表，是当前风控最敏感的平台，
        // 额外请求不如省下。黑名单由前端手动维护。
    }

    @Override
    protected void afterStopSignal() {
        // shouldStop 只在检查点生效；若任务卡在某个 Playwright 调用里，
        // 给 15 秒自行退出，超时就强制复位 isRunning，至少让界面能重新发起任务。
        // 只有 stopRequested 为真时才强制复位 —— 轮间休整 3 分钟 isRunning 全程为 true，
        // 不加这个判断看门狗会在休整期误触发，按钮又翻回「开始投递」。
        new Thread(() -> {
            long deadline = System.currentTimeMillis() + FORCE_RESET_GRACE_MS;
            while (isRunning && System.currentTimeMillis() < deadline) {
                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            if (isRunning && stopRequested) {
                log.warn("Boss投递任务在 {} 秒内未响应停止指令，强制复位运行状态（后台可能仍有残留操作）",
                        FORCE_RESET_GRACE_MS / 1000);
                isRunning = false;
                runningSince = 0L;
                try {
                    playwrightManager.resumeBossMonitoring();
                } catch (Exception ignored) {
                }
            }
        }, "boss-stop-watchdog").start();
    }

    @Override
    protected void addStatusExtras(Map<String, Object> status) {
        long banMs = startCooldown.banRemainingMs(PLATFORM);
        status.put("banRemainingMs", banMs);
        status.put("banRemainingHours", banMs / 3_600_000L);
        status.put("banned", banMs > 0);
        if (banMs > 0) {
            status.put("banReason", startCooldown.banReason(PLATFORM));
        }
    }

    @Override
    public String getPlatformName() {
        return PLATFORM;
    }
}
