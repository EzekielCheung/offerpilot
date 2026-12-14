package com.offerpilot.worker.service;

import com.microsoft.playwright.Page;
import com.offerpilot.application.service.ConfigService;
import com.offerpilot.worker.dto.JobProgressMessage;
import com.offerpilot.worker.manager.PlaywrightManager;
import com.offerpilot.worker.zhilian.ZhiLian;
import com.offerpilot.worker.zhilian.ZhilianConfig;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.util.function.Consumer;

/**
 * 智联招聘任务服务。
 *
 * <p>公共流程在 {@link AbstractJobService}；这里只保留智联特有部分：
 * 今日上限硬停、库内去重跳过统计、消息中心黑名单整理。</p>
 */
@Slf4j
@Service
public class ZhilianJobService extends AbstractJobService<ZhilianConfig> {

    private static final String PLATFORM = "zhilian";

    private final ObjectProvider<ZhiLian> zhilianProvider;
    private final ConfigService configService;
    private final com.offerpilot.application.service.LocalFilterService localFilterService;

    public ZhilianJobService(PlaywrightManager playwrightManager, StartCooldown startCooldown,
                             TaskStateStore taskStateStore, DeliveryPauseGate pauseGate,
                             ObjectProvider<ZhiLian> zhilianProvider, ConfigService configService,
                             com.offerpilot.application.service.LocalFilterService localFilterService) {
        super(playwrightManager, startCooldown, taskStateStore, pauseGate);
        this.zhilianProvider = zhilianProvider;
        this.configService = configService;
        this.localFilterService = localFilterService;
    }

    /**
     * 空转阈值按"跑完整圈"折算（2026-12-09）。
     * <p>搜索维度扩成 关键词×城市×经验×学历×薪资 后，总量可能上千，
     * 一轮只跑 {@link ZhiLian#MAX_COMBOS_PER_ROUND} 个；沿用默认的 3 轮空转就收尾，
     * 等于几千个组合里只扫了几十个就被判"投空"。</p>
     */
    @Override
    protected int maxIdleRounds() {
        try {
            ZhilianConfig cfg = configService.getZhilianConfig();
            int kw = cfg.getKeywords() == null ? 0 : cfg.getKeywords().size();
            // 智联的城市配置是一个逗号分隔的字符串
            String cities = cfg.getCityCode();
            int city = (cities == null || cities.trim().isEmpty()) ? 1 : cities.split("[,，]").length;
            // 维度取自【平台筛选配置】而不是本地判定配置 —— 搜索归平台配置管
            int exp = Math.max(1, com.offerpilot.application.service.LocalFilterService.split(cfg.getExperience()).size());
            int deg = Math.max(1, com.offerpilot.application.service.LocalFilterService.split(cfg.getDegree()).size());
            int sal = Math.max(1, com.offerpilot.worker.utils.SearchCombos.splitSalaryValues(cfg.getSalary()).size());
            // 活跃度不参与组合展开（智联搜索 URL 没有活跃度参数），这里也不计入
            int total = Math.max(1, kw * city * exp * deg * sal);
            int rounds = (int) Math.ceil(total / (double) ZhiLian.MAX_COMBOS_PER_ROUND);
            return Math.max(MAX_IDLE_ROUNDS, rounds + 2);
        } catch (Exception e) {
            return MAX_IDLE_ROUNDS;
        }
    }

    @Override
    protected String platformDisplayName() {
        return "智联招聘";
    }

    @Override
    protected String logPrefix() {
        return "智联";
    }

    @Override
    protected boolean supportsDailyLimit() {
        return true;
    }

    @Override
    protected Page obtainPage(Consumer<JobProgressMessage> progress) {
        return playwrightManager.getZhilianPage();
    }

    @Override
    protected void pauseMonitoring() {
        playwrightManager.pauseZhilianMonitoring();
    }

    @Override
    protected void resumeMonitoring() {
        playwrightManager.resumeZhilianMonitoring();
    }

    @Override
    protected ZhilianConfig loadConfig(Consumer<JobProgressMessage> progress) {
        return configService.getZhilianConfig();
    }

    @Override
    protected RoundOutcome runOneRound(Page page, ZhilianConfig config,
                                       Consumer<JobProgressMessage> progress) {
        ZhiLian zhilian = zhilianProvider.getObject();
        zhilian.setPage(page);
        zhilian.setConfig(config);
        zhilian.setProgressCallback((message, current, total) -> {
            if (current != null && total != null) {
                progress.accept(JobProgressMessage.progress(PLATFORM, message, current, total));
            } else {
                progress.accept(JobProgressMessage.info(PLATFORM, message));
            }
        });
        // 断点续跑：暂停时原地阻塞，恢复后返回原始 shouldStop 接着走
        zhilian.setShouldStopCallback(pauseAwareStopChecker());
        zhilian.prepare();

        try {
            int delivered = playwrightManager.callOnPlaywright(PLATFORM, zhilian::execute);
            RoundOutcome outcome = RoundOutcome.of(delivered);
            outcome.reachedLimit = zhilian.isLimitReached();
            outcome.localQuotaReached = zhilian.isLocalQuotaReached();
            outcome.duplicateSkips = zhilian.getAlreadyDeliveredSkips();
            fillBlocked(outcome, zhilian.isAccountBlocked(), zhilian.getAccountBlockedUrl(),
                    zhilian.getAccountBlockedUntil());
            return outcome;
        } catch (Exception e) {
            if (zhilian.isAccountBlocked()) {
                RoundOutcome outcome = RoundOutcome.of(0);
                fillBlocked(outcome, true, zhilian.getAccountBlockedUrl(), zhilian.getAccountBlockedUntil());
                outcome.fatalMessage = "智联账号被限制访问（403），本次任务立即停止，请勿重启重试";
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
        return outcome.reachedLimit
                ? String.format("已投递%d个后撞上今日上限", outcome.delivered)
                : String.format("投递%d个职位", outcome.delivered);
    }

    @Override
    protected String buildSummary(SummaryContext ctx) {
        if (ctx.blockedHit) {
            return String.format("智联账号被限制访问（403），已停止（本次共 %d 轮、投递%d个职位）；"
                            + "已记 %s 封禁冷却，期间请勿重启重试",
                    ctx.roundsDone, ctx.totalDelivered, ctx.cooldownText);
        }
        if (ctx.limitHit) {
            return ctx.reachLocalQuota
                    ? String.format("已达设定的日投递上限（本地口径 100 个），任务收尾（本次共投递%d个职位）",
                            ctx.totalDelivered)
                    : String.format("智联提示今日投递已达上限，任务结束（本次共投递%d个职位）",
                            ctx.totalDelivered);
        }
        if (ctx.stopRequested) {
            return String.format("任务已手动停止，共 %d 轮、投递%d个职位",
                    ctx.roundsDone, ctx.totalDelivered);
        }
        if (ctx.idleHit) {
            return ctx.duplicateSkips > 0
                    ? String.format("连续 %d 轮无新岗位可投，已自动收尾（本次共 %d 轮、投递%d个；"
                                    + "另有 %d 个岗位此前已投递过，跳过）",
                            ctx.idleRounds, ctx.roundsDone, ctx.totalDelivered, ctx.duplicateSkips)
                    : String.format("连续 %d 轮无新岗位可投，已自动收尾（本次共 %d 轮、投递%d个职位）",
                            ctx.idleRounds, ctx.roundsDone, ctx.totalDelivered);
        }
        return ctx.duplicateSkips > 0
                ? String.format("投递任务完成，共 %d 轮、共投递%d个职位（另有 %d 个此前已投递过，跳过）",
                        ctx.roundsDone, ctx.totalDelivered, ctx.duplicateSkips)
                : String.format("投递任务完成，共 %d 轮、共投递%d个职位",
                        ctx.roundsDone, ctx.totalDelivered);
    }

    @Override
    protected void afterDelivery(Page page, ZhilianConfig config,
                                 Consumer<JobProgressMessage> progress) {
        try {
            ZhiLian scanner = zhilianProvider.getObject();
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
            log.warn("智联黑名单同步失败（不影响投递结果）: {}", e.getMessage());
        }
    }

    @Override
    public String getPlatformName() {
        return PLATFORM;
    }
}
