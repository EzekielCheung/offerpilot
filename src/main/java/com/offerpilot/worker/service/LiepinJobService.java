package com.offerpilot.worker.service;

import com.microsoft.playwright.Page;
import com.offerpilot.application.service.ConfigService;
import com.offerpilot.application.service.LiepinService;
import com.offerpilot.worker.dto.JobProgressMessage;
import com.offerpilot.worker.liepin.Liepin;
import com.offerpilot.worker.liepin.LiepinConfig;
import com.offerpilot.worker.manager.PlaywrightManager;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * 猎聘任务服务。
 *
 * <p>公共流程（状态机、守护循环、暂停、冷却、收尾落库）都在
 * {@link AbstractJobService}；这里只保留猎聘特有的部分：
 * 已投递岗位去重集合、扫描数统计、聊天记录黑名单整理。</p>
 */
@Slf4j
@Service
public class LiepinJobService extends AbstractJobService<LiepinConfig> {

    private static final String PLATFORM = "liepin";

    private final ConfigService configService;
    private final ObjectProvider<Liepin> liepinProvider;
    private final LiepinService liepinService;
    private final com.offerpilot.application.service.LocalFilterService localFilterService;

    public LiepinJobService(PlaywrightManager playwrightManager, StartCooldown startCooldown,
                            TaskStateStore taskStateStore, DeliveryPauseGate pauseGate,
                            ConfigService configService, ObjectProvider<Liepin> liepinProvider,
                            LiepinService liepinService,
                            com.offerpilot.application.service.LocalFilterService localFilterService) {
        super(playwrightManager, startCooldown, taskStateStore, pauseGate);
        this.configService = configService;
        this.liepinProvider = liepinProvider;
        this.liepinService = liepinService;
        this.localFilterService = localFilterService;
    }

    /** 本次任务的「已判定」岗位集合，跨轮共享（Liepin 是 prototype） */
    private Set<Long> judgedJobIds;

    @Override
    protected String platformDisplayName() {
        return "猎聘";
    }

    /**
     * 猎聘支持"今日投递已达上限"收尾（2026-12-09）。
     * <p>此前没开这个能力：撞上限后站点弹「您已突破每日…」，卡片解析把提示当岗位，
     * 一轮接一轮空转。现在命中即结束整轮，不再自动续跑。</p>
     */
    @Override
    protected boolean supportsDailyLimit() {
        return true;
    }

    @Override
    protected String logPrefix() {
        return "猎聘";
    }

    @Override
    protected Page obtainPage(Consumer<JobProgressMessage> progress) {
        return playwrightManager.getLiepinPage();
    }

    @Override
    protected void pauseMonitoring() {
        playwrightManager.pauseLiepinMonitoring();
    }

    @Override
    protected void resumeMonitoring() {
        playwrightManager.resumeLiepinMonitoring();
    }

    @Override
    protected LiepinConfig loadConfig(Consumer<JobProgressMessage> progress) {
        return configService.getLiepinConfig();
    }

    /**
     * 猎聘的空转阈值不能用默认的 3 轮。
     *
     * <p>原因：猎聘把「关键词 × 城市」拍平成 60 个组合，每轮只跑
     * {@link com.offerpilot.worker.liepin.Liepin#MAX_COMBOS_PER_ROUND} = 10 个，
     * 靠 {@code comboRotation} 轮转覆盖。用默认的"连续 3 轮 0 产出就收尾"，
     * 等于只扫了 30 个组合就判定投空，剩下 30 个（另外一半城市/关键词）
     * <b>永远跑不到</b> —— 用户看到的就是"投着投着突然停了"。</p>
     *
     * <p>这里改成"跑完整整一圈所需的轮数 + 2 轮缓冲"：一圈 6 轮（60/10），
     * 即至少 8 轮全空才收尾。这样既不会提前停，也不会无限空转刷风控。</p>
     */
    @Override
    protected int maxIdleRounds() {
        try {
            LiepinConfig cfg = configService.getLiepinConfig();
            int kw = cfg.getKeywords() == null ? 0 : cfg.getKeywords().size();
            int city = (cfg.getCityCode() == null || cfg.getCityCode().isEmpty()) ? 1 : cfg.getCityCode().size();
            // 2026-12-14：搜索维度扩成 关键词×城市×经验×学历×活跃×薪资。
            // 注意维度取自【平台筛选配置】而不是本地判定配置 —— 搜索归平台配置管。
            int exp = Math.max(1, com.offerpilot.application.service.LocalFilterService.split(cfg.getExperience()).size());
            int deg = Math.max(1, com.offerpilot.application.service.LocalFilterService.split(cfg.getDegree()).size());
            int act = Math.max(1, com.offerpilot.application.service.LocalFilterService.split(cfg.getActivity()).size());
            int sal = Math.max(1, com.offerpilot.worker.utils.SearchCombos.splitSalaryValues(cfg.getSalary()).size());
            int total = Math.max(1, kw * city * exp * deg * act * sal);
            int roundsPerCycle = (int) Math.ceil(total / (double) com.offerpilot.worker.liepin.Liepin.MAX_COMBOS_PER_ROUND);
            return Math.max(MAX_IDLE_ROUNDS, roundsPerCycle + 2);
        } catch (Exception e) {
            return MAX_IDLE_ROUNDS;
        }
    }

    /**
     * 猎聘轮间休整 5-9 分钟随机（默认 3 分钟）。
     * <p>加强防风控：固定 3 分钟休息会让"开搜—投递—再开搜"呈现严格周期，
     * 而猎聘的验证页恰好对"规律性重复"最敏感。改成随机区间后节奏不再可预测。</p>
     */
    @Override
    protected long autoContinueRestMs() {
        return 5 * 60_000L + (long) (Math.random() * 4 * 60_000L);
    }

    @Override
    protected void beforeExecute() {
        // 每轮新建去重集合：初始值取库里已投递岗位（跨进程有效）
        judgedJobIds = new HashSet<>(liepinService.listDeliveredJobIds());
        log.info("猎聘去重集合初始化完成：{} 条已投递岗位", judgedJobIds.size());
    }

    @Override
    protected RoundOutcome runOneRound(Page page, LiepinConfig config,
                                       Consumer<JobProgressMessage> progress) {
        Liepin liepin = liepinProvider.getObject();
        liepin.setPage(page);
        liepin.setJudgedJobIds(judgedJobIds);
        liepin.setConfig(config);
        liepin.setProgressCallback((message, current, total) -> {
            if (current != null && total != null) {
                progress.accept(JobProgressMessage.progress(PLATFORM, message, current, total));
            } else {
                progress.accept(JobProgressMessage.info(PLATFORM, message));
            }
        });
        // 断点续跑：暂停时原地阻塞，恢复后返回原始 shouldStop 接着走
        liepin.setShouldStopCallback(pauseAwareStopChecker());

        try {
            int delivered = playwrightManager.callOnPlaywright(PLATFORM, liepin::execute);
            RoundOutcome outcome = RoundOutcome.of(delivered);
            outcome.scanned = liepin.getScannedCount();
            outcome.alreadyJudged = liepin.getAlreadyJudgedSkips();
            // 2026-12-09：猎聘也支持"今日投递已达上限"收尾（站内弹窗被识别时整车结束）
            outcome.reachedLimit = liepin.isDailyLimitReached();
            // execute() 内部把封禁异常消化后可能"正常返回"，这里必须再读一次标志
            fillBlocked(outcome, liepin.isAccountBlocked(), liepin.getAccountBlockedUrl(),
                    liepin.getAccountBlockedUntil());
            return outcome;
        } catch (Exception e) {
            if (liepin.isAccountBlocked()) {
                RoundOutcome outcome = RoundOutcome.of(0);
                fillBlocked(outcome, true, liepin.getAccountBlockedUrl(), liepin.getAccountBlockedUntil());
                outcome.fatalMessage = "猎聘账号被限制访问（403），本次任务立即停止，请勿重启重试";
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
        if (outcome.delivered == 0 && outcome.scanned > 0) {
            return String.format("本轮无新岗位，已扫描%d个、发起0个聊天", outcome.scanned);
        }
        return String.format("共发起%d个聊天", outcome.delivered);
    }

    @Override
    protected String buildSummary(SummaryContext ctx) {
        String dedupNote = ctx.totalAlreadyJudged > 0
                ? String.format("（另跳过%d个本轮已判定的岗位）", ctx.totalAlreadyJudged)
                : "";
        if (ctx.blockedHit) {
            return String.format("猎聘账号被限制访问（403），已停止（本次共 %d 轮、发起%d个聊天）；"
                            + "已记 %s 封禁冷却，期间请勿重启重试",
                    ctx.roundsDone, ctx.totalDelivered, ctx.cooldownText);
        }
        if (ctx.limitHit) {
            return String.format("猎聘提示今日投递已达上限，任务结束（本次共 %d 轮、发起%d个聊天、扫描%d个%s）；"
                            + "等配额恢复后再启动",
                    ctx.roundsDone, ctx.totalDelivered, ctx.totalScanned, dedupNote);
        }
        if (ctx.stopRequested) {
            return String.format("任务已手动停止，共 %d 轮、发起%d个聊天%s",
                    ctx.roundsDone, ctx.totalDelivered, dedupNote);
        }
        if (ctx.idleHit) {
            return String.format("连续 %d 轮无新岗位可投，已自动收尾（本次共 %d 轮、发起%d个聊天、扫描%d个%s）",
                    ctx.idleRounds, ctx.roundsDone, ctx.totalDelivered, ctx.totalScanned, dedupNote);
        }
        if (ctx.totalDelivered == 0) {
            return String.format("本次共 %d 轮、扫描%d个%s、发起0个聊天（岗位均不匹配筛选条件）",
                    ctx.roundsDone, ctx.totalScanned, dedupNote);
        }
        return String.format("投递任务完成，共 %d 轮、发起%d个聊天、扫描%d个%s",
                ctx.roundsDone, ctx.totalDelivered, ctx.totalScanned, dedupNote);
    }

    @Override
    protected void afterDelivery(Page page, LiepinConfig config,
                                 Consumer<JobProgressMessage> progress) {
        try {
            Liepin scanner = liepinProvider.getObject();
            scanner.setPage(page);
            scanner.setProgressCallback((message, current, total) ->
                    progress.accept(JobProgressMessage.info(PLATFORM, message)));
            scanner.setShouldStopCallback(() -> false);
            int newBlack = playwrightManager.callOnPlaywright(PLATFORM, scanner::syncBlacklistFromChats);
            if (newBlack > 0) {
                progress.accept(JobProgressMessage.info(PLATFORM,
                        String.format("已自动加入黑名单：%d 家公司", newBlack)));
            }
        } catch (Exception e) {
            log.warn("猎聘黑名单同步失败（不影响投递结果）: {}", e.getMessage());
        }
    }

    @Override
    protected void addStatusExtras(Map<String, Object> status) {
        TaskStateStore.RunState last = taskStateStore.lastRun(PLATFORM);
        if (last != null) {
            status.put("lastRunFinishedNaturally", TaskStateStore.STATE_FINISHED.equals(last.state));
            status.put("lastRunStoppedByUser", TaskStateStore.STATE_STOPPED.equals(last.state));
        }
    }

    @Override
    public String getPlatformName() {
        return PLATFORM;
    }
}
