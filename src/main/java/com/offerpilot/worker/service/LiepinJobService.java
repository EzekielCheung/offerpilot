package com.offerpilot.worker.service;

import com.offerpilot.application.service.ConfigService;
import com.offerpilot.worker.dto.JobProgressMessage;
import com.offerpilot.worker.liepin.Liepin;
import com.offerpilot.worker.liepin.LiepinConfig;
import com.offerpilot.worker.manager.PlaywrightManager;
import com.microsoft.playwright.Page;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * 猎聘任务服务
 * 负责猎聘平台的自动投递任务管理
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LiepinJobService implements JobPlatformService {

    private static final String PLATFORM = "liepin";

    private final PlaywrightManager playwrightManager;
    private final ConfigService configService;
    private final ObjectProvider<Liepin> liepinProvider;
    private final StartCooldown startCooldown;
    private final TaskStateStore taskStateStore;
    /** 断点续跑：暂停闸门 */
    private final DeliveryPauseGate pauseGate;
    /** 读取"已投递"岗位，作为跨轮去重集合的初始值 */
    private final com.offerpilot.application.service.LiepinService liepinService;

    /** 本次任务的进度回调引用，供 pause/resume 时主动推一条状态消息给前端 */
    private volatile Consumer<JobProgressMessage> progressCallbackRef;

    // 运行状态标志
    private volatile boolean isRunning = false;

    /**
     * 启动互斥门：覆盖"从检查浏览器到任务真正结束"的整个生命周期。
     * <p><b>2026-11-26 修正。</b>原来只用 {@code isRunning} 做 check-then-act：
     * 用户连点 3 次开始，3 个线程都先看到 {@code isRunning == false}，再各自置 true，
     * 于是同一个浏览器被 3 个线程同时操作 —— 互相打断 navigate，浏览器直接崩，任务秒退。
     * 这个原子门保证同一平台同时只跑一轮任务。</p>
     */
    private final java.util.concurrent.atomic.AtomicBoolean startGuard =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    // 停止请求标志
    private volatile boolean shouldStop = false;

    /**
     * 本轮是否被用户主动点了「停止投递」。
     * <p>用来区分两种结局：自然跑完 → {@code finished}，手动停止 → {@code stopped}。
     * 不区分的话前端只知道 isRunning=false，两种结局长得一模一样。</p>
     */
    private volatile boolean stopRequested = false;

    // 本次任务启动时刻：用于挡住"刚点开始就点停止"的误触
    private volatile long runStartedAt = 0L;

    /**
     * 自动续跑的开关与节奏（2026-11-28 新增，按用户要求）。
     *
     * <p><b>用户诉求原话：</b>「变成开始投递后会触发点击然后接着投递」。
     * 实现上<b>不是</b>让前端去轮询点击（那要处理按钮误触、启动 3 秒保护期、冷却期等各种边界），
     * 而是让本服务在整个续跑期间<b>保持 isRunning = true</b>。这样前端一直看到「停止投递」，
     * 按钮压根不会翻回「开始投递」—— 问题从源头消失，也不需要任何模拟点击。</p>
     *
     * <p><b>为什么要循环而不是"跑完就重启"：</b>单轮只跑
     * {@code MAX_COMBOS_PER_ROUND} 个组合（20 个组合里的 10 个），剩下的在下一轮。
     * 只有循环起来，游标才能把 4 个城市 × 5 个关键词全部覆盖一遍。</p>
     *
     * <p><b>2026-11-28 18:59 用户明确要求「去掉 0 投递刹车，无限续跑」：</b>
     * 原来有「连续 2 轮 0 投递就停」的保护，结果猎聘每轮都是 0 投递，
     * 第 2 轮就跑出 {@code 已连续 2 轮 0 投递，停止自动续跑}，用户看到的就是"根本没续上"。</p>
     *
     * <p><b>2026-11-29 那道理又回来了，但语义不同：</b>轮次上限取消后，如果池子投空，
     * 不设闸就变成「永远运行中、一个都不投」。所以重新引入空转闸
     * {@link #MAX_IDLE_ROUNDS}，阈值放宽到连续 3 轮（当时是 2 轮，太容易误停），
     * 并配一道 {@link #MAX_CONSECUTIVE_FAILS} 防「抛异常热重试」。</p>
     */
    private static final long AUTO_CONTINUE_REST_MS = 3 * 60 * 1000L;
    /**
     * 自动续跑<b>不设轮次上限</b>（2026-11-29 按用户要求）。
     *
     * <p>用户反映"投着投着会变成开始投递按钮"。日志证实不是按钮问题：三个平台都走到
     * {@code 已自动续跑 N 轮，达到轮次上限}，轮次到顶 {@code isRunning} 就落回 false。
     * 11-29 猎聘的实际表现是 6 轮 / 47 分钟 / 18 个聊天就收工。</p>
     *
     * <p><b>取消上限的配套是空转闸</b>（{@link #MAX_IDLE_ROUNDS}）：猎聘这个池子小的平台
     * 最容易投空 —— 11-29 第 4/5/6 轮连续 3 轮 0 投递（分别扫描 335/420/335 个岗位），
     * 按旧逻辑那是 20 分钟纯空转。没有这道闸，取消上限后会变成永远空转，
     * 界面一直显示"运行中"却一个都不投，比提前收尾更让人困惑。</p>
     */
    private static final int AUTO_CONTINUE_MAX_ROUNDS = Integer.MAX_VALUE;

    /** 连续多少轮 0 投递就收尾（取 3：单轮 0 是偶然，连续 3 轮才说明池子真没了） */
    private static final int MAX_IDLE_ROUNDS = 3;

    /**
     * 连续多少轮"整轮抛异常"就收尾（2026-11-29 新增）。
     * <p>失败分支原先写的是「不续跑 或 跑满轮次上限」→ 收尾，否则 continue
     * —— 上限改成 {@code Integer.MAX_VALUE} 后「跑满上限」永不成立，抛异常的轮次会变成
     * <b>跳过 3 分钟休整的热重试</b>，比空转更招风控。原来的 6 轮上限恰好在兜这个坑，
     * 取消上限就得单独补回来。取 3：连续 3 轮都失败基本是环境坏了，再试无意义。</p>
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
        // 原子抢占：并发进来的第二个请求会在这里被挡掉，不会两个线程同时跑同一平台
        if (!startGuard.compareAndSet(false, true)) {
            log.info("猎聘已有启动/投递流程在进行中，忽略这次重复启动请求");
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
        // 整个守护循环期间累计的投递数与扫描数（跨轮累加，收尾时给一个总数）
        int totalDelivered = 0;
        int totalScanned = 0;
        // 因"已判定过"直接跳过的岗位数：这部分压根没做筛选判定，
        // 单独累计才能在收尾时说清楚"扫描数为什么变小了"
        int totalAlreadyJudged = 0;

        /**
         * 本次任务的「已判定」岗位集合，跨轮共享。
         *
         * <p>放在这里而不是 Liepin 里：Liepin 是 prototype 作用域，每轮都是新实例，
         * 集合放在它身上每轮就清零了，跨轮去重完全失效。
         *
         * <p>初始值取库里"已投递"的岗位（跨进程有效）；运行过程中，
         * 每个判定过的岗位（投递/过滤/黑名单）都会补进来。
         * 任务结束即随局部变量释放，不会影响下一次运行。
         */
        java.util.Set<Long> judgedJobIds = new java.util.HashSet<>(liepinService.listDeliveredJobIds());
        log.info("猎聘去重集合初始化完成：{} 条已投递岗位", judgedJobIds.size());
        // 本次守护一共跑了几轮
        int roundsDone = 0;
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
        Liepin lastLiepin = null;
        try {
            // 浏览器可能已被手动关闭 / 崩溃，先确保可用，必要时重新拉起
            progressCallback.accept(JobProgressMessage.info(PLATFORM, "检查浏览器状态..."));
            playwrightManager.ensureReady("liepin");

            Page page = playwrightManager.getLiepinPage();
            if (page == null) {
                progressCallback.accept(JobProgressMessage.error(PLATFORM, "猎聘页面未初始化"));
                return;
            }

            if (!playwrightManager.isLoggedIn(PLATFORM)) {
                progressCallback.accept(JobProgressMessage.error(PLATFORM, "请先登录猎聘"));
                return;
            }

            // 启动冷却：同一平台短时间内反复启停会被站点判定为机器行为。
            // 现在不拒绝、只自动延后，用户点一次就开始，不会"点了没反应"。
            progressCallback.accept(JobProgressMessage.info(PLATFORM, "检查启停节奏..."));
            // isRunning 必须在等待冷却之前置 true：等待期间前端轮询的是 /status，
            // 报 false 会把「启动中」翻回「开始投递」，看起来像启动失败，
            // 用户连点会被 startGuard 拦成"重复启动"，连点停止也停不掉（isRunning=false）。
            shouldStop = false;
            // 每轮启动都要复位：否则上一轮点过停止，这一轮自然跑完也会被记成"被停止"。
            // 放在等待之前复位，等待期间用户点停止才能被保留下来（放到等待之后会把它抹掉）。
            stopRequested = false;
            isRunning = true;
            if (!startCooldown.acquireAndWait(PLATFORM, "猎聘", this::shouldStop,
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

            // 暂停后台登录监控，避免并发访问冲突
            playwrightManager.pauseLiepinMonitoring();

            // 加载配置（统一通过 ConfigService 从专表读取）
            LiepinConfig config = configService.getLiepinConfig();
            progressCallback.accept(JobProgressMessage.info(PLATFORM, "配置加载成功"));

            // 创建并执行 Bean
            Liepin.ProgressCallback cb = (message, current, total) -> {
                if (current != null && total != null) {
                    progressCallback.accept(JobProgressMessage.progress(PLATFORM, message, current, total));
                } else {
                    progressCallback.accept(JobProgressMessage.info(PLATFORM, message));
                }
            };

            // ===== 守护循环：一轮跑完接着下一轮，直到用户点停止或跑满上限 =====
            while (true) {
                roundsDone++;
                if (shouldStop()) {
                    stopRequested = true;
                    break;
                }

                // 第 2 轮起：浏览器可能在上轮中途崩过，也可能因为过验证换了页。
                // 这里必须重新拿一次页面引用 —— 上面那个 page 是循环外取的，
                // 如果上轮 adoptVerifiedPage 把业务页换成了新标签，局部变量还指着旧页（残留的验证页），
                // 第二轮又会踩回"验证页永远过不去"的老坑。
                if (roundsDone > 1) {
                    try {
                        playwrightManager.ensureReady("liepin");
                        page = playwrightManager.getLiepinPage();
                        if (page == null) {
                            progressCallback.accept(JobProgressMessage.error(PLATFORM, "猎聘页面未初始化"));
                            break;
                        }
                    } catch (Exception e) {
                        log.error("猎聘第 {} 轮开始前重建浏览器失败", roundsDone, e);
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
                final int scannedCount;
                // 本轮因"已投递"跳过的数量：不计入 scannedCount（没做判定），单独统计
                int alreadyJudgedCount = 0;
                try {
                    // 每轮都必须重新取 Bean：Liepin 是 prototype 作用域，
                    // 复用同一个实例会让 resultList/scannedCount 跨轮累加
                    Liepin liepin = liepinProvider.getObject();
                    // 镜像到循环外：下面 catch 里要靠它判断「这轮是不是被封了」
                    lastLiepin = liepin;
                    liepin.setPage(page);
                    // 注入跨轮共享的已判定集合：第 2..N 轮才能跳过前几轮判过的岗位
                    liepin.setJudgedJobIds(judgedJobIds);
                    liepin.setConfig(config);
                    liepin.setProgressCallback(cb);
                    // 断点续跑：暂停时原地阻塞在检查点，恢复后返回原始 shouldStop 接着走
                    java.util.function.BooleanSupplier rawStop = this::shouldStop;
                    liepin.setShouldStopCallback(() -> {
                        pauseGate.awaitIfPaused(PLATFORM, rawStop,
                                () -> playwrightManager.heartbeat(PLATFORM));
                        return shouldStop();
                    });

                    // 必须跑在 Playwright 专用线程上，否则会和后台登录监控并发操作同一条连接
                    deliveredCount = playwrightManager.callOnPlaywright("liepin", liepin::execute);
                    scannedCount = liepin.getScannedCount();
                    alreadyJudgedCount = liepin.getAlreadyJudgedSkips();
                    // execute() 内部把封禁异常消化掉之后是「正常返回」的，
                    // 所以这里必须再读一次标志，不能只靠 catch（2026-12-03）
                    if (liepin.isAccountBlocked()) {
                        blockedHit = true;
                        blockedDetail = liepin.getAccountBlockedUrl();
                        blockedUntil = liepin.getAccountBlockedUntil();
                    }
                } catch (Exception e) {
                    // 账号级封禁优先判：这类失败**不能**算普通失败、不能续跑。
                    // 旧逻辑会把它当「第 N 轮投递失败」重试 3 次，每次都是在撞同一堵墙。
                    if (lastLiepin != null && lastLiepin.isAccountBlocked()) {
                        blockedHit = true;
                        blockedDetail = lastLiepin.getAccountBlockedUrl();
                        blockedUntil = lastLiepin.getAccountBlockedUntil();
                        log.error("猎聘第 {} 轮命中账号级封禁（403），停止整个任务，不再续跑", roundsDone);
                        progressCallback.accept(JobProgressMessage.error(PLATFORM,
                                "猎聘账号被限制访问（403），本次任务立即停止，请勿重启重试"));
                        break;
                    }
                    log.error("猎聘第 {} 轮投递失败", roundsDone, e);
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
                totalScanned += (scannedCount > 0 ? scannedCount : 0);
                totalAlreadyJudged += alreadyJudgedCount;
                // 这一轮没抛异常 → 环境是好的，连续失败计数归零
                consecutiveFails = 0;

                // 账号级封禁：立刻收尾，不进入"是否续跑"的判断。
                // 放在"停止/空转"之前：撞了封禁就不该再看这些常规条件（2026-12-03）
                if (blockedHit) {
                    break;
                }
                // 每轮结束时都用"本轮"的口径推进度，但用"累计"的口径判是否继续
                String roundMsg = buildRoundMessage(deliveredCount, scannedCount);
                log.info("猎聘第 {} 轮结束：{}", roundsDone, roundMsg);
                progressCallback.accept(JobProgressMessage.info(PLATFORM,
                        String.format("第 %d 轮结束：%s", roundsDone, roundMsg)));

                // 用户点了停止 → 立刻收尾，不做任何等待
                if (shouldStop()) {
                    stopRequested = true;
                    break;
                }

                // 决定要不要续跑：开关关掉、连续空转、跑满轮次上限（现为 Integer.MAX_VALUE，实际不触发）。
                //
                // 2026-11-28 18:59 曾按用户要求删掉「连续 2 轮 0 投递就停」那道刹车：
                // 当时猎聘每轮都是 0 投递（薪资区间不相交），那道刹车让续跑形同虚设。
                // 2026-11-29 取消轮次上限后又把它加回来了，但阈值放宽到 MAX_IDLE_ROUNDS=3 ——
                // 没有上限还不上空转闸，池子投空后就变成"永远运行中、一个都不投"。
                idleRounds = deliveredCount <= 0 ? idleRounds + 1 : 0;

                boolean underRoundCap = autoContinueRound + 1 < AUTO_CONTINUE_MAX_ROUNDS;

                if (!autoContinue || !underRoundCap || idleRounds >= MAX_IDLE_ROUNDS) {
                    if (!autoContinue) {
                        progressCallback.accept(JobProgressMessage.info(PLATFORM, "已关闭自动续跑，本次任务收尾"));
                    } else if (idleRounds >= MAX_IDLE_ROUNDS) {
                        log.info("猎聘连续 {} 轮 0 投递，判定候选池已投空，主动收尾", idleRounds);
                        progressCallback.accept(JobProgressMessage.info(PLATFORM,
                                String.format("连续 %d 轮没有新岗位可投（累计扫描 %d 个），自动收尾",
                                        idleRounds, totalScanned)));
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

            // 收尾文案：区分"被停止"、"连续空转收尾"、"有产出"、"全程 0 产出"四种情况
            // 去重省下的量单独说明：否则用户看到"扫描数变小"会以为漏扫了
            String dedupNote = totalAlreadyJudged > 0
                    ? String.format("（另跳过%d个本轮已判定的岗位）", totalAlreadyJudged)
                    : "";
            if (blockedHit) {
                // 写封禁冷却：优先用拦截页上站点亲口给出的解封时刻，读不到才回落 8 小时。
                // 与 Boss 同一套口径 —— 三个平台写的是同一张 config 表，
                // 键是 BAN_COOLDOWN_<platform>，所以进程重启也拦得住（2026-12-03）。
                String reason = "猎聘账号级封禁（403）"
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
                        "猎聘账号被限制访问（403），已停止（本次共 %d 轮、发起%d个聊天）；"
                                + "已记 %s 封禁冷却，期间请勿重启重试",
                        roundsDone, totalDelivered, cooldownText);
            } else if (stopRequested) {
                deliveredSummary = String.format("任务已手动停止，共 %d 轮、发起%d个聊天%s",
                        roundsDone, totalDelivered, dedupNote);
            } else if (idleHit) {
                // 空转收尾不能说成"任务完成"：用户会以为投满了，实际是没岗位可投了
                deliveredSummary = String.format("连续 %d 轮无新岗位可投，已自动收尾（本次共 %d 轮、发起%d个聊天、扫描%d个%s）",
                        idleRounds, roundsDone, totalDelivered, totalScanned, dedupNote);
            } else if (totalDelivered == 0) {
                deliveredSummary = String.format("本次共 %d 轮、扫描%d个%s、发起0个聊天（岗位均不匹配筛选条件）",
                        roundsDone, totalScanned, dedupNote);
            } else {
                deliveredSummary = String.format("投递任务完成，共 %d 轮、发起%d个聊天、扫描%d个%s",
                        roundsDone, totalDelivered, totalScanned, dedupNote);
            }
            if (blockedHit) {
                // 封禁是失败态收尾，不能用 success：否则前端颜色和文案都会说"完成了"
                progressCallback.accept(JobProgressMessage.warning(PLATFORM, deliveredSummary));
            } else {
                progressCallback.accept(JobProgressMessage.success(PLATFORM, deliveredSummary));
            }

            // 投递收尾后整理黑名单：把 HR 已经明确拒绝的公司沉淀下来，
            // 下一轮就不再重复打扰同一家。全程吞异常——拉黑失败不能让一次成功的投递变成失败。
            // 封禁时不扫：它要导航到首页，账号正被拒绝时每多发一个请求都在加深标记。
            if (blockedHit) {
                log.info("猎聘账号处于封禁状态，跳过聊天记录扫描（不再发额外请求）");
            } else {
                try {
                    Liepin scanner = liepinProvider.getObject();
                    scanner.setPage(page);
                    scanner.setProgressCallback(cb);
                    scanner.setShouldStopCallback(() -> false);
                    int newBlack = playwrightManager.callOnPlaywright("liepin", scanner::syncBlacklistFromChats);
                    if (newBlack > 0) {
                        progressCallback.accept(JobProgressMessage.info(PLATFORM,
                                String.format("已自动加入黑名单：%d 家公司", newBlack)));
                    }
                } catch (Exception e) {
                    log.warn("猎聘黑名单同步失败（不影响投递结果）: {}", e.getMessage());
                }
            }
        } catch (Exception e) {
            // 兜底：封禁的异常如果在循环外被抛出（例如收尾阶段又触发一次导航），
            // 也要写冷却，否则用户下次启动会立刻再撞一次
            if (blockedHit || (lastLiepin != null && lastLiepin.isAccountBlocked())) {
                String detail = blockedDetail != null ? blockedDetail
                        : (lastLiepin == null ? "" : lastLiepin.getAccountBlockedUrl());
                startCooldown.markBanned(PLATFORM, StartCooldown.BAN_COOLDOWN_MILLIS,
                        "猎聘账号级封禁（403）"
                                + (detail == null || detail.isBlank() ? "" : "：" + detail));
            }
            log.error("猎聘投递任务执行失败", e);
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
                // 落库时区分"跑完了"和"被点停止"：前端靠这个显示第三态，
                // 不再让两种结局都渲染成同一个「开始投递」按钮
                taskStateStore.markFinished(PLATFORM,
                        stopRequested ? TaskStateStore.STATE_STOPPED : TaskStateStore.STATE_FINISHED,
                        deliveredSummary);
            }
            try {
                playwrightManager.resumeLiepinMonitoring();
            } catch (Exception ignored) {}
        }
    }

    /** 单轮收尾文案：别让"0 个"和"被停止"混在一起 */
    private String buildRoundMessage(int deliveredCount, int scannedCount) {
        if (deliveredCount == 0 && scannedCount > 0) {
            return String.format("本轮无新岗位，已扫描%d个、发起0个聊天", scannedCount);
        }
        return String.format("共发起%d个聊天", deliveredCount);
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
        if (!isRunning) {
            log.warn("猎聘任务未在运行，无需停止");
            return;
        }
        log.info("收到停止猎聘任务请求");
        // 停止要能打断暂停：先解除暂停，否则 worker 卡在闸门里看不到 shouldStop
        pauseGate.resume(PLATFORM);
        // 单独记一笔：finally 里靠它区分"被停止"与"自然跑完"，不要和 shouldStop 复用一个变量
        // —— shouldStop 会在收尾时被重置，而这里要保留到落库那一刻
        stopRequested = true;
        shouldStop = true;
    }

    /**
     * 是否处于"刚启动"的保护期（3 秒）。
     * <p>前端「开始/停止」是同一个按钮同位切换，双击开始时第二下会点在刚切换出来的「停止」上。</p>
     */
    public boolean isWithinStartupGuard() {
        return isRunning && runStartedAt > 0 && System.currentTimeMillis() - runStartedAt < 3000;
    }

    /**
     * 获取任务状态
     */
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
            // 第三态：明确告诉前端"这轮是自己跑完的，不是被停的"。
            // 只认 stopped 的反面，避免把 interrupted 也算成正常结束。
            status.put("lastRunFinishedNaturally", TaskStateStore.STATE_FINISHED.equals(last.state));
            status.put("lastRunStoppedByUser", TaskStateStore.STATE_STOPPED.equals(last.state));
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
        log.info("猎聘自动续跑已{}", enabled ? "开启" : "关闭");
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

    public boolean shouldStop() {
        return shouldStop;
    }

    
}
