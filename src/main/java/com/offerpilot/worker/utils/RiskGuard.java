package com.offerpilot.worker.utils;

import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.offerpilot.worker.panel.PanelDrainer;
import lombok.extern.slf4j.Slf4j;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * 三平台共用的投递风控组件。
 *
 * <p>解决的是同一组问题：</p>
 * <ul>
 *   <li><b>节奏</b>：固定秒数本身就是机器人特征，岗位间 / 翻页间一律用随机区间；</li>
 *   <li><b>限量</b>：单次运行投太多是触发风控最快的方式，达到上限主动收尾；</li>
 *   <li><b>识别验证页</b>：被弹到"安全验证 / 图形验证码"时必须停下来等人工，
 *       继续点只会把账号风险拉高；</li>
 *   <li><b>失败退避</b>：连续失败往往意味着已经被限流，硬点下去只会更糟。</li>
 * </ul>
 *
 * <p>参数是"平衡档"：岗位间 5–10 秒、翻页 4–8 秒、单次 40 个、连续 5 次失败退避 60 秒。
 * 要调松紧只改这里的常量，三个平台同时生效。</p>
 *
 * <p>注意：{@code pause*} 方法内部按 1 秒切片休眠，每片都检查停止指令，
 * 用户在界面上点停止时不用等一整段间隔结束。</p>
 */
@Slf4j
public class RiskGuard {

    // ===== 平衡档参数（改这里即可整体调松紧）=====
    /** 岗位之间的随机间隔下限 */
    public static final long JOB_WAIT_MIN_MS = 5_000L;
    /** 岗位之间的随机间隔上限 */
    public static final long JOB_WAIT_MAX_MS = 10_000L;
    /** 翻页 / 滚动加载之间的随机间隔下限 */
    public static final long PAGE_WAIT_MIN_MS = 4_000L;
    /** 翻页 / 滚动加载之间的随机间隔上限 */
    public static final long PAGE_WAIT_MAX_MS = 8_000L;

    /**
     * 换关键词（重新导航一次搜索页）之间的随机间隔下限。
     * <p>比翻页更长：真人换搜索词会回首页、改词、再搜，不会 3 秒一次连着重导航。
     * <b>为什么单独加这一档</b>：{@link #pauseBetweenPages} 挂在"翻下一页"上，
     * 每词只取 1 页时那段代码几乎执行不到 → 换关键词变成零间隔连发导航。
     * 猎聘侧的实测后果：13 分钟连翻 89 页、0 次点击、每页只停 2-9 秒，
     * 行为特征就是爬虫，直接被弹到安全验证页。</p>
     *
     * <p><b>2026-11-28 从 8-15 秒加长到 20-30 秒。</b>原因是猎聘在<b>热启动阶段</b>的请求密度太高：
     * 5 词 × 4 城 = 20 次重新导航，按 8-15 秒算最坏情况 2 分 40 秒内就发完 20 个搜索请求，
     * 其中每个请求还会各自带一轮列表加载 + 接口请求。实测 11-27 一天触发 4 次风控验证，
     * 11-28 重启后<b>仅 2 分钟</b>就又撞上，而且风险标记不会因重启而解除。
     * 拉长到 20-30 秒后，同样 20 次导航摊到 6.5-10 分钟，单分钟请求数从约 7.5 降到约 2.5，
     * 更接近真人翻看的节奏。代价是一轮完整跑完更慢，但比撞验证后停摆 20 分钟以上更划算。</p>
     */
    public static final long KEYWORD_WAIT_MIN_MS = 20_000L;
    /** 换关键词之间的随机间隔上限 */
    public static final long KEYWORD_WAIT_MAX_MS = 30_000L;

    /**
     * <b>一批</b>投递量：投满这一批就长休整，休整完自动清零继续下一批。
     * <p>注意语义变化：旧版这里叫"单次上限"，投满就结束任务 —— 表现是任务跑着跑着自己变回
     * 「开始投递」，用户还得手动点。现在它是"批大小"：投满一批只是歇一口气，
     * 任务本身不结束，休整后继续往下投。</p>
     *
     * <p><b>2026-11-28 从 40 降到 18。</b>依据是 Boss 当天的实测：投出 269 个、
     * 相邻两次成功间隔中位数 16 秒、10 分钟峰值 32 个，随后被 403 账号级拦截。
     * 也就是说 40 个一批 = 连续 40 次点击不喘气，这个密度本身就是风控特征。
     * 降到 18 之后，一批的时长落在 5-8 分钟，休整 12-20 分钟，
     * 折算约每小时 25-40 个 —— 比"一口气 40 个再歇 15 分钟"平缓得多。</p>
     */
    public static final int BATCH_SIZE = 18;
    /** 一批投满后的休整下限（让账号冷下来，再继续下一批） */
    public static final long BATCH_REST_MIN_MS = 12 * 60 * 1000L;
    /** 一批投满后的休整上限 */
    public static final long BATCH_REST_MAX_MS = 20 * 60 * 1000L;

    /** Boss 专属岗位间隔下限（strict 档默认值，可被 RISK_STRICT_JOB_WAIT_MIN_MS 覆盖） */
    public static final long STRICT_JOB_WAIT_MIN_MS = 20_000L;
    /** Boss 专属岗位间隔上限 */
    public static final long STRICT_JOB_WAIT_MAX_MS = 40_000L;
    /** Boss 专属批大小默认值 */
    public static final int STRICT_BATCH_SIZE = 8;
    /** Boss 专属扫描节流下限默认值 */
    public static final long STRICT_SCAN_WAIT_MIN_MS = 8_000L;
    /** Boss 专属扫描节流上限默认值 */
    public static final long STRICT_SCAN_WAIT_MAX_MS = 12_000L;

    /** 连续失败多少次触发退避 */
    public static final int FAIL_BACKOFF_THRESHOLD = 5;
    /** 触发退避后停顿多久 */
    public static final long FAIL_BACKOFF_MS = 60_000L;

    /**
     * 命中验证页后的<b>单个等待周期</b>。
     * <p>旧版把它当成"最长等待时间"，等满 5 分钟就判定失败并终止整轮 ——
     * 这正是"任务自己停下来"的主要来源。现在它只是"每等这么久重新尝试自动过一次、
     * 并给用户报一次进度"，只要用户不点停止、验证没过，就一直等下去。</p>
     */
    public static final long VERIFY_WAIT_CYCLE_MS = 60_000L;
    /** 等待验证期间重复提示的间隔 */
    private static final long VERIFY_NOTIFY_INTERVAL_MS = 20_000L;

    /**
     * 验证页文本特征。
     * <p>只收"正常岗位列表 / 详情页不可能出现"的词，避免把带"验证码登录"字样的
     * 正常页面误判成风控页（那会白白停 5 分钟）。</p>
     */
    private static final List<String> VERIFY_TEXTS = List.of(
            "账号行为异常", "安全验证", "人机验证", "滑动验证",
            "图形验证码", "访问验证", "操作过于频繁", "请完成下方验证");

    /**
     * 各平台"正常招聘页"的域名特征。
     * <p>用来确认"用户新开的那一页"是真的回到了正常招聘站，而不是另一个风控页或空白页。
     * 注意 {@code safe.liepin.com} 也含 {@code liepin.com}，所以判定顺序必须是
     * 先 {@link #isVerifyPage} 再比域名。</p>
     */
    private static final java.util.Map<String, String> NORMAL_HOST_MARKS = java.util.Map.of(
            "liepin", "liepin.com", "boss", "zhipin.com", "zhilian", "zhaopin.com");

    /**
     * 检测"用户在新标签页里完成验证"的最小等待时间。
     * <p>太早容易被无关弹窗（活动页、客服页）误判成"验证已过"，
     * 导致任务在一张风控页旁边继续跑，反而更容易被降权。</p>
     */
    private static final long NEW_TAB_DETECT_AFTER_MS = 3_000L;

    private final String platform;
    private final String platformName;

    /** 本次运行已发起的投递数 */
    private int delivered;
    /** 连续失败次数，成功一次清零 */
    private int consecutiveFailures;
    /**
     * 心跳回调：等待验证可能很久（远超卡死看门狗的 240 秒阈值），
     * 不打点的话"人工在过验证"会被误判成线程卡死，浏览器被强制重建。
     */
    private volatile Runnable heartbeat;
    /** 停止指令回调：批次休整期间据此中断，避免"点了停止还要等十几分钟" */
    private volatile BooleanSupplier stopChecker;

    /**
     * 岗位间隔下限（实例值，构造时按平台定档）。
     *
     * <p><b>2026-12-01 从"全局 5-10 秒"改成按平台分档。</b>
     * Boss 当天再次吃到 code=32 的账号级 403，翻封禁前的日志：
     * 13:02:58~13:03:19 这 21 秒里扫过 20+ 个岗位（约每秒 1 个），
     * 紧接着 13:03:13 / 13:03:17 连投 2 个，13:04:00 就被拦。
     *
     * <p>但猎聘和智联在同样节奏下一直没出事 —— 三家的风控强度根本不是一个量级。
     * 如果直接把这组常量调大，等于让两个没问题的平台陪着 Boss 一起降速，
     * 白白牺牲投递量。所以改成实例字段，只有 {@code platform=boss} 走保守档。
     */
    private final long jobWaitMinMs;
    /** 岗位间隔上限（实例值，见 {@link #jobWaitMinMs}） */
    private final long jobWaitMaxMs;
    /** 一批投递量（实例值）：Boss 走保守档，其余平台沿用 {@link #BATCH_SIZE} */
    private final int batchSize;
    /** 扫描节流：每扫多少个岗位喘一次（实例值，0 表示不节流） */
    private final long scanWaitMinMs;
    private final long scanWaitMaxMs;

    /** 实例值：岗位间 / 翻页 / 换词 / 休整 / 失败退避，均可在 config 表热更新 */
    private final long jobWaitMin;
    private final long jobWaitMax;
    private final long pageWaitMin;
    private final long pageWaitMax;
    private final long keywordWaitMin;
    private final long keywordWaitMax;
    private final long batchRestMin;
    private final long batchRestMax;
    private final int failBackoffThreshold;
    private final long failBackoffMs;

    /** 兼容旧签名：不传配置时全部用代码默认值 */
    public RiskGuard(String platform, String platformName) {
        this(platform, platformName, Map.of());
    }

    /**
     * 带配置快照的构造。worker 是 prototype，每轮 new 一次 RiskGuard 时传入
     * {@link RiskConfig#snapshot()}，于是参数改动在下一轮自动生效。
     */
    public RiskGuard(String platform, String platformName, Map<String, String> cfg) {
        this.platform = platform;
        this.platformName = platformName;

        this.jobWaitMin = RiskConfig.longFrom(cfg, RiskConfig.KEY_JOB_WAIT_MIN, JOB_WAIT_MIN_MS);
        this.jobWaitMax = RiskConfig.longFrom(cfg, RiskConfig.KEY_JOB_WAIT_MAX, JOB_WAIT_MAX_MS);
        this.pageWaitMin = RiskConfig.longFrom(cfg, RiskConfig.KEY_PAGE_WAIT_MIN, PAGE_WAIT_MIN_MS);
        this.pageWaitMax = RiskConfig.longFrom(cfg, RiskConfig.KEY_PAGE_WAIT_MAX, PAGE_WAIT_MAX_MS);
        this.keywordWaitMin = RiskConfig.longFrom(cfg, RiskConfig.KEY_KEYWORD_WAIT_MIN, KEYWORD_WAIT_MIN_MS);
        this.keywordWaitMax = RiskConfig.longFrom(cfg, RiskConfig.KEY_KEYWORD_WAIT_MAX, KEYWORD_WAIT_MAX_MS);
        this.batchRestMin = RiskConfig.longFrom(cfg, RiskConfig.KEY_BATCH_REST_MIN, BATCH_REST_MIN_MS);
        this.batchRestMax = RiskConfig.longFrom(cfg, RiskConfig.KEY_BATCH_REST_MAX, BATCH_REST_MAX_MS);
        this.failBackoffThreshold = RiskConfig.intFrom(cfg, RiskConfig.KEY_FAIL_THRESHOLD, FAIL_BACKOFF_THRESHOLD);
        this.failBackoffMs = RiskConfig.longFrom(cfg, RiskConfig.KEY_FAIL_BACKOFF_MS, FAIL_BACKOFF_MS);

        // Boss 是三个平台里唯一反复被封的：账号风险分一旦累积，
        // 稍微快一点就越线，所以单独降速降量。
        // 20-40 秒/岗位 = 一小时最多 180 个，实际远低于此；
        // 批大小 8 = 连投 8 个就长休一次，避免"连续点击不喘气"这个风控特征。
        boolean strict = "boss".equals(platform);
        this.jobWaitMinMs = strict
                ? RiskConfig.longFrom(cfg, RiskConfig.KEY_STRICT_JOB_MIN, STRICT_JOB_WAIT_MIN_MS)
                : this.jobWaitMin;
        this.jobWaitMaxMs = strict
                ? RiskConfig.longFrom(cfg, RiskConfig.KEY_STRICT_JOB_MAX, STRICT_JOB_WAIT_MAX_MS)
                : this.jobWaitMax;
        this.batchSize = strict
                ? RiskConfig.intFrom(cfg, RiskConfig.KEY_STRICT_BATCH_SIZE, STRICT_BATCH_SIZE)
                : RiskConfig.intFrom(cfg, RiskConfig.KEY_BATCH_SIZE, BATCH_SIZE);
        // 只有 Boss 需要"扫描节流"：它封禁前那 21 秒扫 20 个的节奏太像脚本。
        // 猎聘/智联的列表接口没这么敏感，加停顿只会拖慢它们。
        //
        // 2026-12-01 第二次封禁后从 3-5 秒加到 8-12 秒，并配合 Boss 侧
        // SCAN_THROTTLE_EVERY=1（每处理一个岗位就停）。原因是实测数据：
        // 14:04~14:59 这一小时扫了 772 个岗位、相邻间隔中位数 1.0 秒，
        // 原来的"每 10 个停 3-5 秒"在 20 个岗位的窗口里只触发 1 次，
        // 平均间隔只从 1.0 秒变成 1.15 秒 —— 等于没做。
        // 现在每个岗位 1 秒处理 + 约 10 秒停顿 ≈ 11 秒/岗位 ≈ 每小时 300 个，
        // 相比 772 个/小时降了约 60%，才勉强接近"人在翻列表"的密度。
        this.scanWaitMinMs = strict
                ? RiskConfig.longFrom(cfg, RiskConfig.KEY_SCAN_MIN, STRICT_SCAN_WAIT_MIN_MS) : 0L;
        this.scanWaitMaxMs = strict
                ? RiskConfig.longFrom(cfg, RiskConfig.KEY_SCAN_MAX, STRICT_SCAN_WAIT_MAX_MS) : 0L;
    }

    /** 设置心跳回调（各平台传入自己的 playwrightManager.heartbeat） */
    public void setHeartbeat(Runnable heartbeat) {
        this.heartbeat = heartbeat;
    }

    /** 设置停止指令回调：休整 / 等待验证期间都会响应它 */
    public void setStopChecker(BooleanSupplier stopChecker) {
        this.stopChecker = stopChecker;
    }

    private boolean isStopRequested() {
        BooleanSupplier sc = stopChecker;
        if (sc == null) {
            return false;
        }
        try {
            return sc.getAsBoolean();
        } catch (Exception ignored) {
            return false;
        }
    }

    private void beat() {
        Runnable hb = heartbeat;
        if (hb != null) {
            try {
                hb.run();
            } catch (Exception ignored) {
            }
        }
    }

    /** 每次运行开始时复位计数 */
    public void reset() {
        delivered = 0;
        consecutiveFailures = 0;
    }

    public int deliveredCount() {
        return delivered;
    }

    /**
     * 还能不能继续投。
     * <p>这里是唯一会返回 false 的地方，语义已经改成<b>批边界</b>而不是任务终点：
     * 投满 {@link #BATCH_SIZE} 个就长休整一次，然后计数清零、继续投。
     * 休整期间按秒切片打心跳、并响应停止指令，所以任务既不会自己结束，
     * 也不会卡死看门狗误判。</p>
     *
     * @return 始终返回 true（任务不因数量自行终止）；保留布尔返回值只为兼容调用方写法
     */
    public boolean canDeliver() {
        if (delivered >= batchSize) {
            long restMs = randomBetween(batchRestMin, batchRestMax);
            log.info("[{}] 已投递 {} 个，进入批次休整 {} 秒（不结束任务，休整后自动继续）",
                    platform, delivered, restMs / 1000);
            // 休整期间必须响应停止指令：否则用户点了停止，还要等十几分钟才真正停下
            sleepInterruptible(restMs, this::isStopRequested);
            if (isStopRequested()) {
                log.info("[{}] 批次休整期间收到停止指令，提前结束休整", platform);
                return true;
            }
            // 休整结束，开新的一批
            delivered = 0;
            consecutiveFailures = 0;
            log.info("[{}] 批次休整结束，继续投递下一批", platform);
        }
        return true;
    }

    /** 记录一次成功投递 */
    public void onDelivered() {
        delivered++;
        consecutiveFailures = 0;
    }

    /**
     * 记录一次投递失败。连续失败达到阈值时退避一段时间，
     * 让被限流的账号先冷下来，而不是继续硬点累积风险。
     */
    public void onFailure(BooleanSupplier shouldStop) {
        consecutiveFailures++;
        if (consecutiveFailures >= failBackoffThreshold) {
            log.warn("[{}] 连续 {} 次投递失败，判定可能已被限流，退避 {} 秒",
                    platform, consecutiveFailures, failBackoffMs / 1000);
            sleepInterruptible(failBackoffMs, shouldStop);
            consecutiveFailures = 0;
        }
    }

    /** 岗位之间的随机停顿 */
    public void pauseBetweenJobs(BooleanSupplier shouldStop) {
        sleepInterruptible(randomBetween(jobWaitMinMs, jobWaitMaxMs), shouldStop);
    }

    /**
     * 连续扫描（只看不投）若干岗位后的喘息停顿。
     *
     * <p><b>为什么需要这一档：</b>{@link #pauseBetweenJobs} 只在"通过全部过滤、真的要投"时
     * 才会调用。而被黑名单/方向/薪资挡掉的岗位是纯读卡片，毫秒级 ——
     * 封禁前的日志里 21 秒扫过 20+ 个岗位（约每秒 1 个），这个密度
     * 人做不出来，是典型脚本特征。光靠拉长投递间隔治不了这一段。</p>
     *
     * <p>非 Boss 平台 {@code scanWaitMinMs=0}，直接返回，行为与改动前一致。</p>
     */
    public void pauseBetweenScans(BooleanSupplier shouldStop) {
        if (scanWaitMaxMs <= 0) {
            return;
        }
        sleepInterruptible(randomBetween(scanWaitMinMs, scanWaitMaxMs), shouldStop);
    }

    /** 翻页 / 滚动加载之间的随机停顿 */
    public void pauseBetweenPages(BooleanSupplier shouldStop) {
        sleepInterruptible(randomBetween(pageWaitMin, pageWaitMax), shouldStop);
    }

    /**
     * 换关键词之间的随机停顿（每次重新导航搜索页前调用）。
     * <p>注意是"换个关键词就停"，不是"翻一页就停"—— 后者在每词只取 1 页时根本执行不到。</p>
     */
    public void pauseBetweenKeywords(BooleanSupplier shouldStop) {
        sleepInterruptible(randomBetween(keywordWaitMin, keywordWaitMax), shouldStop);
    }

    private static long randomBetween(long minMs, long maxMs) {
        return minMs + ThreadLocalRandom.current().nextLong(Math.max(1L, maxMs - minMs + 1));
    }

    /** 按 1 秒切片休眠，每片检查停止指令并打一次心跳 */
    private void sleepInterruptible(long millis, BooleanSupplier shouldStop) {
        long deadline = System.currentTimeMillis() + millis;
        while (System.currentTimeMillis() < deadline) {
            if (shouldStop != null && shouldStop.getAsBoolean()) {
                return;
            }
            beat();
            // 借这段等待把客户端内嵌画面的请求（截图/点击/拖拽）消化掉。
            // 投递任务占着平台线程，队列里的面板请求只有这里能执行；
            // 不这么做的话，用户在内嵌画面里点一下要等整个投递任务结束才生效。
            PanelDrainer.drain(platform);
            try {
                Thread.sleep(Math.min(1000L, Math.max(1L, deadline - System.currentTimeMillis())));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /**
     * 当前页面是不是风控/验证页。只做检测，不阻塞。
     * <p>先用 URL 快速判断，再看正文关键词；正文读取给了 1.5 秒上限，
     * 页面卡住时不会把整个投递流程拖住。</p>
     */
    public boolean isVerifyPage(Page page) {
        if (page == null) {
            return false;
        }
        try {
            String url = page.url();
            if (url != null && (url.contains("/captcha") || url.contains("verify")
                    || url.contains("safe.liepin.com") || url.contains("security-check"))) {
                return true;
            }
        } catch (Exception ignored) {
            return false;
        }
        try {
            String text = page.locator("body").innerText(
                    new Locator.InnerTextOptions().setTimeout(1500));
            if (text == null || text.isEmpty()) {
                return false;
            }
            for (String kw : VERIFY_TEXTS) {
                if (text.contains(kw)) {
                    return true;
                }
            }
        } catch (Exception ignored) {
            // 页面正在切换，读不到正文就当不是验证页
        }
        return false;
    }

    /**
     * 命中验证页后等待人工完成：<b>一直等</b>，直到验证通过或用户点停止。
     *
     * <p>旧实现等满 5 分钟就返回 false，调用方据此直接结束任务 ——
     * 这就是"任务跑了一会儿自己变回「开始投递」"的直接原因（Boss 在 15:22 / 15:46
     * 两次都是这条路径）。现在不设总超时：人不在电脑前，任务就一直挂在那等着，
     * 人回来了过了验证，任务自动接着往下投，不需要重新点开始。</p>
     *
     * <p>每 {@link #VERIFY_WAIT_CYCLE_MS} 一个周期，给调用方一次"再试一次自动过验证"的
     * 机会（{@code retryAction} 可为 null），并刷新界面倒计时。</p>
     *
     * <p><b>为什么返回 Page 而不是 boolean（2026-11-28）：</b>猎聘验证通过后会把正常页
     * <b>新开</b>在一个新标签里，原来那张 {@code safe.liepin.com} 的验证页标签<b>不会关</b>。
     * 只返回 {@code true} 的话，调用方手里的 {@code page} 仍然是那张残留验证页，
     * 下一步的导航/翻页全落在风控页上 —— 用户看到的就是"我明明过了验证，它还是不动"。
     * 所以这里把"该用哪张页"一并解析出来。</p>
     *
     * @param retryAction 每个周期尝试一次自动通过验证；返回 true 表示已通过，可立即进入
     * @return 验证通过时返回应当继续使用的页面（可能不是入参那张）；用户点停止返回 {@code null}
     */
    public Page waitForVerifyAndResolve(Page page, BooleanSupplier shouldStop, Consumer<String> notifier,
                                        BooleanSupplier retryAction) {
        log.warn("[{}] 检测到{}风控验证页，暂停投递等待人工完成（不会超时，任务不会自行结束）",
                platform, platformName);
        long totalWaitStart = System.currentTimeMillis();
        long lastNotify = 0L;
        long lastRetry = totalWaitStart;
        long nextTabCheckAt = totalWaitStart + NEW_TAB_DETECT_AFTER_MS;
        // 等待开始时已存在的标签页 URL 快照。
        // 为什么要它：猎聘验证通过后会**新开**一个 zhaopin 标签页，而原来那个
        // safe.liepin.com 的验证页标签仍然留着。代码手里的 page 指向的是残留的验证页，
        // 于是 isVerifyPage 永远 true，用户明明过了验证，日志还在刷"已等待 340 秒"。
        // 记住开始时有哪些 URL，循环里只认"新冒出来的正常页"，就不会把启动时
        // 本来就开着的首页标签误当成"验证已通过"。
        java.util.Set<String> urlsAtStart = snapshotPageUrls(page);
        // 标记"这个平台需要人处理"：客户端收到后会把该平台的画面窗口顶到前面。
        // 浏览器默认在屏幕外，用户看不到验证页，不弹出来就只能干等 340 秒。
        PanelDrainer.markAttention(platform, true);
        try {
            while (true) {
                if (shouldStop != null && shouldStop.getAsBoolean()) {
                    log.info("[{}] 等待验证期间收到停止指令，结束本次任务", platform);
                    return null;
                }
                if (!isVerifyPage(page)) {
                    log.info("[{}] 验证页已通过，继续投递", platform);
                    return page;
                }
                // 用户在新标签页完成验证：原验证页标签残留，但旁边多出了一个正常的招聘页面。
                // 需要节流：isVerifyPage 在候选页上要读一次正文（最多 1.5 秒），2 秒一轮地读会拖重。
                long now = System.currentTimeMillis();
                if (now >= nextTabCheckAt) {
                    nextTabCheckAt = now + 3_000L;
                    Page verifiedElsewhere = findNewNormalPage(page, urlsAtStart);
                    if (verifiedElsewhere != null) {
                        log.info("[{}] 检测到新打开的招聘页面（{}），判定验证已完成，改用该页继续投递",
                                platform, safeUrl(verifiedElsewhere));
                        return verifiedElsewhere;
                    }
                }

                // 每到一个周期，给一次自动化再试的机会
                if (retryAction != null && now - lastRetry >= VERIFY_WAIT_CYCLE_MS) {
                    lastRetry = now;
                    boolean passed = false;
                    try {
                        passed = retryAction.getAsBoolean();
                    } catch (Exception e) {
                        log.debug("[{}] 自动重试过验证异常（忽略）：{}", platform, e.getMessage());
                    }
                    if (passed || !isVerifyPage(page)) {
                        log.info("[{}] 自动重试已通过验证，继续投递", platform);
                        return page;
                    }
                }

                if (now - lastNotify >= VERIFY_NOTIFY_INTERVAL_MS) {
                    lastNotify = now;
                    long waitedSec = (now - totalWaitStart) / 1000;
                    if (notifier != null) {
                        notifier.accept("等待" + platformName + "安全验证（已等待 " + waitedSec
                                + " 秒，任务不会中断，请在浏览器里完成验证；点「停止投递」才会结束）");
                    }
                }
                // 这一句里除了休眠，还会顺带把客户端内嵌画面的请求执行掉
                sleepInterruptible(2000L, shouldStop);
            }
        } finally {
            PanelDrainer.markAttention(platform, false);
        }
    }

    /**
     * 布尔版本：只关心"能不能继续"，不关心该用哪张页。
     * <p>适用于验证在同一个标签里完成的平台（智联 / Boss）。行情是如果发现用户
     * 在新标签里过了验证，也会返回 true，但调用方接着会在原页上导航 —— 能跑，
     * 只是不如下面 {@link #waitForVerifyAndResolve} 干净。</p>
     */
    public boolean waitForVerify(Page page, BooleanSupplier shouldStop, Consumer<String> notifier,
                                 BooleanSupplier retryAction) {
        return waitForVerifyAndResolve(page, shouldStop, notifier, retryAction) != null;
    }

    /** 兼容旧签名：不提供自动重试 */
    public boolean waitForVerify(Page page, BooleanSupplier shouldStop, Consumer<String> notifier) {
        return waitForVerifyAndResolve(page, shouldStop, notifier, null) != null;
    }

    // ------------------------------------------------------------------
    // "验证在新标签里过了"的检测
    // ------------------------------------------------------------------

    /** 快照当前浏览器里所有未关闭标签的 URL；任何异常都只返回空集合，不影响等待循环 */
    private java.util.Set<String> snapshotPageUrls(Page page) {
        java.util.Set<String> urls = new java.util.HashSet<>();
        try {
            for (Page p : page.context().pages()) {
                try {
                    if (p.isClosed()) {
                        continue;
                    }
                    String u = p.url();
                    if (u != null) {
                        urls.add(u);
                    }
                } catch (Exception ignored) {
                }
            }
        } catch (Exception e) {
            log.debug("[{}] 快照标签页 URL 失败（忽略）：{}", platform, e.getMessage());
        }
        return urls;
    }

    /**
     * 在同一浏览器里找"新冒出来的、属于本平台、且不是验证页"的标签。
     *
     * <p>三个排除条件，缺一个都会误判：</p>
     * <ul>
     *   <li>已在快照里 → 是等待开始前就开着的，不能当成验证结果；</li>
     *   <li>URL 不含本平台域名 → 是别的弹窗或第三方页（客服、活动页）；</li>
     *   <li>仍是验证页 → 只是又弹了一张风控页，没真的过。</li>
     * </ul>
     */
    private Page findNewNormalPage(Page page, java.util.Set<String> urlsAtStart) {
        String hostMark = NORMAL_HOST_MARKS.get(platform);
        if (hostMark == null) {
            return null;
        }
        try {
            for (Page p : page.context().pages()) {
                try {
                    if (p.isClosed()) {
                        continue;
                    }
                    String u = p.url();
                    if (u == null || u.isBlank()) {
                        continue;
                    }
                    if (urlsAtStart.contains(u)) {
                        continue;
                    }
                    // 域名先过一遍（便宜），再读正文（贵）
                    if (!u.contains(hostMark)) {
                        continue;
                    }
                    // safe.liepin.com 也含 liepin.com，所以这里必须再判一次验证页
                    if (isVerifyPage(p)) {
                        continue;
                    }
                    return p;
                } catch (Exception ignored) {
                }
            }
        } catch (Exception e) {
            log.debug("[{}] 扫描新标签页失败（忽略）：{}", platform, e.getMessage());
        }
        return null;
    }

    /** 读 URL，失败返回 "?"；仅用于日志，绝不让它抛出去 */
    private String safeUrl(Page page) {
        try {
            String u = page == null ? null : page.url();
            return u == null ? "?" : u;
        } catch (Exception e) {
            return "?";
        }
    }
}
