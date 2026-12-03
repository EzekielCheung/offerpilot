package com.offerpilot.worker.service;

import com.offerpilot.application.service.ConfigService;
import com.offerpilot.worker.boss.Boss;
import com.offerpilot.worker.boss.BossConfig;
import com.offerpilot.worker.dto.JobProgressMessage;
import com.offerpilot.worker.manager.PlaywrightManager;
import com.microsoft.playwright.Page;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Boss直聘任务服务
 * 管理Boss平台的投递任务执行和状态
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BossJobService implements JobPlatformService {
    private static final String PLATFORM = "boss";

    private final PlaywrightManager playwrightManager;
    private final ConfigService configService;
    private final ObjectProvider<Boss> bossProvider;
    private final StartCooldown startCooldown;
    private final TaskStateStore taskStateStore;
    /** 断点续跑：暂停闸门 */
    private final DeliveryPauseGate pauseGate;
    /** 读取"已沟通"岗位的 encryptId，作为跨轮去重集合的初始值 */
    private final com.offerpilot.application.service.BossService bossService;

    /**
     * 本次任务的进度回调引用，供 pause/resume 时主动推一条状态消息给前端。
     * <p>executeDelivery 抢到启动门后赋值；controller 传进来的回调本身已接了
     * SSE + LiveActivityStore，所以这里 accept 一条消息，仪表盘"当前状态"会同步更新。</p>
     */
    private volatile java.util.function.Consumer<JobProgressMessage> progressCallbackRef;

    // 任务运行状态
    private volatile boolean isRunning = false;
    // 停止标志
    private volatile boolean shouldStop = false;
    // 本次任务的开始时间（毫秒），用于判断任务是不是卡死了
    private volatile long runningSince = 0L;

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
     * <p>用来区分两种结局：自然跑完 → {@code finished}，手动停止 → {@code stopped}。</p>
     */
    private volatile boolean stopRequested = false;

    /**
     * 自动续跑（2026-11-28 19:00 按用户要求新增，与猎聘同一套结构）。
     *
     * <p><b>实现思路：</b>不做前端轮询模拟点击，而是让本服务在整个续跑期间<b>保持 isRunning = true</b>
     * —— 前端一直看到「停止投递」，按钮压根不会翻回「开始投递」。</p>
     *
     * <p><b>终止条件四个</b>：用户点停止、Boss 提示今日沟通已达上限
     * （{@code isDailyLimitReached}）、连续 {@code MAX_IDLE_ROUNDS} 轮 0 产出、
     * 连续 {@code MAX_CONSECUTIVE_FAILS} 轮整轮抛异常，
     * 以及 <b>2026-11-28 新增的账号级封禁（403）</b>——后者是硬停：写封禁冷却、立即收尾，
     * 绝不续跑下一轮（继续敲同一扇门只会加深站点标记）。
     * 轮次上限已于 2026-11-29 取消（{@code Integer.MAX_VALUE}），不再是一项终止条件。</p>
     *
     * <p><b>Boss 特有的坑：</b>本类的 {@code stopDelivery} 带一个看门狗线程，
     * 15 秒内没自行退出就强制把 {@code isRunning} 置 false。续跑期间那个看门狗
     * <b>绝对不能</b>在轮间休整时误触发 —— 否则用户没点停止，按钮也翻回了「开始投递」。
     * 所以看门狗只在 {@code stopRequested} 为真时才允许强制复位。</p>
     */
    private static final long AUTO_CONTINUE_REST_MS = 3 * 60 * 1000L;

    /**
     * 自动续跑<b>不设轮次上限</b>（2026-11-29 按用户要求）。
     *
     * <p><b>为什么改：</b>用户的原话是"三个平台投着投着会变成开始投递按钮"。
     * 实测日志证实这不是按钮状态误判 —— 三个平台都走到同一句
     * {@code 已自动续跑 N 轮，达到轮次上限，收尾交回手动判断}，
     * 轮次一到上限 {@code isRunning} 就落回 false，按钮自然翻回「开始投递」。
     * 11-29 三个平台的实际上限是 Boss 2 轮 / 猎聘 6 轮 / 智联 6 轮。</p>
     *
     * <p><b>改成无限之后，靠什么兜住风险？</b>不能再靠轮次数，改用两条更贴近现实的闸：
     * <ul>
     *   <li>{@link #MAX_IDLE_ROUNDS}：连续若干轮 0 产出就收尾。<b>这是必要的配套</b>——
     *       没有它，池子枯竭时会永远空转（11-29 智联第 3~6 轮连续 4 轮 0 投递，
     *       按旧逻辑那是 55 分钟纯发请求不产出，无上限的话会一直持续下去）；</li>
     *   <li>Boss 还有单日 {@code DAILY_DELIVERY_QUOTA}=90 的查库闸，跨进程有效，
     *       一天最多投 90 个 —— 这条在取消轮次上限后变成了 Boss 的主要安全阀。</li>
     * </ul></p>
     */
    private static final int AUTO_CONTINUE_MAX_ROUNDS = Integer.MAX_VALUE;

    /**
     * 连续多少轮"0 投递"就主动收尾。
     *
     * <p>取 3 而不是 2：单轮 0 产出可能是偶然（换关键词后这一页恰好都被过滤、
     * 或刚好撞上一次验证耽误了时间），连续 3 轮才是"池子真的没了"的信号。
     * 原来是 2 轮，那是配 6 轮上限用的；现在上限取消了，闸门要更宽松一档，
     * 避免刚开始投就因为两轮运气不好而提前结束。</p>
     *
     * <p><b>注意历史：</b>2026-11-28 猎聘曾加过这道刹车然后删掉了，理由是"猎聘每轮都是 0 投递，
     * 刹车让续跑形同虚设"。现在情况不同：上限取消了，如果没有这道闸，
     * 池子枯竭就会无限空转，那比"提前收尾"更糟 —— 用户会看到任务永远在"运行中"，
     * 实际一个都不投，还得手动去停。所以闸必须有，但阈值放宽到 3。</p>
     */
    private static final int MAX_IDLE_ROUNDS = 3;

    /**
     * 连续多少轮"整轮抛异常"就收尾（2026-11-29 新增）。
     * <p><b>为什么必须有：</b>失败分支原先写的是「不续跑 或 跑满轮次上限」→ 收尾，否则 continue
     * —— 上限改成 {@code Integer.MAX_VALUE} 后「跑满上限」永不成立，于是一轮轮抛异常会变成
     * <b>不带轮间休整的热重试</b>（{@code continue} 直接跳回循环头，跳过那 3 分钟休整）。
     * 原来是 2/6 轮上限恰好兜住了这个坑，取消上限后必须单独补一道闸。</p>
     * <p>取 3：单轮失败是浏览器掉的偶发，连续 3 轮失败就基本是环境坏了（登录态失效 /
     * 页面改版 / 浏览器起不来），再重试只是徒劳发请求。</p>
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
            log.info("Boss已有启动/投递流程在进行中，忽略这次重复启动请求");
            progressCallback.accept(JobProgressMessage.warning(PLATFORM, "任务正在启动中，请勿重复点击"));
            return;
        }
        progressCallbackRef = progressCallback;
        // 新一轮开始：清掉上一轮可能残留的暂停态，避免"上次暂停没恢复 → 这次一启动就挂住"
        pauseGate.clear(PLATFORM);

        // 收尾原因：写进 taskStateStore，供"上次任务是怎么结束的"这条线索使用
        String deliveredSummary = "已结束";
        // 只有真的进入运行态才回写结束状态；被冷却/未登录拦下时不能覆盖上次的真实结果
        boolean stateMarked = false;
        // 整个守护循环期间累计的投递数（跨轮累加）
        int totalDelivered = 0;
        // 因"已沟通过"在打开详情页之前就跳过的岗位数（跨轮累加，用于收尾文案）
        int totalPreSkipped = 0;

        /**
         * 本次任务的「已沟通岗位」集合，跨轮共享。
         *
         * <p>放在 JobService 而不是 Boss 里：Boss 是 prototype 作用域，
         * 每轮都是新实例，集合放它身上每轮清零，跨轮去重完全失效。
         *
         * <p>初始值取库里"已投递 / 重复沟通"的 encryptId；运行过程中新沟通成功的岗位
         * 会补进来。任务结束随局部变量释放，不影响下一次运行。
         */
        java.util.Set<String> chattedEncryptIds =
                new java.util.HashSet<>(bossService.listChattedEncryptIds());
        log.info("Boss 已沟通岗位去重集合初始化完成：{} 条", chattedEncryptIds.size());
        // 本次守护一共跑了几轮
        int roundsDone = 0;
        // Boss 提示今日沟通已达上限时必须立刻收尾
        boolean limitHit = false;
        // 上限是我们自己的日额度（150）触发的，不是站点弹窗（决定收尾文案）
        boolean reachLocalQuota = false;
        // 连续 0 产出的轮数（2026-11-29 新增，取消轮次上限后的空转闸，见 MAX_IDLE_ROUNDS）
        int idleRounds = 0;
        // 本次收尾是不是"连续空转"导致的（决定收尾文案，别把空转说成"任务完成"）
        boolean idleHit = false;
        // 连续整轮抛异常的轮数（2026-11-29 新增，见 MAX_CONSECUTIVE_FAILS）
        int consecutiveFails = 0;
        // 2026-11-28 新增：本轮有没有命中账号级封禁（403）。
        // 它必须是"整轮硬停"而不是"跳过关键词继续"——所以标志位放在循环外，
        // 收尾时统一写封禁冷却，并把结局文案改成"账号被限制"而不是"任务完成"。
        boolean blockedHit = false;
        // 命中的 403 页面（去掉查询串），只用于日志和冷却原因
        String blockedDetail = null;
        // 站点在 403 页面上给出的解封时刻（epoch 毫秒），0 = 没读到，回落默认冷却
        long blockedUntil = 0L;
        /**
         * 最近一轮的 Boss 实例。Boss 是 prototype Bean，每轮都要重新取，
         * 所以不能在外面只留一个引用 —— 这里存的是"当前这一轮的实例"，
         * 供 catch 分支在异常路径上读 {@code isAccountBlocked()}。
         * <p>注意：{@code boss::execute} 的方法引用要求实例 effectively final，
         * 因此每轮仍是 try 内的局部变量，这里只做镜像。</p>
         */
        Boss lastBoss = null;
        try {
            // 封禁冷却检查放在最前面 —— 必须早于 ensureReady。
            // ensureReady 会把 Boss 的浏览器实例拉起来，那本身就是一串导航请求；
            // 账号正在被站点拒绝的状态下，连浏览器都不该被拉起。
            long banMs = startCooldown.banRemainingMs(PLATFORM);
            if (banMs > 0) {
                String reason = startCooldown.banReason(PLATFORM);
                String msg = String.format(
                        "Boss账号处于封禁冷却期，还需 %d 小时 %d 分钟（原因：%s）。期间不会发起任何投递，请勿反复点开始",
                        banMs / 3_600_000L, (banMs / 60_000L) % 60,
                        reason == null || reason.isBlank() ? "账号被限制访问" : reason);
                log.warn("[{}] 拒绝启动：{}", PLATFORM, msg);
                progressCallback.accept(JobProgressMessage.warning(PLATFORM, msg));
                deliveredSummary = msg;
                return;
            }

            // 浏览器可能已经被关掉（手动关窗口 / Chrome 崩溃），这时各字段仍非空，
            // 但每个操作都会抛 TargetClosedError。先确保浏览器可用，必要时重新拉起。
            progressCallback.accept(JobProgressMessage.info(PLATFORM, "检查浏览器状态..."));
            playwrightManager.ensureReady("boss");

            // 获取Boss页面实例
            Page page = playwrightManager.getBossPage();
            if (page == null) {
                progressCallback.accept(JobProgressMessage.error(PLATFORM, "Boss页面未初始化"));
                return;
            }

            // 检查是否已登录
            if (!playwrightManager.isLoggedIn(PLATFORM)) {
                progressCallback.accept(JobProgressMessage.error(PLATFORM, "请先登录Boss直聘"));
                return;
            }

            // 启动冷却：同一平台短时间内反复启停会被站点判定为机器行为。
            // 现在不拒绝、只自动延后：用户点一次就能开始，不会看到"点了没反应"。
            // （封禁冷却已在最前面拦过：那是"拒绝并说明剩余时间"，不走这条延后逻辑）
            progressCallback.accept(JobProgressMessage.info(PLATFORM, "检查启停节奏..."));
            // isRunning 必须在等待冷却之前置 true：等待期间前端轮询的是 /status，
            // 报 false 会把「启动中」翻回「开始投递」，看起来像启动失败，
            // 用户连点会被 startGuard 拦成"重复启动"，连点停止也停不掉（isRunning=false）。
            shouldStop = false;
            // 每轮启动都要复位：否则上一轮点过停止，这一轮自然跑完也会被记成"被停止"。
            // 放在等待之前复位，等待期间用户点停止才能被保留下来（放到等待之后会把它抹掉）。
            stopRequested = false;
            isRunning = true;
            if (!startCooldown.acquireAndWait(PLATFORM, "Boss直聘", this::shouldStop,
                    waitSec -> progressCallback.accept(JobProgressMessage.info(PLATFORM,
                            String.format("距上次启停太近，%d 秒后自动启动（等待期间可点停止取消）", waitSec))))) {
                progressCallback.accept(JobProgressMessage.info(PLATFORM, "已在等待期间取消启动"));
                return;
            }

            // 注意：isRunning 在**整个守护循环期间**保持 true，只在 finally 里落回 false。
            autoContinueRound = 0;
            runningSince = System.currentTimeMillis();
            // 落库：进程重启后能看出"上次是跑到一半被打断的"，而不是一律显示未运行
            // （放在冷却之后：等待期间被取消不能把状态写成 running）
            taskStateStore.markRunning(PLATFORM);
            stateMarked = true;

            // 暂停后台登录监控，避免与投递流程并发访问同一Page
            playwrightManager.pauseBossMonitoring();

            // 加载配置（统一从 boss_config 专表读取）
            BossConfig config = configService.getBossConfig();
            progressCallback.accept(JobProgressMessage.info(PLATFORM, "配置加载成功"));

            // 创建Boss实例并执行投递
            Boss.ProgressCallback bossCallback = (message, current, total) -> {
                if (current != null && total != null) {
                    progressCallback.accept(JobProgressMessage.progress(PLATFORM, message, current, total));
                } else {
                    progressCallback.accept(JobProgressMessage.info(PLATFORM, message));
                }
            };

            // ===== 守护循环：一轮跑完接着下一轮，直到点停止、撞上限、或跑满轮次上限 =====
            while (true) {
                roundsDone++;
                if (shouldStop()) {
                    stopRequested = true;
                    break;
                }

                // 第 2 轮起：浏览器可能在上轮中途崩过，必须重新拿一次页面引用
                if (roundsDone > 1) {
                    try {
                        playwrightManager.ensureReady("boss");
                        page = playwrightManager.getBossPage();
                        if (page == null) {
                            progressCallback.accept(JobProgressMessage.error(PLATFORM, "Boss页面未初始化"));
                            break;
                        }
                    } catch (Exception e) {
                        log.error("Boss第 {} 轮开始前重建浏览器失败", roundsDone, e);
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
                    // 每轮重新取 Bean：Boss 是 prototype 作用域，复用会让内部计数跨轮累加
                    Boss boss = bossProvider.getObject();
                    // 镜像到循环外，异常路径（403 硬停是抛异常）也要能读到它的状态
                    lastBoss = boss;
                    boss.setPage(page);
                    // 注入跨轮共享的已沟通集合：第 2..N 轮才能跳过前几轮沟通过的岗位
                    boss.setChattedEncryptIds(chattedEncryptIds);
                    boss.setConfig(config);
                    boss.setProgressCallback(bossCallback);
                    // 断点续跑：把停止回调包一层。worker 在所有检查点（岗位/关键词/
                    // RiskGuard 随机等待）都会调它；暂停时它原地阻塞等恢复，恢复后
                    // 返回原始 shouldStop（false）→ worker 从当前位置接着走，不重导航。
                    java.util.function.BooleanSupplier rawStop = this::shouldStop;
                    boss.setShouldStopCallback(() -> {
                        pauseGate.awaitIfPaused(PLATFORM, rawStop,
                                () -> playwrightManager.heartbeat(PLATFORM));
                        return shouldStop();
                    });
                    boss.prepare();

                    // 整个投递流程必须跑在 Playwright 专用线程上。
                    // 原来跑在 ForkJoinPool 上，会和 scheduling-1 的登录监控同时操作同一条
                    // Playwright 连接，导航被打断报 net::ERR_ABORTED，整个任务直接挂掉。
                    deliveredCount = playwrightManager.callOnPlaywright("boss", boss::execute);
                    reachedLimit = boss.isDailyLimitReached();
                    // 本轮因"已沟通过"在打开详情页前就跳过的岗位数，跨轮累计
                    totalPreSkipped += boss.getPreSkippedAlreadyChat();
                    // 区分"站点说满了"和"到我们设的日上限（150）了"，收尾文案不同
                    reachLocalQuota = boss.isLocalQuotaReached();
                    // 403 是硬停，但 execute() 内部也可能"正常返回"（比如在进入关键词循环
                    // 之前就撞上封禁页）—— 所以这里必须再读一次标志，不能只靠异常
                    if (boss.isAccountBlocked()) {
                        blockedHit = true;
                        blockedDetail = boss.getAccountBlockedUrl();
                        blockedUntil = boss.getAccountBlockedUntil();
                    }
                } catch (Exception e) {
                    log.error("Boss第 {} 轮投递失败", roundsDone, e);
                    // 账号级封禁走的是异常路径（abortOnAccountBlocked 抛 IllegalStateException），
                    // 必须先判它：这类失败**不能**续跑，也不能算"普通失败"重试一次
                    if (lastBoss != null && lastBoss.isAccountBlocked()) {
                        blockedHit = true;
                        blockedDetail = lastBoss.getAccountBlockedUrl();
                        blockedUntil = lastBoss.getAccountBlockedUntil();
                        log.error("Boss第 {} 轮命中账号级封禁（403），停止整个任务，不再续跑", roundsDone);
                        progressCallback.accept(JobProgressMessage.error(PLATFORM,
                                "Boss账号被限制访问（403），本次任务立即停止，请勿重启重试"));
                        break;
                    }
                    progressCallback.accept(JobProgressMessage.error(PLATFORM,
                            String.format("第 %d 轮投递失败: %s", roundsDone, e.getMessage())));
                    // 连续失败闸（2026-11-29）：上限取消后 roundsDone >= MAX 永不成立，
                    // 不加这道闸就会跳过轮间休整一路热重试。成功轮次在循环末尾会清零。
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
                // 放在 reachedLimit 之前，因为 403 的优先级更高：撞了封禁就不该再看什么上限。
                if (blockedHit) {
                    break;
                }

                String roundMsg = buildRoundMessage(deliveredCount, reachedLimit);
                log.info("Boss第 {} 轮结束：{}", roundsDone, roundMsg);
                progressCallback.accept(JobProgressMessage.info(PLATFORM,
                        String.format("第 %d 轮结束：%s", roundsDone, roundMsg)));

                // 今日沟通上限是唯一必须立刻停的例外
                if (reachedLimit) {
                    limitHit = true;
                    break;
                }

                if (shouldStop()) {
                    stopRequested = true;
                    break;
                }

                // 终止条件：开关关掉、连续空转、跑满轮次上限（现为 Integer.MAX_VALUE，实际不触发）。
                //
                // 空转闸（2026-11-29 新增，取消轮次上限的必备配套）：
                // 上限取消后，如果池子已经投空，续跑会变成"永远在运行中、一个都不投"，
                // 用户看到的是任务卡在那儿，实际只是在反复发搜索请求。连续 MAX_IDLE_ROUNDS 轮
                // 0 产出就主动收尾，让界面诚实地回到「开始投递」。
                // 单轮 0 是偶然（换词后这页恰好都被过滤），连续 3 轮才是"真的没岗位了"。
                idleRounds = deliveredCount <= 0 ? idleRounds + 1 : 0;

                boolean underRoundCap = autoContinueRound + 1 < AUTO_CONTINUE_MAX_ROUNDS;
                if (!autoContinue || !underRoundCap || idleRounds >= MAX_IDLE_ROUNDS) {
                    if (!autoContinue) {
                        progressCallback.accept(JobProgressMessage.info(PLATFORM, "已关闭自动续跑，本次任务收尾"));
                    } else if (idleRounds >= MAX_IDLE_ROUNDS) {
                        log.info("Boss连续 {} 轮 0 投递，判定候选池已投空，主动收尾", idleRounds);
                        progressCallback.accept(JobProgressMessage.info(PLATFORM,
                                String.format("连续 %d 轮没有新岗位可投（累计已发起 %d 个聊天），自动收尾",
                                        idleRounds, totalDelivered)));
                        idleHit = true;
                    } else {
                        progressCallback.accept(JobProgressMessage.info(PLATFORM,
                                String.format("已自动续跑 %d 轮，达到轮次上限，收尾交回手动判断",
                                        AUTO_CONTINUE_MAX_ROUNDS)));
                    }
                    break;
                }

                // 轮间休整：给账号冷下来
                autoContinueRound++;
                progressCallback.accept(JobProgressMessage.info(PLATFORM,
                        String.format("第 %d 轮已跑完，%d 分钟后自动开始第 %d 轮（点「停止投递」可随时取消）",
                                roundsDone, AUTO_CONTINUE_REST_MS / 60000, roundsDone + 1)));
                if (!sleepForAutoContinue(AUTO_CONTINUE_REST_MS)) {
                    stopRequested = true;
                    break;
                }
            }

            // 收尾文案：区分"账号被封"、"今日上限"、"被停止"、"有产出"四种情况
            // 提前跳过省下的详情页访问量单独说明：让用户知道时间花在哪、省在哪
            String dedupNote = totalPreSkipped > 0
                    ? String.format("（另跳过%d个已沟通岗位，未打开详情页）", totalPreSkipped)
                    : "";
            if (blockedHit) {
                // 写封禁冷却：优先用站点 403 页面上亲口给出的解封时刻，
                // 读不到才回落默认 8 小时。
                //
                // 2026-12-01 的教训：页面写着「将于 16:59 恢复正常」，程序却按固定 8 小时
                // 记成 22:59 —— 凭空多锁 6 小时，用户只能干等。站点给了准确时间就照它来。
                String reason = "Boss账号级封禁（403）" + (blockedDetail == null ? "" : "：" + blockedDetail);
                long now = System.currentTimeMillis();
                // 留 1 分钟缓冲：页面时间只精确到分钟，卡在整点前后容易被判定为"还没解封"
                long cooldownMs = (blockedUntil > now + 60_000L)
                        ? (blockedUntil - now)
                        : StartCooldown.BAN_COOLDOWN_MILLIS;
                startCooldown.markBanned(PLATFORM, cooldownMs, reason);
                long hours = cooldownMs / 3_600_000L;
                long mins = (cooldownMs / 60_000L) % 60;
                String cooldownText = hours > 0 ? String.format("%d 小时 %d 分", hours, mins)
                        : String.format("%d 分钟", mins);
                deliveredSummary = String.format(
                        "Boss账号被限制访问（403），已停止（本次共 %d 轮、发起%d个聊天）；"
                                + "已记 %s 封禁冷却，期间请勿重启重试",
                        roundsDone, totalDelivered, cooldownText);
            } else if (limitHit) {
                // 站点弹的"今日沟通已达上限"和我们自己的日上限（150）都要收尾，
                // 但原因不同必须分开说：站点满 = 今天真的投不了了；
                // 本地满 = 到设定为止，站点可能还有额度。
                deliveredSummary = reachLocalQuota
                        ? String.format("已达设定的日投递上限（本地口径 150 个），任务收尾（本次共发起%d个聊天）",
                                totalDelivered)
                        : String.format("Boss今日沟通次数已达上限，任务结束（本次共发起%d个聊天）",
                                totalDelivered);
            } else if (stopRequested) {
                deliveredSummary = String.format("任务已手动停止，共 %d 轮、发起%d个聊天%s",
                        roundsDone, totalDelivered, dedupNote);
            } else if (idleHit) {
                // 空转收尾不能说成"任务完成"：用户会以为投满了，实际是没岗位可投了
                deliveredSummary = String.format("连续 %d 轮无新岗位可投，已自动收尾（本次共 %d 轮、发起%d个聊天%s）",
                        idleRounds, roundsDone, totalDelivered, dedupNote);
            } else {
                deliveredSummary = String.format("投递任务完成，共 %d 轮、共发起%d个聊天%s",
                        roundsDone, totalDelivered, dedupNote);
            }
            if (blockedHit) {
                // 403 不该用 success 提示：它是失败态收尾，用 warning 让前端颜色和文案都对齐
                progressCallback.accept(JobProgressMessage.warning(PLATFORM, deliveredSummary));
            } else {
                progressCallback.accept(JobProgressMessage.success(PLATFORM, deliveredSummary));
            }
        } catch (Exception e) {
            // 兜底：403 的异常如果在循环外被抛出（例如收尾阶段又触发一次导航），
            // 也要写封禁冷却，否则用户下次启动会立刻再撞一次
            if (blockedHit || (lastBoss != null && lastBoss.isAccountBlocked())) {
                String detail = blockedDetail != null ? blockedDetail
                        : (lastBoss == null ? "" : lastBoss.getAccountBlockedUrl());
                startCooldown.markBanned(PLATFORM, StartCooldown.BAN_COOLDOWN_MILLIS,
                        "Boss账号级封禁（403）" + (detail == null || detail.isBlank() ? "" : "：" + detail));
            }
            log.error("Boss投递任务执行失败", e);
            deliveredSummary = "投递失败: " + e.getMessage();
            progressCallback.accept(JobProgressMessage.error(PLATFORM, "投递失败: " + e.getMessage()));
        } finally {
            autoContinueCountdown = 0;
            isRunning = false;
            shouldStop = false;
            runningSince = 0L;
            // 任务收尾：无论正常结束/停止/异常，都清掉暂停态，别让"暂停"残留到下一轮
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
                playwrightManager.resumeBossMonitoring();
            } catch (Exception ignored) {}
        }
    }

    /** 单轮收尾文案 */
    private String buildRoundMessage(int deliveredCount, boolean reachedLimit) {
        if (reachedLimit) {
            return String.format("已发起%d个聊天后撞上今日上限", deliveredCount);
        }
        return String.format("发起%d个聊天", deliveredCount);
    }

    /**
     * 轮间休整：按秒切片睡，每秒更新倒计时并检查停止指令。
     *
     * @return true 表示睡满；false 表示等待期间用户点了停止
     */
    private boolean sleepForAutoContinue(long millis) {
        long deadline = System.currentTimeMillis() + millis;
        while (System.currentTimeMillis() < deadline) {
            // 暂停期间倒计时冻结：用户回消息可能几分钟，不该让休整悄悄走完、
            // 等他回来发现已经偷偷开了下一轮。暂停也持续打心跳，避免看门狗误判。
            pauseGate.awaitIfPaused(PLATFORM, this::shouldStop,
                    () -> playwrightManager.heartbeat(PLATFORM));
            if (shouldStop()) {
                autoContinueCountdown = 0;
                return false;
            }
            // 暂停期间 deadline 已经过去：恢复后不再多等，直接进入下一轮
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

    /**
     * 暂停投递（断点续跑）：任务保持"运行中"，只让 worker 停在最近的检查点等待。
     *
     * <p>与 {@link #stopDelivery()} 的区别：停止会收尾、释放启动门、下次从头重跑；
     * 暂停只是原地挂起，页面和进度都保留，恢复后从断点接着投。</p>
     *
     * @return true 表示暂停生效；false 表示当前没有运行中的任务
     */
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

    /** 恢复投递：worker 在下一个检查点自然继续，无需重新点"开始投递" */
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
            return;
        }
        log.info("收到停止Boss投递任务的请求");
        // 停止要能打断暂停：先解除暂停，否则 worker 卡在闸门里看不到 shouldStop
        pauseGate.resume(PLATFORM);
        // 单独记一笔：finally 里靠它区分"被停止"与"自然跑完"，
        // 看门狗也靠它判断"这是真的用户停止，不是轮间休整"
        stopRequested = true;
        shouldStop = true;

        // shouldStop 只在投递流程的检查点生效；如果任务卡在某个 Playwright 调用里，
        // 它永远看不到这个标志，isRunning 就会一直是 true，把"开始投递"永久堵死。
        // 这里给它一段时间自行退出，超时就强制把状态复位，至少让界面能重新发起任务。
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
            // 2026-11-28 新增保护：只有"用户真的点了停止"才允许强制复位。
            // 续跑期间轮间休整 3 分钟，isRunning 全程为 true —— 如果这里不加判断，
            // 那个看门狗会在休整期误把 isRunning 置 false，按钮就翻回「开始投递」了，
            // 正好是用户要修的那个毛病。
            if (isRunning && stopRequested) {
                log.warn("Boss投递任务在 {} 秒内未响应停止指令，强制复位运行状态（后台可能仍有残留操作）",
                        FORCE_RESET_GRACE_MS / 1000);
                isRunning = false;
                runningSince = 0L;
                try {
                    playwrightManager.resumeBossMonitoring();
                } catch (Exception ignored) {}
            }
        }, "boss-stop-watchdog").start();
    }

    /** 停止指令发出后，等待任务自行退出的宽限时间 */
    private static final long FORCE_RESET_GRACE_MS = 15_000L;

    /** 任务已经跑了多久（毫秒）；没在跑返回 0 */
    public long runningForMillis() {
        long since = runningSince;
        return since == 0L ? 0L : System.currentTimeMillis() - since;
    }

    /**
     * 手动解除本平台的封禁冷却。
     *
     * <p><b>为什么需要这个入口：</b>封禁记录是按<b>平台</b>记的（{@code BAN_COOLDOWN_boss}），
     * 不区分账号。用户换了一个新 Boss 账号重新登录（isLoggedIn 已经是 true），
     * 但冷却记录还挂着，按钮一直显示"账号封禁 7 小时后解封"，点了也没反应 ——
     * 实际挡他的不是登录，是那条属于旧账号的记录。</p>
     *
     * <p>必须走 {@link StartCooldown#clearBan} 而不是直接清库：冷却同时存在内存
     * {@code banUntil} 和 config 表里，只清库的话内存值还会继续生效到进程重启。</p>
     *
     * <p>调用前提由用户自己确认：他真的换了账号，或者确认站点已经解除限制。
     * 同一个账号在冷却期内反复请求只会加重风控，所以接口不做自动触发。</p>
     */
    public void clearBanCooldown() {
        startCooldown.clearBan(PLATFORM);
        log.info("[{}] 封禁冷却已被手动清除（用户确认已更换账号或站点限制已解除）", PLATFORM);
    }

    @Override
    public Map<String, Object> getStatus() {
        Map<String, Object> status = new HashMap<>();
        status.put("platform", PLATFORM);
        status.put("isRunning", isRunning);
        status.put("isLoggedIn", playwrightManager.isLoggedIn(PLATFORM));
        // 断点续跑：暂停中仍算"运行中"，前端据此把按钮切成「继续投递」
        boolean paused = pauseGate.isPaused(PLATFORM);
        status.put("paused", paused);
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
        // 封禁冷却：前端据此把「开始投递」置灰并显示解封倒计时，
        // 用户就不会反复点开始、反复撞 403
        long banMs = startCooldown.banRemainingMs(PLATFORM);
        status.put("banRemainingMs", banMs);
        status.put("banRemainingHours", banMs / 3_600_000L);
        status.put("banned", banMs > 0);
        if (banMs > 0) {
            status.put("banReason", startCooldown.banReason(PLATFORM));
        }
        return status;
    }

    /** 开/关自动续跑；关闭后当前这一轮跑完就收尾 */
    public void setAutoContinue(boolean enabled) {
        this.autoContinue = enabled;
        log.info("Boss自动续跑已{}", enabled ? "开启" : "关闭");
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
     * 供Boss.java调用
     */
    public boolean shouldStop() {
        return shouldStop;
    }

    
}
