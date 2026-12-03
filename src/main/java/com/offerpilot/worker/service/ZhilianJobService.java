package com.offerpilot.worker.service;

import com.offerpilot.application.service.ConfigService;
import com.offerpilot.worker.dto.JobProgressMessage;
import com.offerpilot.worker.manager.PlaywrightManager;
import com.offerpilot.worker.zhilian.ZhiLian;
import com.offerpilot.worker.zhilian.ZhilianConfig;
import com.microsoft.playwright.Page;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;

/**
 * 智联招聘任务服务
 * 管理智联招聘平台的投递任务执行和状态
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ZhilianJobService implements JobPlatformService {
    private static final String PLATFORM = "zhilian";

    private final PlaywrightManager playwrightManager;
    private final ObjectProvider<ZhiLian> zhilianProvider;
    private final StartCooldown startCooldown;
    private final ConfigService configService;
    private final TaskStateStore taskStateStore;
    /** 断点续跑：暂停闸门 */
    private final DeliveryPauseGate pauseGate;

    /** 本次任务的进度回调引用，供 pause/resume 时主动推一条状态消息给前端 */
    private volatile Consumer<JobProgressMessage> progressCallbackRef;

    // 任务运行状态
    private volatile boolean isRunning = false;
    // 停止标志
    private volatile boolean shouldStop = false;
    // 本次任务启动时刻：用于挡住"双击开始按钮 → 第二次点落在停止上"的误触
    private volatile long runStartedAt = 0L;

    /**
     * 启动互斥门：覆盖"从检查浏览器到任务真正结束"的整个生命周期。
     * <p>{@code isRunning} 的 check-then-act 在用户连点开始时会失效 ——
     * 多个线程都先看到 false 再各自置 true，同一个浏览器被并发操作，
     * 互相打断 navigate 直接把 Playwright 搞崩。这个原子门保证同平台只跑一轮。</p>
     */
    private final java.util.concurrent.atomic.AtomicBoolean startGuard =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    /**
     * 本轮是否被用户主动点了「停止投递」。
     * <p>用来区分两种结局：自然跑完 → {@code finished}，手动停止 → {@code stopped}。
     * 不区分的话前端只知道 isRunning=false，两种结局长得一模一样。</p>
     */
    private volatile boolean stopRequested = false;

    /**
     * 自动续跑（2026-11-28 19:00 按用户要求新增，与猎聘同一套结构）。
     *
     * <p><b>用户诉求：</b>「变成开始投递状态 … 变成开始投递后会触发点击然后接着投递」。
     * 实现上<b>不是</b>让前端轮询模拟点击（要处理按钮误触、3 秒启动保护期、冷却期一堆边界），
     * 而是让本服务在整个续跑期间<b>保持 isRunning = true</b> —— 前端一直看到「停止投递」，
     * 按钮压根不会翻回「开始投递」，问题从源头消失。</p>
     *
     * <p><b>原来智联完全没有续跑</b>：单轮跑完直接落 finally 把 isRunning 置 false，
     * 用户看到的就是"跑完就停了、根本没续上"。</p>
     *
     * <p><b>终止条件</b>：用户点停止、智联提示今日上限（{@code isLimitReached}）、
     * 连续 {@code MAX_IDLE_ROUNDS} 轮 0 投递。</p>
     *
     * <p><b>不做轮次上限</b>（2026-11-29 按用户要求）：原来 6 轮上限一到就收尾，
     * 用户看到的就是"投着投着按钮又翻回开始投递"。11-29 智联实测 6 轮 / 90 分钟 / 只投 4 个，
     * 其中第 3~6 轮连续 4 轮 0 投递，合计 55 分钟纯发请求不产出 —— 库里的 1014 个岗位
     * 已投递 1012 个，池子基本枯竭。所以上限取消必须配空转闸（{@link #MAX_IDLE_ROUNDS}）。</p>
     *
     * <p>2026-11-28 那版注释里写过"不做 0 投递刹车，宁可空转让用户自己看到 0 产出"——
     * 那条在<b>有轮次上限</b>的前提下成立（最多空转到上限就停）。取消上限后不成立，
     * 池子投空就变成永远运行中、一个都不投，比提前收尾更糟。</p>
     */
    private static final long AUTO_CONTINUE_REST_MS = 3 * 60 * 1000L;

    /**
     * 自动续跑<b>不设轮次上限</b>（2026-11-29 按用户要求）。
     * <p>保留这个判断结构是为了不动控制流，{@code Integer.MAX_VALUE} 实际永不触发。</p>
     */
    private static final int AUTO_CONTINUE_MAX_ROUNDS = Integer.MAX_VALUE;

    /** 连续多少轮 0 投递就收尾（取 3：单轮 0 是偶然，连续 3 轮才说明池子真没了） */
    private static final int MAX_IDLE_ROUNDS = 3;

    /**
     * 连续多少轮"整轮抛异常"就收尾（2026-11-29 新增）。
     * <p>失败分支原先写的是「不续跑 或 跑满轮次上限」→ 收尾，否则 continue
     * —— 上限改成 {@code Integer.MAX_VALUE} 后「跑满上限」永不成立，抛异常的轮次会变成
     * <b>跳过 3 分钟休整的热重试</b>。原来的 6 轮上限恰好在兜这个坑，取消上限就得单独补回来。
     * 取 3：连续 3 轮都失败基本是环境坏了，再试只会累积风控分。</p>
     */
    private static final int MAX_CONSECUTIVE_FAILS = 3;
    /** 用户是否要自动续跑（默认开；可通过 /auto-continue 接口关掉） */
    private volatile boolean autoContinue = true;
    /** 已自动续跑的轮数（从第 2 轮起算） */
    private volatile int autoContinueRound = 0;
    /** 距离下次续跑的剩余秒数（仅用于 /status 展示倒计时，0 表示不在等待中） */
    private volatile int autoContinueCountdown = 0;

    @Override
    public void executeDelivery(Consumer<JobProgressMessage> progressCallback) {
        if (isRunning) {
            progressCallback.accept(JobProgressMessage.warning(PLATFORM, "任务已在运行中"));
            return;
        }
        // 原子抢占：并发进来的第二个请求在这里被挡掉
        if (!startGuard.compareAndSet(false, true)) {
            log.info("智联已有启动/投递流程在进行中，忽略这次重复启动请求");
            progressCallback.accept(JobProgressMessage.warning(PLATFORM, "任务正在启动中，请勿重复点击"));
            return;
        }
        progressCallbackRef = progressCallback;
        // 新一轮开始：清掉上一轮可能残留的暂停态
        pauseGate.clear(PLATFORM);

        // 收尾原因：写进 taskStateStore，供"上次任务是怎么结束的"这条线索使用
        String deliveredSummary = "已结束";
        // 只有真的进入运行态才回写结束状态；被冷却/未登录拦下时不能覆盖上次的真实结果
        boolean stateMarked = false;
        // 整个守护循环期间累计的投递数（跨轮累加，收尾时给一个总数）
        int totalDelivered = 0;
        // 本次守护一共跑了几轮
        int roundsDone = 0;
        // 智联提示今日上限时必须立刻收尾 —— 这是"今日已达上限"那个唯一例外
        boolean limitHit = false;
        // 上限是我们自己的日额度（100）触发的，不是站点弹窗（决定收尾文案）
        boolean reachLocalQuota = false;
        // 因为"库里已投递过"而跳过的卡片总数（跨轮累加，用于解释 0 投递）
        int duplicateSkips = 0;
        // 连续 0 产出的轮数（2026-11-29 新增，取消轮次上限后的空转闸）
        int idleRounds = 0;
        // 收尾是不是"连续空转"导致的（别把空转说成"任务完成"）
        boolean idleHit = false;
        // 连续整轮抛异常的轮数（2026-11-29 新增，见 MAX_CONSECUTIVE_FAILS）
        int consecutiveFails = 0;
        // 本轮有没有命中账号级封禁（403 / 访问受限）。
        // 一旦命中就**不能再续跑**：账号此刻被站点拒绝，重启一轮只是在加深标记。
        boolean blockedHit = false;
        // 命中的拦截页 URL，只用于日志与冷却原因
        String blockedDetail = null;
        // 站点在拦截页上给出的解封时刻（epoch 毫秒），0 = 没读到，回落默认 8 小时
        long blockedUntil = 0L;
        // 镜像到循环外：403 走的是异常路径，catch 里也要能读到它的状态
        ZhiLian lastZhilian = null;
        try {
            // 浏览器可能已被手动关闭 / 崩溃，先确保可用，必要时重新拉起
            progressCallback.accept(JobProgressMessage.info(PLATFORM, "检查浏览器状态..."));
            playwrightManager.ensureReady("zhilian");

            // 获取智联招聘页面实例
            Page page = playwrightManager.getZhilianPage();
            if (page == null) {
                progressCallback.accept(JobProgressMessage.error(PLATFORM, "智联招聘页面未初始化"));
                return;
            }

            // 检查是否已登录
            if (!playwrightManager.isLoggedIn(PLATFORM)) {
                progressCallback.accept(JobProgressMessage.error(PLATFORM, "请先登录智联招聘"));
                return;
            }

            // 启动冷却：同一平台短时间内反复启停会被站点判定为机器行为。
            // 现在不拒绝、只自动延后，用户点一次就开始。
            progressCallback.accept(JobProgressMessage.info(PLATFORM, "检查启停节奏..."));
            // isRunning 必须**在等待冷却之前**置 true。
            // 否则等待期间（最长 3 分钟）/status 仍报 isRunning=false：前端 5 秒一轮的
            // 轮询会把按钮从「启动中」翻回「开始投递」，用户以为启动失败去连点，
            // 而每次点击都撞在 startGuard 上（日志"已有启动/投递流程在进行中"）；
            // 同时 /stop 也会因为 isRunning=false 回"没有正在运行的任务"，连取消都取消不掉。
            shouldStop = false;
            // 每轮启动都要复位：否则上一轮点过停止，这一轮自然跑完也会被记成"被停止"。
            // 放在等待之前复位，等待期间用户点停止才能被保留下来（放到等待之后会把它抹掉）。
            stopRequested = false;
            isRunning = true;
            if (!startCooldown.acquireAndWait(PLATFORM, "智联招聘", this::shouldStop,
                    waitSec -> progressCallback.accept(JobProgressMessage.info(PLATFORM,
                            String.format("距上次启停太近，%d 秒后自动启动（等待期间可点停止取消）", waitSec))))) {
                progressCallback.accept(JobProgressMessage.info(PLATFORM, "已在等待期间取消启动"));
                return;
            }

            // 注意：isRunning 在**整个守护循环期间**保持 true，只在 finally 里落回 false。
            // 这是"按钮不再翻回开始投递"的关键 —— 单轮结束不等于任务结束。
            autoContinueRound = 0;
            runStartedAt = System.currentTimeMillis();
            // 落库：进程重启后能看出"上次是跑到一半被打断的"，而不是一律显示未运行
            // （放在冷却之后：等待期间被取消不能把状态写成 running）
            taskStateStore.markRunning(PLATFORM);
            stateMarked = true;

            // 暂停后台登录监控，避免与投递流程并发访问同一Page
            playwrightManager.pauseZhilianMonitoring();

            // 加载配置（统一从 zhilian_config 专表读取）
            ZhilianConfig config = configService.getZhilianConfig();
            progressCallback.accept(JobProgressMessage.info(PLATFORM, "配置加载成功"));

            // 创建ZhiLian实例并执行投递
            ZhiLian.ProgressCallback zhilianCallback = (message, current, total) -> {
                if (current != null && total != null) {
                    progressCallback.accept(JobProgressMessage.progress(PLATFORM, message, current, total));
                } else {
                    progressCallback.accept(JobProgressMessage.info(PLATFORM, message));
                }
            };

            // ===== 守护循环：一轮跑完接着下一轮，直到用户点停止、撞上限、或跑满轮次上限 =====
            while (true) {
                roundsDone++;
                if (shouldStop()) {
                    stopRequested = true;
                    break;
                }

                // 第 2 轮起：浏览器可能在上轮中途崩过，也可能因为过验证换了页，
                // 必须重新拿一次页面引用（局部变量 page 是循环外取的，可能已失效）
                if (roundsDone > 1) {
                    try {
                        playwrightManager.ensureReady("zhilian");
                        page = playwrightManager.getZhilianPage();
                        if (page == null) {
                            progressCallback.accept(JobProgressMessage.error(PLATFORM, "智联招聘页面未初始化"));
                            break;
                        }
                    } catch (Exception e) {
                        log.error("智联第 {} 轮开始前重建浏览器失败", roundsDone, e);
                        progressCallback.accept(JobProgressMessage.error(PLATFORM,
                                String.format("第 %d 轮开始前准备浏览器失败: %s", roundsDone, e.getMessage())));
                        // 连续失败闸：这里的 continue 同样跳过轮间休整，不加闸会热重试
                        consecutiveFails++;
                        if (!autoContinue || consecutiveFails >= MAX_CONSECUTIVE_FAILS) {
                            deliveredSummary = consecutiveFails >= MAX_CONSECUTIVE_FAILS
                                    ? String.format("连续 %d 轮准备浏览器失败，已停止自动续跑（最后一次: %s）",
                                            consecutiveFails, e.getMessage())
                                    : "第 " + roundsDone + " 轮开始前准备浏览器失败: " + e.getMessage();
                            break;
                        }
                        continue;
                    }
                }

                progressCallback.accept(JobProgressMessage.info(PLATFORM,
                        roundsDone == 1 ? "开始投递任务..."
                                : String.format("开始第 %d 轮投递（自动续跑）...", roundsDone)));

                final int deliveredCount;
                final boolean reachedLimit;
                try {
                    // 每轮都必须重新取 Bean：ZhiLian 是 prototype 作用域，
                    // 复用同一个实例会让 resultList 跨轮累加
                    ZhiLian zhilian = zhilianProvider.getObject();
                    // 镜像到循环外：下面 catch 里要靠它判断「这轮是不是被封了」
                    lastZhilian = zhilian;
                    zhilian.setPage(page);
                    zhilian.setConfig(config);
                    zhilian.setProgressCallback(zhilianCallback);
                    // 断点续跑：暂停时原地阻塞在检查点，恢复后返回原始 shouldStop 接着走
                    java.util.function.BooleanSupplier rawStop = this::shouldStop;
                    zhilian.setShouldStopCallback(() -> {
                        pauseGate.awaitIfPaused(PLATFORM, rawStop,
                                () -> playwrightManager.heartbeat(PLATFORM));
                        return shouldStop();
                    });
                    zhilian.prepare();

                    // 必须跑在 Playwright 专用线程上，否则会和后台登录监控并发操作同一条连接
                    deliveredCount = playwrightManager.callOnPlaywright("zhilian", zhilian::execute);
                    reachedLimit = zhilian.isLimitReached();
                    // 区分"站点说满了"和"到我们设的日上限了"，收尾文案不同
                    reachLocalQuota = zhilian.isLocalQuotaReached();
                    // 去重跳过数累加（跨轮），收尾时要能说明"为什么投递 0 个"
                    duplicateSkips += zhilian.getAlreadyDeliveredSkips();
                    // execute() 内部把封禁异常消化掉之后是「正常返回」的，
                    // 所以这里必须再读一次标志，不能只靠 catch（2026-12-03）
                    if (zhilian.isAccountBlocked()) {
                        blockedHit = true;
                        blockedDetail = zhilian.getAccountBlockedUrl();
                        blockedUntil = zhilian.getAccountBlockedUntil();
                    }
                } catch (Exception e) {
                    // 账号级封禁优先判：这类失败**不能**算普通失败、不能续跑。
                    // 旧逻辑会把它当「第 N 轮投递失败」重试 3 次，每次都是在撞同一堵墙。
                    if (lastZhilian != null && lastZhilian.isAccountBlocked()) {
                        blockedHit = true;
                        blockedDetail = lastZhilian.getAccountBlockedUrl();
                        blockedUntil = lastZhilian.getAccountBlockedUntil();
                        log.error("智联第 {} 轮命中账号级封禁（403），停止整个任务，不再续跑", roundsDone);
                        progressCallback.accept(JobProgressMessage.error(PLATFORM,
                                "智联账号被限制访问（403），本次任务立即停止，请勿重启重试"));
                        break;
                    }
                    log.error("智联第 {} 轮投递失败", roundsDone, e);
                    progressCallback.accept(JobProgressMessage.error(PLATFORM,
                            String.format("第 %d 轮投递失败: %s", roundsDone, e.getMessage())));
                    // 单轮失败不等于任务失败：浏览器可能崩了，下一轮 ensureReady 会重建
                    // 连续失败闸（2026-11-29）：上限取消后 roundsDone >= MAX 永不成立，
                    // 不加这道闸就会跳过轮间休整一路热重试（continue 直接回循环头）。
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

                totalDelivered += (deliveredCount > 0 ? deliveredCount : 0);
                // 这一轮没抛异常 → 环境是好的，连续失败计数归零
                consecutiveFails = 0;

                // 账号级封禁：立刻收尾，不进入"是否续跑"的判断。
                // 放在"今日上限/停止/空转"之前：撞了封禁就不该再看这些常规条件（2026-12-03）
                if (blockedHit) {
                    break;
                }

                String roundMsg = buildRoundMessage(deliveredCount, reachedLimit);
                log.info("智联第 {} 轮结束：{}", roundsDone, roundMsg);
                progressCallback.accept(JobProgressMessage.info(PLATFORM,
                        String.format("第 %d 轮结束：%s", roundsDone, roundMsg)));

                // 今日上限是唯一必须立刻停的例外：再跑也是白跑，而且会加重风控
                if (reachedLimit) {
                    limitHit = true;
                    break;
                }

                // 用户点了停止 → 立刻收尾，不做任何等待
                if (shouldStop()) {
                    stopRequested = true;
                    break;
                }

                // 决定要不要续跑：开关关掉、连续空转、跑满轮次上限（现为 Integer.MAX_VALUE，实际不触发）。
                //
                // 空转闸（2026-11-29 新增，取消轮次上限的必备配套）：
                // 智联这个池子最大的平台最容易碰上"岗位都投过了"——11-29 第 3~6 轮连续 4 轮
                // 0 投递，合计 55 分钟只是在反复发搜索请求。无上限又无闸的话，
                // 界面会永远停在「停止投递」，用户看到的是任务卡住，实际一个都不投。
                idleRounds = deliveredCount <= 0 ? idleRounds + 1 : 0;

                boolean underRoundCap = autoContinueRound + 1 < AUTO_CONTINUE_MAX_ROUNDS;
                if (!autoContinue || !underRoundCap || idleRounds >= MAX_IDLE_ROUNDS) {
                    if (!autoContinue) {
                        progressCallback.accept(JobProgressMessage.info(PLATFORM, "已关闭自动续跑，本次任务收尾"));
                    } else if (idleRounds >= MAX_IDLE_ROUNDS) {
                        log.info("智联连续 {} 轮 0 投递，判定候选池已投空，主动收尾", idleRounds);
                        progressCallback.accept(JobProgressMessage.info(PLATFORM,
                                String.format("连续 %d 轮没有新岗位可投（累计已投递 %d 个），自动收尾",
                                        idleRounds, totalDelivered)));
                        idleHit = true;
                    } else {
                        progressCallback.accept(JobProgressMessage.info(PLATFORM,
                                String.format("已自动续跑 %d 轮，达到轮次上限，收尾交回手动判断",
                                        AUTO_CONTINUE_MAX_ROUNDS)));
                    }
                    break;
                }

                // 轮间休整：给账号冷下来，同时让站点看到的间隔像真人
                autoContinueRound++;
                progressCallback.accept(JobProgressMessage.info(PLATFORM,
                        String.format("第 %d 轮已跑完，%d 分钟后自动开始第 %d 轮（点「停止投递」可随时取消）",
                                roundsDone, AUTO_CONTINUE_REST_MS / 60000, roundsDone + 1)));
                if (!sleepForAutoContinue(AUTO_CONTINUE_REST_MS)) {
                    // 等待期间用户点了停止
                    stopRequested = true;
                    break;
                }
            }

            // 收尾文案：区分"账号被封"、"今日上限（站点/本地两种）"、"被停止"、"连续空转"、"有产出"
            if (blockedHit) {
                // 写封禁冷却：优先用拦截页上站点给出的解封时刻，读不到才回落 8 小时。
                // 键是 BAN_COOLDOWN_<platform>，与 Boss/猎聘共用一张 config 表，
                // 所以进程重启后依然拦得住（2026-12-03）。
                String reason = "智联账号级封禁（403）"
                        + (blockedDetail == null || blockedDetail.isBlank() ? "" : "：" + blockedDetail);
                long now = System.currentTimeMillis();
                // 留 1 分钟缓冲：页面时间只精确到分钟，卡在整点前后容易被判成"还没解封"
                long cooldownMs = (blockedUntil > now + 60_000L)
                        ? (blockedUntil - now)
                        : StartCooldown.BAN_COOLDOWN_MILLIS;
                startCooldown.markBanned(PLATFORM, cooldownMs, reason);
                long hours = cooldownMs / 3_600_000L;
                long mins = (cooldownMs / 60_000L) % 60;
                String cooldownText = hours > 0 ? String.format("%d 小时 %d 分", hours, mins)
                        : String.format("%d 分钟", mins);
                deliveredSummary = String.format(
                        "智联账号被限制访问（403），已停止（本次共 %d 轮、投递%d个职位）；"
                                + "已记 %s 封禁冷却，期间请勿重启重试",
                        roundsDone, totalDelivered, cooldownText);
            } else if (limitHit) {
                // 站点弹的"今日已达上限"和我们的日上限（100）都要收尾，但原因完全不同，
                // 必须分开说 —— 站点满 = 今天真的投不了了；本地满 = 到设定为止，站点还有额度。
                deliveredSummary = reachLocalQuota
                        ? String.format("已达设定的日投递上限（本地口径 100 个），任务收尾（本次共投递%d个职位）",
                                totalDelivered)
                        : String.format("智联提示今日投递已达上限，任务结束（本次共投递%d个职位）",
                                totalDelivered);
            } else if (stopRequested) {
                deliveredSummary = String.format("任务已手动停止，共 %d 轮、投递%d个职位",
                        roundsDone, totalDelivered);
            } else if (idleHit) {
                // 空转收尾不能说成"任务完成"：用户会以为投满了，实际是没岗位可投了。
                // 带上"已投递过而跳过"的数量 —— 这样"没岗位可投"是"库里都投过了"
                // 还是"筛选太严"一眼能分出来。
                deliveredSummary = duplicateSkips > 0
                        ? String.format("连续 %d 轮无新岗位可投，已自动收尾（本次共 %d 轮、投递%d个；"
                                        + "另有 %d 个岗位此前已投递过，跳过）",
                                idleRounds, roundsDone, totalDelivered, duplicateSkips)
                        : String.format("连续 %d 轮无新岗位可投，已自动收尾（本次共 %d 轮、投递%d个职位）",
                                idleRounds, roundsDone, totalDelivered);
            } else {
                deliveredSummary = duplicateSkips > 0
                        ? String.format("投递任务完成，共 %d 轮、共投递%d个职位（另有 %d 个此前已投递过，跳过）",
                                roundsDone, totalDelivered, duplicateSkips)
                        : String.format("投递任务完成，共 %d 轮、共投递%d个职位", roundsDone, totalDelivered);
            }
            if (blockedHit) {
                // 封禁是失败态收尾，不能用 success：否则前端颜色和文案都会说"完成了"
                progressCallback.accept(JobProgressMessage.warning(PLATFORM, deliveredSummary));
            } else {
                progressCallback.accept(JobProgressMessage.success(PLATFORM, deliveredSummary));
            }

            // 投递收尾后整理黑名单：智联消息中心有平台自带的「不合适」分类，
            // 直接读那个分类最准。全程吞异常——拉黑失败不能让一次成功的投递变成失败。
            // 封禁时不扫：它要导航到消息中心，账号正被拒绝时每多发一个请求都在加深标记。
            if (blockedHit) {
                log.info("智联账号处于封禁状态，跳过聊天记录扫描（不再发额外请求）");
            } else {
                try {
                    ZhiLian scanner = zhilianProvider.getObject();
                    scanner.setPage(page);
                    scanner.setProgressCallback(zhilianCallback);
                    scanner.setShouldStopCallback(() -> false);
                    int newBlack = playwrightManager.callOnPlaywright("zhilian", scanner::syncBlacklistFromChats);
                    if (newBlack > 0) {
                        progressCallback.accept(JobProgressMessage.info(PLATFORM,
                                String.format("已自动加入黑名单：%d 家公司", newBlack)));
                    }
                } catch (Exception e) {
                    log.warn("智联黑名单同步失败（不影响投递结果）: {}", e.getMessage());
                }
            }
        } catch (Exception e) {
            // 兜底：封禁的异常如果在循环外被抛出（例如收尾阶段又触发一次导航），
            // 也要写冷却，否则用户下次启动会立刻再撞一次
            if (blockedHit || (lastZhilian != null && lastZhilian.isAccountBlocked())) {
                String detail = blockedDetail != null ? blockedDetail
                        : (lastZhilian == null ? "" : lastZhilian.getAccountBlockedUrl());
                startCooldown.markBanned(PLATFORM, StartCooldown.BAN_COOLDOWN_MILLIS,
                        "智联账号级封禁（403）"
                                + (detail == null || detail.isBlank() ? "" : "：" + detail));
            }
            log.error("智联招聘投递任务执行失败", e);
            deliveredSummary = "投递失败: " + e.getMessage();
            progressCallback.accept(JobProgressMessage.error(PLATFORM, "投递失败: " + e.getMessage()));
        } finally {
            autoContinueCountdown = 0;
            isRunning = false;
            shouldStop = false;
            // 任务收尾：清掉暂停态与回调引用，别让"暂停"残留到下一轮
            pauseGate.clear(PLATFORM);
            progressCallbackRef = null;
            // 释放启动门：必须是最后一步，保证"任务真的结束了"才允许下一次启动
            startGuard.set(false);
            // 记录收尾时刻：拦住"刚结束就重启"，这是最容易被站点判定为机器行为的一种
            startCooldown.markFinished(PLATFORM);
            if (stateMarked) {
                taskStateStore.markFinished(PLATFORM,
                        stopRequested ? TaskStateStore.STATE_STOPPED : TaskStateStore.STATE_FINISHED,
                        deliveredSummary);
            }
            // 恢复后台登录监控
            try {
                playwrightManager.resumeZhilianMonitoring();
            } catch (Exception ignored) {}
        }
    }

    /** 单轮收尾文案 */
    private String buildRoundMessage(int deliveredCount, boolean reachedLimit) {
        if (reachedLimit) {
            return String.format("已投递%d个后撞上今日上限", deliveredCount);
        }
        return String.format("投递%d个职位", deliveredCount);
    }

    /**
     * 轮间休整：按秒切片睡，每秒更新倒计时并检查停止指令。
     *
     * @return true 表示睡满；false 表示等待期间用户点了停止
     */
    private boolean sleepForAutoContinue(long millis) {
        long deadline = System.currentTimeMillis() + millis;
        while (System.currentTimeMillis() < deadline) {
            // 暂停期间倒计时冻结，并持续打心跳避免看门狗误判卡死
            pauseGate.awaitIfPaused(PLATFORM, this::shouldStop,
                    () -> playwrightManager.heartbeat(PLATFORM));
            if (shouldStop()) {
                autoContinueCountdown = 0;
                return false;
            }
            // 暂停跨越了整个休整窗口：恢复后直接进入下一轮，不再补等
            if (System.currentTimeMillis() >= deadline) {
                break;
            }
            int remainSec = (int) ((deadline - System.currentTimeMillis()) / 1000);
            autoContinueCountdown = Math.max(0, remainSec);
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
    public boolean pauseDelivery() {
        if (!isRunning) {
            log.info("[{}] 没有运行中的任务，暂停请求忽略", PLATFORM);
            return false;
        }
        pauseGate.pause(PLATFORM);
        Consumer<JobProgressMessage> cb = progressCallbackRef;
        if (cb != null) {
            cb.accept(JobProgressMessage.warning(PLATFORM,
                    "投递已暂停，任务停在最近的检查点等待恢复；期间不会重新导航、不会重复投递"));
        }
        return true;
    }

    /** 恢复投递：worker 在下一个检查点自然继续 */
    public boolean resumeDelivery() {
        if (!pauseGate.isPaused(PLATFORM)) {
            return false;
        }
        pauseGate.resume(PLATFORM);
        Consumer<JobProgressMessage> cb = progressCallbackRef;
        if (cb != null) {
            cb.accept(JobProgressMessage.success(PLATFORM, "投递已恢复，从断点继续"));
        }
        return true;
    }

    @Override
    public void stopDelivery() {
        if (isRunning) {
            log.info("收到停止智联招聘投递任务的请求");
            // 停止要能打断暂停：先解除暂停，否则 worker 卡在闸门里看不到 shouldStop
            pauseGate.resume(PLATFORM);
            // 单独记一笔：finally 里靠它区分"被停止"与"自然跑完"，不要和 shouldStop 复用一个变量
            // —— shouldStop 会在收尾时被重置，而这里要保留到落库那一刻
            stopRequested = true;
            shouldStop = true;
        }
    }

    /**
     * 是否处于"刚启动"的保护期（3 秒）。
     * <p>前端「开始/停止」是同一个按钮同位切换，双击开始时第二次点击会命中「停止」，
     * 表现为"刚投就停"。这里把启动后 3 秒内的停止请求判为误触。</p>
     */
    public boolean isWithinStartupGuard() {
        return isRunning && runStartedAt > 0 && System.currentTimeMillis() - runStartedAt < 3000;
    }

    @Override
    public Map<String, Object> getStatus() {
        Map<String, Object> status = new HashMap<>();
        status.put("platform", PLATFORM);
        status.put("isRunning", isRunning);
        status.put("isLoggedIn", playwrightManager.isLoggedIn(PLATFORM));
        // 断点续跑：暂停中仍算"运行中"，前端据此把按钮切成「继续投递」
        status.put("paused", pauseGate.isPaused(PLATFORM));
        status.put("pausedForMillis", pauseGate.pausedForMillis(PLATFORM));
        // 上次任务的落库快照：进程重启后前端仍能显示"上次跑到哪、怎么结束的"
        TaskStateStore.RunState last = taskStateStore.lastRun(PLATFORM);
        if (last != null) {
            status.put("lastRunState", last.state);
            status.put("lastRunStartedAt", last.startedAt);
            status.put("lastRunFinishedAt", last.finishedAt);
            status.put("lastRunReason", last.reason);
        }
        status.put("interrupted", taskStateStore.consumeInterruptedFlag(PLATFORM));
        // 自动续跑相关：前端可以据此显示"第 N 轮 / 还有 X 秒开始下一轮"，
        // 也解释了为什么任务跑完一轮后按钮仍然是「停止投递」
        status.put("autoContinue", autoContinue);
        status.put("autoContinueRound", autoContinueRound);
        status.put("autoContinueCountdown", autoContinueCountdown);
        status.put("autoContinueMaxRounds", AUTO_CONTINUE_MAX_ROUNDS);
        return status;
    }

    /** 开/关自动续跑；关闭后当前这一轮跑完就收尾 */
    public void setAutoContinue(boolean enabled) {
        this.autoContinue = enabled;
        log.info("智联自动续跑已{}", enabled ? "开启" : "关闭");
    }

    public boolean isAutoContinue() {
        return autoContinue;
    }

    @Override
    public String getPlatformName() {
        return PLATFORM;
    }

    @Override
    public boolean isRunning() {
        return isRunning;
    }

    /**
     * 检查是否应该停止
     */
    public boolean shouldStop() {
        return shouldStop;
    }

    
}
