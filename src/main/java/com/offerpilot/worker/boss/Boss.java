package com.offerpilot.worker.boss;

import com.offerpilot.application.service.BossService;
import com.offerpilot.application.service.BlacklistService;
import com.offerpilot.worker.service.RejectPhrases;
import com.offerpilot.worker.manager.PlaywrightManager;
import com.offerpilot.worker.utils.AccountBlockGuard;
import com.offerpilot.worker.utils.Job;
import com.offerpilot.worker.utils.JobRelevance;
import com.offerpilot.worker.utils.JobUtils;
import com.offerpilot.worker.utils.PlaywrightUtil;
import com.offerpilot.worker.utils.RiskGuard;
import com.microsoft.playwright.Frame;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.options.WaitForSelectorState;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONObject;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.offerpilot.worker.boss.Locators.*;


/**
 * @author OfferPilot
 * OfferPilot 职航 - 求职自动化控制台
 * Boss直聘自动投递
 */
@Slf4j
@Component
@Scope("prototype")
@RequiredArgsConstructor
public class Boss {
    /**
     * 读响应体的专用线程。
     * <p>Playwright 的 onResponse 回调在它的消息分发线程上执行，回调里调用 resp.text()
     * 会再次向驱动发请求并同步等回复 —— 分发线程此时往往正卡在发起操作那一行（navigate/click），
     * 形成自等自的死锁，业务表现就是"投递卡住不动"。回调只做本地判断，读 body 放这里串行做。</p>
     */
    private final java.util.concurrent.ExecutorService responseBodyExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread thread = new Thread(r, "boss-response-body");
                thread.setDaemon(true);
                return thread;
            });


    @Setter
    private Page page;
    @Setter
    private BossConfig config;
    private final BossService bossService;

    /** 组合轮转游标（落盘，重启不丢进度） */
    private final com.offerpilot.application.service.TaskCursorService cursorService;
    /** 心跳打点：让卡死看门狗能区分"页面慢"和"线程卡死" */
    private final PlaywrightManager playwrightManager;
    /** 统一风控：单次上限、失败退避（岗位间隔沿用下面的 wait_time 随机停顿） */
    private RiskGuard riskGuard = new RiskGuard("boss", "Boss直聘");
    /** 风控参数配置：每轮 prepare 时按最新 config 表重建 riskGuard，实现热更新 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.offerpilot.worker.utils.RiskConfig riskConfig;
    /** 本地判定配置（三平台共用一套；站点层已不再下发筛选参数） */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.offerpilot.application.service.LocalFilterService localFilterService;

    /** 单轮最多跑多少个搜索组合（2026-12-09，与猎聘/智联口径一致） */
    public static final int MAX_COMBOS_PER_ROUND = 8;

    /**
     * 组合轮转游标 key（2026-12-09 落盘）。
     * <p>原来用 static 字段：能跨轮次/跨实例，但<b>进程重启会归零</b>，
     * 导致每轮都从第 1 个组合开始、后面的永远跑不到。现在存 SQLite 的 task_cursor。</p>
     */
    private static final String COMBO_CURSOR_KEY = "boss.combo";
    /**
     * 安全验证没通过（超时/无人处理）时置位，让整轮任务停下来。
     * <p>以前是"跳过当前关键词继续下一个"，结果一路换关键词反复撞验证页，
     * 直接把账号送进了访问受限（2026-11-26 实测）。</p>
     */
    private volatile boolean riskControlAbort = false;
    /**
     * <b>账号被 403 拦截</b>时置位，让整轮立刻停下，且<b>不再换关键词重试</b>。
     *
     * <p>与 {@link #riskControlAbort}（滑块验证中断）的区别：滑块是"还没证明自己是人"，
     * 人过去了就能继续；403 是"站点已经决定不让这个账号访问"，没有可过的动作。
     * 11-28 实测的后果很直接：20:26 命中 403 之后，代码把它当成"列表没渲染出来"，
     * 于是跳过当前关键词、换下一个词、再导航一次 —— 5 分钟内又补了 5 轮请求，
     * 全打在封禁页上。这类响应必须一条都不再发。</p>
     */
    private volatile boolean accountBlocked = false;
    /** 账号被封禁时的页面 URL，用于日志和冷却原因 */
    private volatile String accountBlockedUrl = "";
    /**
     * 站点在 403 页面上亲口给出的解封时刻（epoch 毫秒），0 表示没解析到。
     *
     * <p><b>为什么需要它：</b>2026-12-01 的 403 页面明确写着
     * 「将于 2026-12-01 16:59 恢复正常」，而程序一直按固定 8 小时记冷却，
     * 于是记成 22:59 —— <b>凭空多锁了 6 小时</b>，用户只能干等。
     * 站点既然给了准确时间，就该照着它来。</p>
     */
    private volatile long accountBlockedUntil = 0L;

    public long getAccountBlockedUntil() {
        return accountBlockedUntil;
    }
    /**
     * 本轮已确认的投递数（含跨关键词累加），用于"单轮/单日投递数到阈值主动收尾"。
     * <p>不依赖站点弹窗：Boss 的"今日沟通已达上限"提示并不总会出现
     * （11-28 全天 269 次投递、0 次命中该提示），只靠页面文案判断等于没有刹车。</p>
     */
    private volatile int deliveredThisRun = 0;
    /**
     * 最近一小时内的记账时间戳（2026-12-06 P1-2 小时级节流）。
     * <p>日额度 150 已贴官方上限，但"几小时内连续投满"本身就是异常画像：
     * 真人不会从早到晚匀速刷。这里按滑动窗口限速，超了就停一轮。</p>
     */
    private final java.util.Deque<Long> deliveryTimestamps = new java.util.concurrent.ConcurrentLinkedDeque<>();
    /**
     * 站点「今天已与 M 位BOSS沟通，还剩 N 次沟通机会」的校准节流计数。
     * <p>12-04 的账实差距（手机 110+ / 库里 12）说明只靠本地计数不可信，
     * 需要定期用站点的权威数字对一次账（P1-1）。</p>
     */
    private int quotaProbeTick = 0;
    /**
     * 站点权威数字与库内计数偏差过大时置位（2026-12-06 P1-1）。
     * <p>记账修好后一般不会触发；一旦触发就说明仍有漏记路径，
     * 继续投只会让账越差越多、把日额度安全网继续废掉，所以直接停本轮。</p>
     */
    private volatile boolean quotaDriftDetected = false;

    /**
     * 站点提示"今日沟通/投递已达上限"时置位，让任务主动退出。
     * <p>这类配额上限当天不会恢复，继续跑只会全是无效请求、界面上还像卡死；
     * 这是<b>唯一</b>允许任务自行结束的场景（其余情况一律不中断）。</p>
     */
    private volatile boolean dailyLimitReached = false;
    /**
     * {@link #dailyLimitReached} 是被<b>我们自己的日上限</b>（{@link #DAILY_DELIVERY_QUOTA}）
     * 触发的，而不是站点弹的"今日已达上限"。
     * <p>两者都要收尾，但文案必须分开：站点提示 = 账号额度真的用完了，今天不能再投；
     * 我们的日上限 = 按用户设定到此为止，站点可能还有额度。
     * 混成一句话会让用户误判明天能不能投。</p>
     */
    private volatile boolean localQuotaReached = false;
    /**
     * 本轮已进行的"搜索页导航"次数（每次换关键词 / 换城市 +1）。
     * <p>用于跳过第一轮的间隔 —— 任务刚启动时还没有发生过任何请求，
     * 再等 8-15 秒只是让用户干等。之后的每次导航都要按
     * {@link RiskGuard#pauseBetweenKeywords} 随机停顿。</p>
     */
    private int navigationCount = 0;
    private Set<String> blackCompanies;
    private Set<String> blackRecruiters;
    private Set<String> blackJobs;
    // 记录 encryptId -> encryptUserId 的映射，用于后续更新投递状态
    private final ConcurrentMap<String, String> encryptIdToUserId = new ConcurrentHashMap<>();
    @Setter
    private ProgressCallback progressCallback;
    @Setter
    private Supplier<Boolean> shouldStopCallback;

    private final List<Job> resultList = new ArrayList<>();

    /**
     * 上一个岗位是否因为"已沟通过"被跳过。
     * <p>resumeSubmission 返回 boolean 无法区分原因，这里用一个标记把"已沟通"单独传出来，
     * 供岗位循环判断某个关键词是不是已经投完了。</p>
     */
    private volatile boolean lastSkipWasAlreadyChat = false;

    /**
     * 本次任务内「已沟通」岗位的 encryptId 集合，用于在打开详情页之前就跳过。
     *
     * <p><b>为什么需要（2026-12-01）：</b>原流程判断"沟通过没有"必须
     * 新开标签页 → 导航详情页 → 读按钮文本，单岗 3-8 秒。而 11-30 的日志里
     * 详情页处理了 1152 次、唯一岗位只有 383 个，重复率 66% ——
     * 大部分时间都在反复确认同一批老岗位。
     *
     * <p>改成先按 encryptId 查内存集合，命中就直接跳过，
     * 省掉开标签页、导航、读 DOM 三步。集合里既包含库里"已投递/重复沟通"的历史岗位
     * （由 JobService 在任务开始时注入），也包含本次运行中刚投成功的岗位。
     *
     * <p><b>开关约束</b>：{@code allowRepeatChat = true} 时不能用它跳过 ——
     * 用户就是想对已沟通的 HR 再发一条消息，跳过等于把这个功能关掉了。
     */
    private java.util.Set<String> chattedEncryptIds = null;

    /**
     * 注入跨轮共享的「已沟通」集合（由 BossJobService 持有，一轮跑完不清空）。
     */
    public void setChattedEncryptIds(java.util.Set<String> chattedEncryptIds) {
        this.chattedEncryptIds = chattedEncryptIds;
    }

    /** 本次任务因"已沟通过"在打开详情页之前就跳过的岗位数（省下的详情页访问次数） */
    private int preSkippedAlreadyChat = 0;

    /** 因提前跳过而省下的详情页访问次数，供服务层生成收尾文案 */
    public int getPreSkippedAlreadyChat() {
        return preSkippedAlreadyChat;
    }

    /**
     * 连续多少个岗位都是"已沟通过"就认定该关键词已投完、结束本关键词。
     * <p>实测：整页都是已投过的岗位时，程序会把每张卡片都重新点开确认一遍，
     * 40 秒/个、几百张卡片要空转几十分钟，界面上看就是"停住了"。
     * <p>阈值取 15（约 10 分钟）而不是更小：已沟通和未沟通的岗位在结果页里是混排的，
     * 阈值太小会误伤"前面一批已投过、后面还有新岗位"的关键词。
     */
    private static final int MAX_CONSECUTIVE_ALREADY_CHAT = 15;

    /**
     * `boss_data.delivery_status` 的两个取值。
     *
     * <p><b>为什么要分成两个（2026-11-30）：</b>日额度统计
     * {@code countDeliveredToday()} 只数 {@code delivery_status='已投递'} 的行。
     * 而"重复沟通"（对已经聊过的 HR 再发一次）实际上不消耗站点的新沟通名额，
     * 如果也写"已投递"，日额度就会被重复沟通整段吃空 ——
     * 11-30 实测当天 119 次沟通<b>全部</b>是重复沟通，150 的额度直接少了 119，
     * 真正的新岗位反而投不出去。</p>
     *
     * <p>所以重复沟通单独记 {@link #DELIVERY_STATUS_REPEAT}：日志、统计、日额度都不和
     * 首次沟通混在一起。用户配了 {@code allow_repeat_chat=1} 时才会走到这里。</p>
     */
    private static final String DELIVERY_STATUS_DELIVERED = "已投递";
    private static final String DELIVERY_STATUS_REPEAT = "重复沟通";
    /** 单个关键词内，过验证后重载岗位列表的最大次数（防"验证→重载→再验证"死循环） */
    private static final int MAX_VERIFY_RELOAD = 3;

    /**
     * 单个关键词最多加载多少个岗位（按"每页 20 个"折算，20 = 第 1 页）。
     * <p><b>2026-11-27 从"滚到底（约 300 个）"改为只取第 1 页。</b>Boss 的搜索结果页是
     * 无限滚动，原来会把整个列表滚完再开始投，实测一个关键词能滚出 286-289 个岗位。
     * 但相关性排序只有第 1 页是真正"对口"的，第 2 页往后开始混入"沾边不对口"的岗位 ——
     * 猎聘侧的日志已经证实这一点：第 2 轮翻出的 1252 个岗位被全部过滤、点击数为 0。
     * 改成只加载到 20 个（第 1 页）就停止滚动，直接进投递。</p>
     */
    /**
     * 每个关键词最多扫多少个岗位（第 1 页的量）。
     *
     * <p><b>2026-12-01 从 20 降到 8。</b>第二次封禁前的实测：一小时扫 772 个岗位、
     * 两轮加起来 0 投递 —— 也就是说绝大多数请求纯粹是风控暴露，没有任何收益。
     * 缩到 8 个/关键词后，单轮最多 8 × 6 关键词 × 5 城市 = 240 个，
     * 配合每个岗位约 11 秒的节奏，一轮约 45 分钟，一天跑几轮就够。</p>
     */
    private static final int MAX_JOBS_PER_KEYWORD = 8;

    /**
     * 扫描节流：连扫这么多个岗位就喘一口气（仅 Boss）。
     *
     * <p><b>为什么需要：</b>被黑名单/方向/薪资/H活跃度挡掉的岗位是纯读卡片，毫秒级完成，
     * 而 {@code pauseBetweenJobs} 只在"真的要投"时才触发，管不到这一段。
     * 2026-12-01 的封禁日志就是证据：13:02:58~13:03:19 这 21 秒扫过 20+ 个岗位，
     * 平均每秒一个，紧接着 403（code=32）。这个请求密度人做不出来，是典型脚本特征。</p>
     *
     * <p><b>2026-12-01 第二次封禁后从 10 改成 1。</b>取 10 时配合
     * {@code MAX_JOBS_PER_KEYWORD=20}，一个关键词只在 i=10 时停一次，
     * 平均间隔只从 1.0 秒变 1.15 秒。当天 14:04~14:59 的实测：
     * 一小时仍扫了 772 个岗位、69% 的相邻间隔小于 2 秒 —— 换账号后一小时就又被封。
     * 改成 1（每个岗位都停）+ RiskGuard 侧 8-12 秒停顿后，
     * 密度降到约 300 个/小时，才谈得上"不像脚本"。</p>
     */
    private static final int SCAN_THROTTLE_EVERY = 1;

    /**
     * HR 活跃度白名单：只有命中这里至少一档才算"联系得上"，其余一律过滤。
     * <p><b>2026-11-27 按用户要求改为白名单判定，只留「今日 / 一日内 / 三日内」。</b>
     * 原来是黑名单式粗判（{@code activeTimeDesc.contains("年")} 才算不活跃），
     * 只拦得住"半年前活跃""一年内活跃"，而「2周内活跃」「本月活跃」「2月内活跃」
     * 这些同样捞不到人的档位全被放行了 —— 过滤开关形同虚设。</p>
     * <p>平台的实际文案是「档位 + 活跃」的组合（今日活跃 / 刚刚活跃 / 3日内活跃 / 本周活跃），
     * 所以用子串匹配，同时覆盖阿拉伯数字与中文数字两种写法。</p>
     */
    /**
     * HR 活跃度允许的最大新鲜度等级：今日 / 一日内 / 三日内（2026-12-04 改为等级判定）。
     *
     * <p>原来是枚举具体文案的白名单，站点换写法就漏（"13分钟前在线""周一活跃"等）。
     * 现在统一用 {@link com.offerpilot.worker.utils.ActivityFreshness} 解析文案等级，
     * 这里只保留"允许到第几档"的阈值。</p>
     */
    private static final int ACTIVE_FRESH_MAX_LEVEL = com.offerpilot.worker.utils.ActivityFreshness.THREE_DAYS;

    /** Boss 首页，UI 搜索的入口 */
    private static final String BOSS_HOME_URL = "https://www.zhipin.com";
    /**
     * true=先回首页、在搜索框里做一次真实 UI 搜索再进列表页；false=直接拼 URL 跳转。
     * <p>
     * 默认关掉。实测 Boss 首页在受控标签页里会一直转圈加载不完，navigate 要 60 秒才返回，
     * 期间 evaluate / locator 全部无限期阻塞（这两个 API 没有默认超时）—— 启动慢、投递卡死、
     * 管理页面按钮没反应都出在这。而岗位列表页在同一个浏览器里是秒开的。
     * 想重新试 UI 搜索路径时再打开。
     */
    private static final boolean USE_UI_SEARCH = false;
    /** 等待页面加载状态的超时（毫秒），绝不能不设 —— 见 waitForPageSettled 的说明 */
    private static final double LOAD_STATE_TIMEOUT = 10_000;
    /** 图片选择完成后，等待聊天区出现本人图片消息的最长时间 */
    private static final int IMAGE_SEND_CONFIRM_TIMEOUT_SECONDS = 45;
    /**
     * 连续多少个岗位出现"页面级故障"（页面被关 / 浏览器崩溃 / 连接断开）才认定为整轮不可用。
     * 单个岗位偶发一次 TargetClosedError 很常见（Boss 会主动关掉弹窗页），
     * 不应该因此放弃整个关键词剩下的几百个岗位。
     */
    private static final int MAX_CONSECUTIVE_PAGE_FAILURES = 3;
    /**
     * 聊天输入框点击的超时（毫秒）。BossChatNavigator 已经用 500ms 校验过"可见且可编辑"，
     * 到这一步再等 30 秒毫无意义 —— 等不到就是页面没就绪，直接判本岗位失败、换下一个。
     */
    private static final double INPUT_CLICK_TIMEOUT_MS = 5_000;
    /** 发送按钮点击超时（毫秒）：按钮已由 count()>0 确认存在，等 30 秒没有意义 */
    private static final double SEND_CLICK_TIMEOUT_MS = 8_000;

    /**
     * <b>单轮投递量上限：30 个。达到就主动收尾，不再换关键词、不再放给下一轮。</b>
     *
     * <p>这是<b>我们自己的刹车</b>，不依赖站点弹窗。原因：Boss 的"今日沟通已达上限"
     * 提示并不总会触发 —— 11-28 全天投出 269 个、{@code 今日沟通/投递已达上限}
     * 命中 0 次，程序一路投到被 403 拦截才发现"该停了"。</p>
     *
     * <p>30 这个数字的来源：11-28 实测投出 269 个/天、10 分钟峰值 32 个，
     * 单轮 30 个配 12-20 分钟批次休整，节奏落在"一小时 30-60 个"，
     * 既不浪费账号当日额度，也不会把单次运行的密度打到风控特征线。</p>
     */
    private static final int RUN_DELIVERY_QUOTA = 30;

    /**
     * <b>单日投递量上限：150 个</b>（2026-11-29 按用户要求从 90 上调）。
     *
     * <p><b>口径：只统计"方向对口、真正投递成功"的数量。</b>
     * 查的是 {@code boss_data.delivery_status = '已投递'} 且 {@code updated_at} 落在今天
     * 且 {@code account_key} 属于当前账号 ——
     * 被过滤掉的（方向无关 / 薪资不相交 / 黑名单）根本不写这个状态，
     * 所以不会占用额度。11-29 实测：当天库里 110 条 Boss 记录、其中 88 条是"已投递"，
     * 差的 22 条正是被过滤掉的岗位。</p>
     *
     * <p>跨进程生效（查库统计），重启程序不会把计数清零。</p>
     *
     * <p><b>和站点额度的关系：</b>Boss 官方是"已沟通 120 位、还剩 30 次"这种口径
     * （11-29 截图实测），上限 150 与它同一量级，属于"用满真实额度但不越界"。
     * 注意官方那个数字含"已沟通"（点过立即沟通就算），比我们只算"投递成功"的口径更宽 ——
     * 所以到 150 时官方那侧通常也见底了，两边不会打架。</p>
     *
     * <p><b>2026-12-08 修正口径：这是"单个账号"的额度，不是整台机器的。</b>
     * 站点按账号计配额，所以统计也跟着 {@code boss_data.account_key} 走 ——
     * 换一个号就是一份新额度，新号不该继承旧号当天已投的数量
     * （见 {@code BossService#countDeliveredToday()}）。</p>
     *
     * <p>11-28 投了 269 个被 403 拦，说明那个量级远超账号承受力；
     * 150 是"留余量、但绝不重演 269"的量级。</p>
     */
    private static final int DAILY_DELIVERY_QUOTA = 150;

    /**
     * 进度回调接口
     */
    @FunctionalInterface
    public interface ProgressCallback {
        void accept(String message, Integer current, Integer total);
    }

    // 通过 Lombok @RequiredArgsConstructor 使用构造器注入 bossService 与 playwrightManager

    public void prepare() {
        // 每轮用 config 表最新值重建风控参数：下一轮自动热更新，
        // 正在跑的这一轮不中途变节奏（避开"投一半规则变了"的排查噩梦）
        if (riskConfig != null) {
            riskGuard = new RiskGuard("boss", "Boss直聘", riskConfig.snapshot());
        }
        // 风控等待（退避/过验证/批次休整）期间也要打心跳，否则会被卡死看门狗误判
        riskGuard.setHeartbeat(() -> {
            if (playwrightManager != null) {
                playwrightManager.heartbeat("boss");
            }
        });
        // 批次休整 / 等待验证期间响应停止指令
        riskGuard.setStopChecker(() -> shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get()));
        // 调整 boss_data 表结构：将 encrypt_id、encrypt_user_id 前置
        try { bossService.ensureBossDataColumnOrder(); } catch (Throwable ignore) {}
        // 2026-12-06：建索引（此前这张表一个索引都没有，见 ensureBossDataIndexes 说明）
        try { bossService.ensureBossDataIndexes(); } catch (Throwable ignore) {}
        // 从数据库加载黑名单
        this.blackCompanies = bossService.getBlackCompanies();
        this.blackRecruiters = bossService.getBlackRecruiters();
        this.blackJobs = bossService.getBlackJobs();

        log.info("黑名单加载完成: 公司({}) 招聘者({}) 职位({})",
                blackCompanies != null ? blackCompanies.size() : 0,
                blackRecruiters != null ? blackRecruiters.size() : 0,
                blackJobs != null ? blackJobs.size() : 0);
        // 不在页面初始化阶段入库，仅用于后续点击卡片时按需入库
    }

    /** 浏览器页面是否已不可用（窗口被关掉 / Chrome 崩溃） */
    private boolean isPageDead() {
        try {
            return page == null || page.isClosed();
        } catch (Exception e) {
            return true;
        }
    }

    /**
     * 页面失效时重建浏览器并刷新页面引用。
     * <p><b>2026-11-26 补：</b>原来 Boss 没有任何页面自愈能力 —— 浏览器一关，
     * 每个关键词都抛 TargetClosedError、全部被 catch 吞掉"跳过"，
     * 整轮在死页面上空转到结束，表现为"任务跑一会儿就 0 投递收尾"。
     * 现在按猎聘同样的策略重建（最多 2 次），成功就继续投。</p>
     *
     * @return true 表示页面已恢复可用
     */
    private boolean recoverPageIfDead() {
        if (playwrightManager == null) {
            return false;
        }
        for (int attempt = 1; attempt <= 2; attempt++) {
            if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
                return false;
            }
            try {
                log.info("Boss浏览器已关闭，正在重建（第{}/2次）", attempt);
                playwrightManager.ensureReady("boss");
                Page fresh = playwrightManager.getBossPage();
                if (fresh != null && !fresh.isClosed()) {
                    this.page = fresh;
                    // 新页面没有任何监听，重新注册一遍
                    prepare();
                    log.info("Boss浏览器重建完成，继续投递");
                    if (progressCallback != null) {
                        progressCallback.accept("Boss浏览器已恢复，继续投递", 0, 0);
                    }
                    return true;
                }
            } catch (Exception e) {
                log.warn("Boss浏览器第 {} 次重建失败：{}", attempt, e.getMessage());
            }
            PlaywrightUtil.sleep(attempt == 1 ? 5 : 15);
        }
        return false;
    }

    /** 本轮开始/每个关键词前确认页面还活着；死了就重建。
     *  @return true 表示页面可用（原本就好，或重建成功） */
    private boolean ensurePageAlive() {
        if (!isPageDead()) {
            return true;
        }
        return recoverPageIfDead();
    }

    /**
     * 执行投递
     */
    public int execute() {
        // 复位风控计数（批次计数 / 连续失败）
        riskGuard.reset();
        riskControlAbort = false;
        // 封禁状态与单轮计数都是"一次 execute 一个生命周期"，
        // 但 accountBlocked 只在本轮内有效即可 —— service 会在轮结束后读它还原因。
        accountBlocked = false;
        accountBlockedUrl = "";
        accountBlockedUntil = 0L;
        deliveredThisRun = 0;
        dailyLimitReached = false;
        localQuotaReached = false;
        navigationCount = 0;
        // 2026-12-14：搜索维度 = 关键词 × 城市 × 工作年限 × 学历 × 薪资。
        //
        // 职责拆分（用户定稿）：
        //   * 平台配置（boss_config）→ 只管【搜索】，决定站点 URL 带哪些筛选参数；
        //   * 本地判定配置（local_filter_config）→ 只管【投不投】，在 localFilterSkipReason 里判。
        // 所以维度取自 config.getExperience()/getDegree()/getSalary()。
        //
        // 活跃度不参与展开：Boss 搜索 URL 没有活跃度参数，展开只会重复请求同一批结果。
        // 「不限」(0) 选中时按不限处理，不再为其它档位额外展开（不限是超集）。
        java.util.List<String> salaryCombos = new java.util.ArrayList<>();
        if (config.getSalary() != null
                && !config.getSalary().contains(com.offerpilot.worker.utils.Constant.UNLIMITED_CODE)) {
            for (String s : config.getSalary()) {
                if (s != null && !s.trim().isEmpty() && !"不限".equals(s.trim())) {
                    salaryCombos.add(s.trim());
                }
            }
        }
        java.util.List<com.offerpilot.worker.utils.SearchCombos.Combo> allCombos =
                com.offerpilot.worker.utils.SearchCombos.expand(
                        config.getKeywords(), config.getCityCode(),
                        config.getExperience(),
                        config.getDegree(),
                        java.util.List.of(),
                        salaryCombos);
        int totalCombos = allCombos.size();
        if (totalCombos == 0) {
            progressCallback.accept("未配置关键词，执行结束", 0, 0);
            return resultList.size();
        }
        log.info("[Boss] 搜索组合展开：{} 个组合（薪资维度 {} 档）", totalCombos, Math.max(1, salaryCombos.size()));
        // 分批轮转：一轮只跑 MAX_COMBOS_PER_ROUND 个组合，游标在每处理完一个后推进
        int startIdx = cursorService.get(COMBO_CURSOR_KEY, 0) % totalCombos;
        int runCount = Math.min(MAX_COMBOS_PER_ROUND, totalCombos);
        if (runCount < totalCombos) {
            log.info("[Boss] 本轮按轮转取 {} 个组合（全量 {} 个，从第 {} 个开始），剩余下一轮继续",
                    runCount, totalCombos, startIdx + 1);
        }
        java.util.List<com.offerpilot.worker.utils.SearchCombos.Combo> roundCombos = new java.util.ArrayList<>();
        for (int i = 0; i < runCount; i++) {
            roundCombos.add(allCombos.get((startIdx + i) % totalCombos));
        }
        for (String cityCode : config.getCityCode()) {
            if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
                progressCallback.accept("用户取消投递", 0, 0);
                break;
            }
            // 今日配额已满：站点亲口说的，继续跑只是空转，主动退出
            if (dailyLimitReached) {
                progressCallback.accept("Boss今日沟通次数已达上限，任务结束（等配额恢复后再启动）", 0, 0);
                break;
            }
            // 账号级封禁：一个请求都不要再发，连下一个城市也不去
            if (accountBlocked) {
                progressCallback.accept("Boss账号已被限制访问（403），本次任务立即停止", 0, 0);
                break;
            }
            // 投满一批不再结束任务：canDeliver 内部会休整后继续（恒返回 true）
            riskGuard.canDeliver();
            // 取本轮切片里属于本城市的组合（保持 expand 的顺序）
            java.util.List<com.offerpilot.worker.utils.SearchCombos.Combo> cityCombos = new java.util.ArrayList<>();
            for (com.offerpilot.worker.utils.SearchCombos.Combo c : roundCombos) {
                if (java.util.Objects.equals(c.city, cityCode)) {
                    cityCombos.add(c);
                }
            }
            if (cityCombos.isEmpty()) {
                continue;
            }
            postJobByCity(cityCode, cityCombos, totalCombos);
            if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
                progressCallback.accept("用户取消投递", 0, 0);
                break;
            }
        }
        if (accountBlocked) {
            log.error("Boss账号已被限制访问（403），本次任务终止，共发起 {} 个沟通", resultList.size());
        } else if (dailyLimitReached) {
            log.info("Boss今日沟通次数已达上限，本次任务结束，共发起 {} 个沟通", resultList.size());
        }
        return resultList.size();
    }

    /**
     * 获取结果列表
     */
    public List<Job> getResultList() {
        return new ArrayList<>(resultList);
    }

    /** 本次任务是否因"今日沟通次数已达上限"而结束（供 service 生成准确的结果文案） */
    public boolean isDailyLimitReached() {
        return dailyLimitReached;
    }

    /**
     * 更新黑名单（从聊天记录中）
     */
    public Map<String, Set<String>> updateBlacklistFromChats() {
        page.navigate("https://www.zhipin.com/web/geek/chat");
        PlaywrightUtil.sleep(3);

        int newBlacklistCount = 0;
        boolean shouldBreak = false;
        while (!shouldBreak) {
            try {
                Locator bottomLocator = page.locator(FINISHED_TEXT);
                if (bottomLocator.count() > 0 && "没有更多了".equals(bottomLocator.textContent())) {
                    shouldBreak = true;
                }
            } catch (Exception ignore) {
            }

            Locator items = page.locator(CHAT_LIST_ITEM);
            int itemCount = items.count();

            for (int i = 0; i < itemCount; i++) {
                try {
                    Locator companyElements = page.locator(COMPANY_NAME_IN_CHAT);
                    Locator messageElements = page.locator(LAST_MESSAGE);

                    if (i >= companyElements.count() || i >= messageElements.count()) {
                        break;
                    }

                    String companyName = null;
                    String message = null;
                    int retryCount = 0;

                    while (true) {
                        try {
                            companyName = companyElements.nth(i).textContent();
                            message = messageElements.nth(i).textContent();
                            break;
                        } catch (Exception e) {
                            retryCount++;
                            if (retryCount >= 2) {
                                log.info("尝试获取元素文本2次失败，放弃本次获取");
                                break;
                            }
                            log.info("页面元素已变更，正在重试第{}次获取元素文本...", retryCount);
                            PlaywrightUtil.sleep(1);
                        }
                    }

                    if (companyName != null && message != null) {
                        // 判定规则统一走 RejectPhrases：原来这里是一串单字匹配
                        // （不 / 感谢 / 但 / 遗憾 / 需要本 / 对不），在猎聘的真实数据上
                        // 实测误判率到过 50% —— 「对不同的型号GPU卡规格差异」这种
                        // 岗位描述会被「不」命中，「不支持此消息查看」这种平台提示也会被当成拒绝。
                        // 三个平台现在共用同一条判定标准，避免各自漂移。
                        if (RejectPhrases.isRejection(message)) {
                            String cleaned = RejectPhrases.cleanCompanyName(companyName);
                            if (cleaned == null) {
                                continue;
                            }
                            if (blackCompanies.stream().anyMatch(cleaned::contains)) {
                                continue;
                            }
                            if (RejectPhrases.isUsableCompanyName(cleaned)) {
                                blackCompanies.add(cleaned);
                                // 保存到数据库
                                bossService.addBlacklist(BlacklistService.TYPE_COMPANY, cleaned);
                                newBlacklistCount++;
                                log.info("黑名单公司：【{}】，信息：【{}】", cleaned, message);
                            }
                        }
                    }
                } catch (Exception e) {
                    log.error("寻找黑名单公司异常...", e);
                }
            }

            try {
                Locator scrollElement = page.locator(SCROLL_LOAD_MORE);
                if (scrollElement.count() > 0) {
                    scrollElement.scrollIntoViewIfNeeded();
                } else {
                    page.evaluate("window.scrollTo(0, document.body.scrollHeight);");
                }
            } catch (Exception e) {
                log.error("滚动元素出错", e);
                break;
            }
        }
        log.info("黑名单公司数量：{}，本次新增：{}", (blackCompanies != null ? blackCompanies.size() : 0), newBlacklistCount);

        Map<String, Set<String>> result = new HashMap<>();
        result.put("blackCompanies", new HashSet<>(blackCompanies != null ? blackCompanies : Collections.emptySet()));
        result.put("blackRecruiters", new HashSet<>(blackRecruiters != null ? blackRecruiters : Collections.emptySet()));
        result.put("blackJobs", new HashSet<>(blackJobs != null ? blackJobs : Collections.emptySet()));
        return result;
    }

    private void postJobByCity(String cityCode,
                               java.util.List<com.offerpilot.worker.utils.SearchCombos.Combo> combos,
                               int totalCombos) {
        for (com.offerpilot.worker.utils.SearchCombos.Combo combo : combos) {
            String keyword = combo.keyword;
            // 2026-12-14：每个组合的年限/学历/薪资单独下发，URL 必须在循环内按 combo 重算
            String searchUrl = buildSearchUrl(config, cityCode,
                    combo.experience, combo.degree, null, combo.salary);
            // 开始处理前推进游标：中途因配额/封禁/停止 return 时，这个组合不会被重复或永久跳过
            cursorService.set(COMBO_CURSOR_KEY, (combo.index + 1) % totalCombos);
            // 检查是否需要停止
            if (shouldStopCallback.get()) {
                progressCallback.accept("用户取消投递", 0, 0);
                return;
            }
            // 今日配额已满：整轮退出，不再换关键词空转
            if (dailyLimitReached) {
                String quotaReason = describeQuotaStop();
                log.warn("【{}】{}，结束剩余关键词", keyword, quotaReason);
                progressCallback.accept(quotaReason + "，任务结束", 0, 0);
                return;
            }
            // 账号级封禁：不再处理任何后续关键词
            if (accountBlocked) {
                log.error("【{}】账号已被站点拦截，跳过剩余全部关键词", keyword);
                progressCallback.accept("Boss账号已被限制访问（403），本次任务立即停止", 0, 0);
                return;
            }
            // 投递量到阈值：我们自己的刹车，不依赖站点弹窗。
            // 注意这里是两道阈值合并判断（单轮 30 / 单日 150），文案必须跟着走，
            // 否则日上限触发时会写出"本轮已投递 0 个，达到单轮上限 30"这种自相矛盾的日志。
            if (runQuotaReached()) {
                String quotaReason = describeQuotaStop();
                log.warn("【{}】{}，主动收尾不再换关键词", keyword, quotaReason);
                progressCallback.accept(quotaReason + "，任务收尾", 0, 0);
                return;
            }
            // 风控闸门已取消：验证没通过时 waitForSliderVerify 会一直等着，
            // 不会回到这里。这里只兜底处理"验证期间页面彻底不可用"的极端情况。
            if (riskControlAbort) {
                log.warn("【{}】检测到验证中断标记，重置后继续", keyword);
                riskControlAbort = false;
            }

            int postCount = 0;
            // 使用 URLEncoder 对关键词进行编码
            String encodedKeyword = URLEncoder.encode(keyword, StandardCharsets.UTF_8);

            String url = searchUrl + (searchUrl.contains("?") ? "&" : "?") + "query=" + encodedKeyword;
            // 每次进入一个新的「关键词 + 城市」组合都要重新导航一次列表页，先随机停 8-15 秒。
            // Boss 的翻页是无限滚动，滚动阶段的间隔由 pauseBetweenJobs 管；但"换关键词/换城市"
            // 这一步原来完全没有间隔 —— 一个关键词投完立刻 navigate 到下一个，
            // 和猎聘那次被弹验证页（13 分钟 89 次请求 / 0 点击）的行为特征是一样的。
            // postJobByCity 是按城市调用的，所以这里的停顿同时覆盖了"换关键词"和"换城市"。
            // 第一轮（整个任务第一次导航）不用停，此时还没有发生过任何请求。
            if (navigationCount++ > 0) {
                riskGuard.pauseBetweenKeywords(() -> shouldStopCallback != null
                        && Boolean.TRUE.equals(shouldStopCallback.get()));
                if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
                    progressCallback.accept("用户取消投递", 0, 0);
                    return;
                }
            }
            // 单个关键词失败不该让整个投递任务中止，下面整段都包在 try 里
            try {
            // 页面要是被关掉了，先重建再进列表：否则后面每一步都只会抛 TargetClosedError
            // 重建彻底失败才结束整轮（否则会在死页面上空转到 0 投递）
            if (!ensurePageAlive()) {
                log.error("【{}】浏览器页面不可用且重建失败，本次任务无法继续", keyword);
                if (progressCallback != null) {
                    progressCallback.accept("浏览器多次重建失败，本次任务结束", 0, 0);
                }
                return;
            }
            // 进列表页 + 等列表渲染，整段带重试
            openJobListWithRetry(keyword, url, cityCode);

            // 1. 基于 footer 出现滚动到底，确保加载全部岗位
            int lastCount = -1;
            int stableTries = 0;
            int staleHits = 0;
            // 上限 300 轮：原来写的是 5000，而且 stableTries 只触发强制触底、从不退出循环，
            // 一旦 footer 选择器匹配不到就会空转几千轮，每轮一次 evaluate + count，
            // 能把 playwright 线程占死几十分钟 —— 整个应用跟着卡住、投递任务也永远结束不了。
            boolean loadedAll = false;
            for (int i = 0; i < 300; i++) {
                // 滚动加载最长可能跑几分钟，同样要打心跳，否则会被卡死看门狗误判
                if (playwrightManager != null) {
                    playwrightManager.heartbeat("boss");
                }
                // 停止检查：滚动加载过程中也要及时响应
                if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
                    progressCallback.accept("用户取消投递", 0, 0);
                    return;
                }
                // 今日配额已满：不必再加载列表，直接退出整轮
                if (dailyLimitReached) {
                    progressCallback.accept("Boss今日沟通次数已达上限，任务结束", 0, 0);
                    return;
                }
                // 每滚 5 轮看一次列表页有没有配额横幅（Boss 常在列表顶部提示上限）
                if (i > 0 && i % 5 == 0 && hasDailyLimitSignal(page)) {
                    log.warn("列表页出现今日上限提示，结束本关键词加载");
                    dailyLimitReached = true;
                    progressCallback.accept("Boss今日沟通次数已达上限，任务结束", 0, 0);
                    return;
                }
                // 滚动加载期间 Boss 会频繁增删 frame，Playwright 派发这些事件时可能
                // 引用到已销毁的 frame（Object doesn't exist: frame@...），异常会顺着
                // 当时在飞的那个调用抛出来。这类异常和调用本身无关，跳过这一轮继续滚就行。
                try {
                    // footer 可见不能立刻就当作"加载完了"：窗口最大化时首屏很短，
                    // 第一轮 footer 就是可见的，会导致只拿到首屏 15 个岗位就退出
                    // （实测同样的搜索条件，正常滚完是 300 个）。
                    // 必须先滚一段、并且连着几轮没有新增岗位，footer 才算数。
                    boolean footerVisible = false;
                    Locator footer = page.locator("div#footer, #footer");
                    if (footer.count() > 0 && footer.first().isVisible()) {
                        footerVisible = true;
                    }
                    if (footerVisible && stableTries >= 2) {
                        log.info("【{}】已滚动到底部且连续 {} 轮无新增，判定加载完毕", keyword, stableTries);
                        loadedAll = true;
                        break;
                    }
                    // 按视口高度的90%渐进滚动，触发懒加载
                    page.evaluate("() => window.scrollBy(0, Math.floor(window.innerHeight * 1.5))");

                    // 获取卡片数量变化，判断是否需要强制触底
                    Locator cardsProbe = page.locator("//ul[contains(@class, 'rec-job-list')]//li[contains(@class, 'job-card-box')]");
                    int currentCount = cardsProbe.count();
                    // 已加载够第 1 页的量就停止滚动，不再往下翻：
                    // 相关性排序只有第 1 页真正对口，第 2 页往后开始混入"沾边不对口"的岗位。
                    if (currentCount >= MAX_JOBS_PER_KEYWORD) {
                        log.info("【{}】已加载 {} 个岗位（第 1 页），停止滚动进入投递",
                                keyword, currentCount);
                        loadedAll = true;
                        break;
                    }
                    if (currentCount == lastCount) {
                        stableTries++;
                    } else {
                        stableTries = 0;
                    }
                    lastCount = currentCount;

                    if (stableTries >= 3) { // 连续多次无新增，则强制触底一次
                        page.evaluate("() => window.scrollTo(0, document.body.scrollHeight)");
                        // 触底不再等待，继续检测 footer 出现
                    }
                    // 强制触底之后仍然连着好几轮没有新岗位，就认定加载完了。
                    // 不能只靠 footer —— Boss 有些版式根本没有 #footer，只等它就是死循环。
                    if (stableTries >= 8) {
                        log.info("【{}】连续 {} 轮没有新增岗位，判定已加载完毕", keyword, stableTries);
                        loadedAll = true;
                        break;
                    }
                } catch (Exception e) {
                    if (!isStaleObjectError(e)) {
                        throw e;
                    }
                    staleHits++;
                    if (staleHits > 20) {
                        log.warn("【{}】滚动期间反复出现失效对象异常({}次)，停止继续加载", keyword, staleHits);
                        break;
                    }
                    PlaywrightUtil.sleep(1);
                }
            }
            if (!loadedAll) {
                log.warn("【{}】滚动到达 300 轮上限仍未确认加载完毕，按当前已加载的岗位继续", keyword);
            }
            // 统计最终岗位数量
            int loadedCount = countJobCards();
            log.info("【{}】岗位已全部加载，总数:{}", keyword, loadedCount);
            progressCallback.accept("岗位加载完成：" + keyword, 0, loadedCount);

            // 2. 回到页面顶部
            page.evaluate("window.scrollTo(0, 0);");
            PlaywrightUtil.sleep(1);

            // 3. 逐个遍历所有岗位
            Locator cards = page.locator("//ul[contains(@class, 'rec-job-list')]//li[contains(@class, 'job-card-box')]");
            // 封顶到第 1 页的量：最后一次滚动可能一次补进十几条，让 DOM 里的卡片数超过上限，
            // 这里按 MAX_JOBS_PER_KEYWORD 截断，保证投递范围就是"第 1 页"。
            int count = Math.min(cards.count(), MAX_JOBS_PER_KEYWORD);
            // 连续页面级故障计数（页面被关/浏览器崩溃）：跨岗位累计，成功一个就清零
            int consecutiveFailures = 0;
            // 连续"已沟通过"计数：连续太多个说明这个关键词已经投完，不必再往下点
            int consecutiveAlreadyChat = 0;
            // 验证通过后重载列表的次数上限：防止"每次都撞验证→每次都从头扫描"死循环
            int verifyReloadCount = 0;
            for (int i = 0; i < count; i++) {
                // 扫描节流（只有 Boss 生效，其余平台 RiskGuard 内部直接返回）：
                // 被封前那 21 秒扫 20 个岗位的节奏太像脚本，投递间隔管不到这段。
                if (i > 0 && i % SCAN_THROTTLE_EVERY == 0) {
                    riskGuard.pauseBetweenScans(() -> shouldStopCallback != null
                            && Boolean.TRUE.equals(shouldStopCallback.get()));
                }
                // 每处理一个岗位打一次进度心跳：卡死看门狗靠它区分"页面慢"和"线程卡死"
                if (playwrightManager != null) {
                    playwrightManager.heartbeat("boss");
                }
                // 检查是否需要停止
                if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
                    progressCallback.accept("用户取消投递", i, count);
                    return;
                }
                // 今日配额已满：站点亲口提示过上限，继续点全是无效请求，主动退出
                if (dailyLimitReached) {
                    String quotaReason = describeQuotaStop();
                    log.warn("【{}】{}，结束本关键词剩余 {} 个岗位", keyword, quotaReason, count - i);
                    progressCallback.accept(quotaReason + "，任务结束", i, count);
                    return;
                }
                // 账号被 403 拦截：立刻停，剩下的岗位一个都不点
                if (accountBlocked) {
                    log.error("【{}】账号已被站点拦截，结束本关键词剩余 {} 个岗位", keyword, count - i);
                    progressCallback.accept("Boss账号已被限制访问（403），本次任务立即停止", i, count);
                    return;
                }
                // 我们自己的量闸：单轮到阈值就收尾，不等到站点弹窗
                if (runQuotaReached()) {
                    String quotaReason = describeQuotaStop();
                    log.warn("【{}】{}，结束本关键词剩余 {} 个岗位", keyword, quotaReason, count - i);
                    progressCallback.accept(quotaReason + "，任务收尾", i, count);
                    return;
                }
                // 投满一批不再结束任务：canDeliver 内部长休整后继续，恒返回 true
                riskGuard.canDeliver();

                // 重新获取卡片，避免元素过期
                cards = page.locator("//ul[contains(@class, 'rec-job-list')]//li[contains(@class, 'job-card-box')]");
                // 在点击卡片时同步等待岗位详情接口返回，随后解析并入库
                Response detailResp = null;
                try {
                    if (i == 0 && count > 1) {
                        // 第一个卡片默认展开不会触发请求：先切到第二个，再切回第一个，并在返回第一个时监听响应
                        final Locator secondCard = cards.nth(1);
                        secondCard.click();
                        PlaywrightUtil.sleep(1);
                        final Locator firstCard = cards.nth(0);
                        detailResp = page.waitForResponse(r -> {
                            try {
                                return r.url() != null && r.url().contains("/wapi/zpgeek/job/detail.json")
                                        && "GET".equalsIgnoreCase(r.request().method());
                            } catch (Throwable ignore) { return false; }
                        }, firstCard::click);
                    } else {
                        final Locator cardToClick = cards.nth(i);
                        detailResp = page.waitForResponse(r -> {
                            try {
                                return r.url() != null && r.url().contains("/wapi/zpgeek/job/detail.json")
                                        && "GET".equalsIgnoreCase(r.request().method());
                            } catch (Throwable ignore) { return false; }
                        }, cardToClick::click);
                    }
                } catch (Throwable ignore) {
                }
                PlaywrightUtil.sleep(1);

                // 统一从请求返回的 JSON 中获取数据并做过滤
                String jobName = null;
                String jobSalary = null;
                java.util.List<String> tags = new java.util.ArrayList<>();
                String jobDesc = null;
                String bossName = null;
                String bossActive = null;
                String bossCompany = null;
                String bossJobTitle = null;
                // 岗位加密 ID：用于在打开详情页之前判断是否已经沟通过（省掉重复的详情页访问）
                String jobEncryptId = null;
                // 地域原文：locationName + address 拼在一起，供"只投容城/雄安"这类区县级过滤用。
                // Boss 详情接口的 locationName 只到地级市（保定），区县只在 address 里
                // （"保定雄县白洋淀温泉城" / "保定安新县中国大唐集团雄安总部"），
                // 所以两个字段必须一起看，少一个就会漏判。
                String jobAreaRaw = null;
                // 本地判定用字段（2026-12-09）：站点层已不下发筛选，三项都由本地判
                String jobExp = null;
                String jobDeg = null;
                String jobScale = null;

                if (detailResp != null) {
                    try {
                        String body = detailResp.text();
                        // 保存原始 JSON 便于调试
                        appendRawJson(body);
                        // 解析并入库（仅在点击卡片触发时执行）
                        processJobDetailJsonAndInsert(body);

                        // 从 JSON 构建用于投递与过滤的字段
                        org.json.JSONObject root = new org.json.JSONObject(body);
                        org.json.JSONObject zpData = root.optJSONObject("zpData");
                        org.json.JSONObject jobInfo = zpData != null ? zpData.optJSONObject("jobInfo") : null;
                        org.json.JSONObject brand = zpData != null ? zpData.optJSONObject("brandComInfo") : null;
                        org.json.JSONObject boss = zpData != null ? zpData.optJSONObject("bossInfo") : null;

                        if (jobInfo != null) {
                            jobName = jobInfo.optString("jobName", "");
                            jobSalary = jobInfo.optString("salaryDesc", "");
                            String city = jobInfo.optString("locationName", "");
                            String exp = jobInfo.optString("experienceName", "");
                            String deg = jobInfo.optString("degreeName", "");
                            if (!city.isEmpty()) tags.add(city);
                            if (!exp.isEmpty()) tags.add(exp);
                            if (!deg.isEmpty()) tags.add(deg);
                            // 本地判定用：经验/学历原文
                            jobExp = exp;
                            jobDeg = deg;
                            jobDesc = jobInfo.optString("postDescription", "");
                            // 地域过滤用：locationName(地级市) + address(含区县) 一起拼
                            jobAreaRaw = city + " " + jobInfo.optString("address", "");
                            // 去重用：encryptId 是平台侧稳定的岗位标识
                            jobEncryptId = jobInfo.optString("encryptId", null);
                        }

                        if (boss != null) {
                            bossName = boss.optString("name", "");
                            bossActive = boss.optString("activeTimeDesc", "");
                            bossJobTitle = boss.optString("title", "");
                        }

                        if (brand != null) {
                            bossCompany = brand.optString("brandName", "");
                            // 企业规模：brandComInfo.scaleName（如 "1000-9999人"），本地规模判定用
                            jobScale = brand.optString("scaleName", "");
                        }
                    } catch (Throwable e) {
                        log.debug("点击卡片后解析岗位详情用于过滤失败：{}", e.getMessage());
                    }
                }

                // 接口没抓到详情（点击卡片没触发 detail.json 是常态）时，从卡片 DOM 兜底读字段。
                // 否则 jobName 会一直是 null：日志变成"正在投递：null"、入库字段缺失，
                // 后面对已投递岗位的判断也全失效。
                if (jobName == null || jobName.isEmpty() || bossCompany == null || bossCompany.isEmpty()) {
                    Locator card = cards.nth(i);
                    if (jobName == null || jobName.isEmpty()) {
                        jobName = safeText(card, "a.job-name");
                    }
                    if (bossCompany == null || bossCompany.isEmpty()) {
                        bossCompany = safeText(card, "span.boss-name");
                    }
                    if (jobSalary == null || jobSalary.isEmpty()) {
                        jobSalary = safeText(card, ".job-salary, span.salary");
                    }
                    if (bossName == null || bossName.isEmpty()) {
                        bossName = safeText(card, ".info-public em, .boss-info em");
                    }
                    if (bossJobTitle == null || bossJobTitle.isEmpty()) {
                        bossJobTitle = safeText(card, ".info-public, .boss-info");
                    }
                }

                // 详情接口超时/被缓存命中不返回时，jobEncryptId 会是 null：
                // 这条岗位既进不了「已沟通」去重集合，投递成功后也匹配不到库里的行
                // （UPDATE 0 行 → 统计少一条）。卡片的详情链接里就带着 encryptId，
                // 直接从这里兜底，保证每一条走完投递的岗位都有可用的岗位键。
                if (jobEncryptId == null || jobEncryptId.isEmpty()) {
                    try {
                        String href = cards.nth(i).locator("a.more-job-btn").first().getAttribute("href");
                        jobEncryptId = extractEncryptId(href);
                    } catch (Throwable ignore) {
                    }
                }

                // 地域原文采集（供"只投容城"这类区县级过滤用）。
                //
                // 数据源优先级：卡片 span.company-location > 详情 locationName + address。
                // 卡片上是完整的"保定·容城县·雄安新区"，而详情接口的 locationName 只到
                // 地级市（"保定"），区县只在 address 里，且实测 address 经常压根不带区县
                // （"保定东风东路999号105"、"保定雄县白洋淀温泉城1一2" 这种单字县名还会
                // 让粗正则漏掉）。所以必须优先读卡片，详情只作兜底。
                if (areaFilterActive(cityCode) && (jobAreaRaw == null || jobAreaRaw.isBlank())) {
                    String cardArea = safeText(cards.nth(i), "span.company-location");
                    if (cardArea != null && !cardArea.isBlank()) {
                        jobAreaRaw = cardArea;
                    }
                }

                // 过滤（全部基于 JSON 字段），并输出过滤原因
                if (jobName != null && blackJobs != null && blackJobs.stream().anyMatch(jobName::contains)) {
                    String term = findMatchedTerm(blackJobs, jobName);
                    log.info("被过滤：职位黑名单命中 | 公司：{} | 岗位：{} | 关键词：{}", bossCompany != null ? bossCompany : "", jobName, term != null ? term : "");
                    continue;
                }
                // HR活跃状态过滤：开关开启时，只有活跃描述落在
                // 「今日 / 一日内 / 三日内」三档才放行，其余（本周、本月、2周内、半年前、一年内……）
                // 一律跳过。2026-12-04 从枚举白名单改为解析新鲜度等级，站点换文案不再漏判。
                // 活跃描述为空或认不出时不当作不活跃，避免把解析失败的岗位全部误杀。
                // 活跃度：只认统一「本地判定」配置（activity）。
                // 2026-12-09 移除 filter_dead_hr 兜底：Boss 站点的活跃度开关已从页面删除，
                // 该字段不再参与任何判定，避免"页面上看不到却仍在生效"的幽灵行为。
                int activeMaxLevel = activeFreshMaxLevel();
                if (activeMaxLevel >= 0 && bossActive != null && !bossActive.isEmpty()
                        && !com.offerpilot.worker.utils.ActivityFreshness.within(
                                bossActive, activeMaxLevel)) {
                    log.info("被过滤：HR活跃状态不满足本地判定 | 公司：{} | 岗位：{} | 活跃：{} | 要求：{}",
                            bossCompany != null ? bossCompany : "", jobName != null ? jobName : "",
                            bossActive, lf().getActivity());
                    continue;
                }
                if (bossCompany != null && blackCompanies != null && blackCompanies.stream().anyMatch(bossCompany::contains)) {
                    String term = findMatchedTerm(blackCompanies, bossCompany);
                    log.info("被过滤：公司黑名单命中 | 公司：{} | 岗位：{} | 关键词：{}", bossCompany, jobName != null ? jobName : "", term != null ? term : "");
                    continue;
                }
                // HR 黑名单（2026-12-09 修）：同时比 HR 姓名和 HR 职位。
                // 之前只比职位，用户在黑名单里填 HR 姓名（如"张三"）永远命中不了。
                if (blackRecruiters != null && !blackRecruiters.isEmpty()) {
                    boolean hrHit = (bossName != null && !bossName.isEmpty()
                                && blackRecruiters.stream().anyMatch(bossName::contains))
                            || (bossJobTitle != null && !bossJobTitle.isEmpty()
                                && blackRecruiters.stream().anyMatch(bossJobTitle::contains));
                    if (hrHit) {
                        String term = findMatchedTerm(blackRecruiters, bossName != null ? bossName : "");
                        if (term == null) {
                            term = findMatchedTerm(blackRecruiters, bossJobTitle != null ? bossJobTitle : "");
                        }
                        log.info("被过滤：招聘者黑名单命中 | 公司：{} | 岗位：{} | 招聘者：{}/{} | 关键词：{}",
                                bossCompany != null ? bossCompany : "", jobName != null ? jobName : "",
                                bossName != null ? bossName : "", bossJobTitle != null ? bossJobTitle : "",
                                term != null ? term : "");
                        continue;
                    }
                }

                // 地域过滤（可选）：Boss 的城市筛选只到地级市，选了"保定"会连带
                // 雄安全部区县（实测 30 个唯一岗位里 12 个是容城/雄县，占 40%）。
                // 想"只投容城"时用 areaFilter 精确收口：地域原文里必须命中白名单之一。
                //
                // areaFilterScope 限定"这次搜的是哪个城市才启用"——用户是「北京+深圳+…
                // +容城县」多选，全局白名单会顺手把北京等城市的结果全部判掉。所以只有
                // 当前 cityCode 在 scope 里时才过滤，其它城市仍按原逻辑（不过滤）。
                if (areaFilterActive(cityCode)) {
                    if (jobAreaRaw == null || !containsAny(jobAreaRaw, config.getAreaFilter())) {
                        log.info("被过滤：地域不在指定范围{} | 公司：{} | 岗位：{} | 地域：{}",
                                config.getAreaFilter(), bossCompany != null ? bossCompany : "",
                                jobName != null ? jobName : "", jobAreaRaw);
                        continue;
                    }
                }

                // 方向闸门：Boss 里"大模型评测/AI数据标注/大模型技术支持/AIGC内容创作"这类岗位标题都带关键词，
                // 光靠数据库黑名单挡不干净。命中销售/外包/设计/评测/标注等硬排除词，或标题没命中技术方向词，一律跳过。
                // 本地判定（2026-12-09）：学历 / 经验 / 企业规模 / 薪资。
                // 站点层已不再下发这些筛选参数，全部改由统一的「本地判定」配置决定。
                String localSkip = localFilterSkipReason(jobSalary, jobDeg, jobExp, jobScale);
                if (localSkip != null) {
                    log.info("被过滤：{} | 公司：{} | 岗位：{}", localSkip, bossCompany != null ? bossCompany : "", jobName != null ? jobName : "");
                    continue;
                }

                // 方向闸门（2026-12-09 语义调整，与猎聘/智联一致）：
                // 从"命中排除词就跳过"改为"必须命中投递方向才投"。排除交给黑名单。
                String relevanceSkip = null;
                com.offerpilot.application.entity.LocalFilterConfigEntity blf = lf();
                if (blf.getRelevance() == null || blf.getRelevance() == 1) {
                    relevanceSkip = JobRelevance.directionSkipReason(
                            jobName,
                            com.offerpilot.application.service.LocalFilterService.split(blf.getRelevanceInclude()));
                }
                if (relevanceSkip != null) {
                    log.info("被过滤：{} | 公司：{} | 岗位：{}", relevanceSkip, bossCompany != null ? bossCompany : "", jobName != null ? jobName : "");
                    continue;
                }

                // 创建Job对象（全部基于 JSON 字段）
                Job job = new Job();
                job.setJobName(jobName != null ? jobName : "");
                job.setSalary(jobSalary != null ? jobSalary : "");
                job.setJobArea(String.join(", ", tags));
                job.setCompanyName(bossCompany != null ? bossCompany : "");
                job.setRecruiter(bossName != null ? bossName : "");
                job.setJobInfo(jobDesc != null ? jobDesc : "");
                job.setEncryptId(jobEncryptId);

                // 输出
                progressCallback.accept("正在投递：" + jobName, i + 1, count);
                // 单个岗位的失败绝不能冒泡到关键词级：resumeSubmission 里一次 Playwright 调用
                // 超时/页面被关，会被 postJobByCity 末尾的 catch 当成"整个关键词失败"，
                // 于是这个关键词剩下的几百个岗位全部作废（实测一次运行只投出 3 个岗位就整体中断）。
                // 这里逐个兜住：记录并继续下一个岗位。
                try {
                    // 已沟通岗位：不必新开标签页导航详情，直接跳过（2026-12-01）。
                    // 原流程为了读按钮文本，每个岗位都要 newPage + navigate + 读 DOM，
                    // 单岗 3-8 秒；而 11-30 的详情页访问有 66% 是重复确认同一批老岗位。
                    // 这里按 encryptId 命中内存集合就跳过，前面的字段（标题/公司/薪资）
                    // 已经从 detail.json 拿到了，过滤判断不受影响。
                    //
                    // 注意仍要推进 consecutiveAlreadyChat：这个计数是"该关键词已投完"的
                    // 判断依据，跳过时不计数会让关键词永远退不出去。
                    if (shouldSkipAsAlreadyChat(job)) {
                        lastSkipWasAlreadyChat = true;
                        preSkippedAlreadyChat++;
                        consecutiveAlreadyChat++;
                        log.debug("岗位【{}·{}】已沟通过（库内记录），跳过详情页",
                                job.getCompanyName(), job.getJobName());
                        if (consecutiveAlreadyChat >= MAX_CONSECUTIVE_ALREADY_CHAT) {
                            log.info("【{}】连续 {} 个岗位都是已沟通过的，判定该关键词已投完，跳过剩余 {} 个岗位",
                                    keyword, consecutiveAlreadyChat, count - i - 1);
                            progressCallback.accept("【" + keyword + "】岗位均已沟通过，结束该关键词", i + 1, count);
                            break;
                        }
                        continue;
                    }

                    if (resumeSubmission(keyword, job)) {
                        postCount++;
                        // 本轮计数：单轮配额刹车用（跨关键词累加，reset 时清零）
                        deliveredThisRun++;
                        consecutiveFailures = 0;
                        consecutiveAlreadyChat = 0;
                        riskGuard.onDelivered();
                        // 记进已沟通集合：同一轮里这个岗位若又出现在别的城市/关键词结果里，
                        // 可以直接跳过，不必再开一次详情页
                        rememberChatted(job);
                    } else if (lastSkipWasAlreadyChat) {
                        // 已在别处沟通过：连续出现很多个就说明这个关键词已经投完了。
                        // 不做这个判断的话，整页都是旧岗位时会一张张点开确认，
                        // 40 秒/个，几百张卡片能空转几十分钟，界面上就是"停住不动"。
                        consecutiveAlreadyChat++;
                        if (consecutiveAlreadyChat >= MAX_CONSECUTIVE_ALREADY_CHAT) {
                            log.info("【{}】连续 {} 个岗位都是已沟通过的，判定该关键词已投完，跳过剩余 {} 个岗位",
                                    keyword, consecutiveAlreadyChat, count - i - 1);
                            progressCallback.accept("【" + keyword + "】岗位均已沟通过，结束该关键词", i + 1, count);
                            break;
                        }
                    } else {
                        consecutiveAlreadyChat = 0;
                    }
                } catch (Throwable jobError) {
                    if (isPageBrokenError(jobError)) {
                        // 页面/浏览器级故障：本来就是整轮不可用，继续点只会连环报错
                        consecutiveFailures++;
                        if (consecutiveFailures >= MAX_CONSECUTIVE_PAGE_FAILURES) {
                            throw jobError;
                        }
                    } else {
                        consecutiveFailures = 0;
                    }
                    log.warn("岗位投递异常，跳过继续下一个 | 公司：{} | 岗位：{} | 原因：{}",
                            job.getCompanyName(), job.getJobName(), firstLine(jobError.getMessage()));
                }

                // 为避免点击下面的卡片触发页面刷新：在点击5个卡片之后，每次点击后适度下滑
                try {
                    if (i >= 5) {
                        page.evaluate("window.scrollBy(0, 140);");
                        PlaywrightUtil.sleep(1);
                    }
                } catch (Throwable ignore) {}

                // 按 wait_time 降速，别把风控刷出来
                pauseBetweenJobs();

                // 停顿期间可能已经被弹到安全验证页，发现了就等待人工过验证（不超时、不结束任务），
                // 过了之后继续遍历，而不是把整轮扔掉
                //
                // 但 403 必须先分流：它不是"过人机验证"，是账号被拒，等下去永远等不到。
                if (isAccountBlockedUrl(safeUrl())) {
                    abortOnAccountBlocked(keyword, safeUrl());
                }
                if (isSecurityVerifyUrl(safeUrl())) {
                    log.warn("【{}】遍历过程中被跳转到安全验证页：{}", keyword, safeUrl());
                    if (progressCallback != null) {
                        progressCallback.accept("触发Boss安全校验，请在浏览器中手动完成验证", i + 1, count);
                    }
                    waitForSliderVerify(page);
                    if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
                        progressCallback.accept("用户取消投递", i, count);
                        return;
                    }
                    // 2026-12-06 P1-3：人工过验证等待超时 → 硬停本轮，不重新加载列表继续撞。
                    if (riskControlAbort) {
                        progressCallback.accept("Boss滑块验证等待超时，本轮已停止", i, count);
                        return;
                    }
                    // 验证通过后当前页面已不是岗位列表，重新进入列表页再接着投剩余的岗位
                    log.info("【{}】验证已通过，重新加载岗位列表继续投递", keyword);
                    if (verifyReloadCount >= MAX_VERIFY_RELOAD) {
                        log.warn("【{}】本关键词已验证重载 {} 次，停止重载、继续下一个关键词", keyword, verifyReloadCount);
                        return;
                    }
                    verifyReloadCount++;
                    try {
                        page.navigate(url);
                        PlaywrightUtil.sleep(2);
                        openJobListWithRetry(keyword, url, cityCode);
                        cards = page.locator("//ul[contains(@class, 'rec-job-list')]//li[contains(@class, 'job-card-box')]");
                        int refreshed = cards.count();
                        log.info("【{}】列表已重新加载，共 {} 个岗位（原进度 {}/{}）", keyword, refreshed, i + 1, count);
                        // 岗位列表重载后下标全部变化，从头重新扫描；已沟通过的岗位会被
                        // "已沟通"判定自动跳过，不会重复打扰同一个人
                        i = -1;
                        count = refreshed;
                        consecutiveFailures = 0;
                        consecutiveAlreadyChat = 0;
                        continue;
                    } catch (Exception reloadErr) {
                        log.warn("【{}】验证通过后重载列表失败，继续尝试下一个岗位：{}",
                                keyword, firstLine(reloadErr.getMessage()));
                    }
                }
            }
            log.info("【{}】岗位已投递完毕！已投递岗位数量:{}", keyword, postCount);
            } catch (Exception e) {
                String msg = e.getMessage() == null ? "" : e.getMessage();
                if (msg.contains("重建失败")) {
                    // 进来时 ensurePageAlive 已经试过重建且失败，不再重复尝试
                    log.error("【{}】浏览器不可用，本次任务无法继续", keyword);
                    if (progressCallback != null) {
                        progressCallback.accept("浏览器多次重建失败，本次任务结束", 0, 0);
                    }
                    return;
                }
                // 必须排在 isPageDead() 之前：403 时页面常常同时"看起来死了"，
                // 如果先走重建分支，就会重建浏览器再"继续下一个关键词"——
                // 那是在账号已被拒绝的状态下又发一批请求，正好是要修掉的坏行为
                if (accountBlocked) {
                    // 账号级封禁：整轮到此为止。绝不"跳过关键词继续下一个" ——
                    // 那正是 11-28 把一次 403 拖成 5 轮补刀的原因。
                    log.error("【{}】账号已被站点拦截，结束整轮投递（不再换关键词重试）：{}", keyword, e.getMessage());
                    return;
                }
                if (isPageDead()) {
                    // 浏览器被关掉/崩溃：不再"跳过关键词"了事，而是重建浏览器。
                    // 否则整轮会在一张死页面上空转，最后 0 投递结束。
                    // 重建成功后不需要在这里重新进列表页 —— 下一个关键词开头会自己导航。
                    log.warn("【{}】浏览器页面已关闭，尝试重建后继续：{}", keyword, e.getMessage());
                    if (progressCallback != null) {
                        progressCallback.accept("浏览器已关闭，正在重建...", 0, 0);
                    }
                    if (!recoverPageIfDead()) {
                        log.error("【{}】浏览器多次重建失败，本次任务无法继续", keyword);
                        if (progressCallback != null) {
                            progressCallback.accept("浏览器多次重建失败，本次任务结束", 0, 0);
                        }
                        return;
                    }
                    log.info("【{}】浏览器已重建，继续下一个关键词", keyword);
                } else if (riskControlAbort) {
                    // 保留分支：验证期间页面彻底不可用等极端情况，重置标记后继续下一个关键词，
                    // 不再终止整轮任务
                    riskControlAbort = false;
                    log.warn("【{}】发生验证相关中断，已重置标记并继续下一个关键词：{}", keyword, e.getMessage());
                    if (progressCallback != null) {
                        progressCallback.accept("关键词[" + keyword + "]中断已跳过：" + e.getMessage(), 0, 0);
                    }
                } else {
                    log.error("【{}】处理失败，跳过该关键词继续下一个：{}", keyword, e.getMessage(), e);
                    if (progressCallback != null) {
                        progressCallback.accept("关键词[" + keyword + "]失败已跳过：" + e.getMessage(), 0, 0);
                    }
                }
            }
        }
    }

    /**
     * 解析岗位详情 JSON 并进行入库与黑名单处理（只在点击卡片时调用）。
     */
    private void processJobDetailJsonAndInsert(String body) {
        if (body == null || body.isEmpty()) return;
        try {
            JSONObject root = new JSONObject(body);
            JSONObject zpData = root.optJSONObject("zpData");
            if (zpData == null) return;

            JSONObject jobInfo = zpData.optJSONObject("jobInfo");
            JSONObject brand = zpData.optJSONObject("brandComInfo");
            JSONObject bossInfo = zpData.optJSONObject("bossInfo");
            if (jobInfo == null) return;

            String encryptId = jobInfo.optString("encryptId", null);
            String encryptUserId = jobInfo.optString("encryptUserId", null);
            if (encryptUserId == null && bossInfo != null) {
                // 兼容部分页面字段落在 bossInfo 内
                encryptUserId = bossInfo.optString("encryptUserId", null);
                if (encryptUserId == null) {
                    // 进一步兼容可能的字段命名
                    encryptUserId = bossInfo.optString("encryptBossId", null);
                }
            }
            if (encryptId != null && encryptUserId != null) {
                encryptIdToUserId.put(encryptId, encryptUserId);
            }

            com.offerpilot.application.entity.BossJobDataEntity entity = new com.offerpilot.application.entity.BossJobDataEntity();
            entity.setJobName(jobInfo.optString("jobName", null));
            entity.setSalary(jobInfo.optString("salaryDesc", null));
            entity.setLocation(jobInfo.optString("locationName", null));
            entity.setExperience(jobInfo.optString("experienceName", null));
            entity.setDegree(jobInfo.optString("degreeName", null));
            entity.setJobDescription(jobInfo.optString("postDescription", null));
            entity.setRecruitmentStatus(jobInfo.optString("jobStatusDesc", null));
            entity.setCompanyAddress(jobInfo.optString("address", null));
            entity.setEncryptId(encryptId);
            entity.setEncryptUserId(encryptUserId);

            entity.setCompanyName(brand != null ? brand.optString("brandName", null) : null);
            entity.setIndustry(brand != null ? brand.optString("industryName", null) : null);
            entity.setIntroduce(brand != null ? brand.optString("introduce", null) : null);
            entity.setFinancingStage(brand != null ? brand.optString("stageName", null) : null);
            entity.setCompanyScale(brand != null ? brand.optString("scaleName", null) : null);

            entity.setHrName(bossInfo != null ? bossInfo.optString("name", null) : null);
            entity.setHrPosition(bossInfo != null ? bossInfo.optString("title", null) : null);
            entity.setHrActiveStatus(bossInfo != null ? bossInfo.optString("activeTimeDesc", null) : null);

            if (encryptId != null && !encryptId.isEmpty()) {
                entity.setJobUrl("https://www.zhipin.com/job_detail/" + encryptId + ".html");
            }

            // 黑名单处理
            boolean filtered = false;
            String companyName = entity.getCompanyName() != null ? entity.getCompanyName() : "";
            String positionName = entity.getJobName() != null ? entity.getJobName() : "";
            String hrPosition = entity.getHrPosition() != null ? entity.getHrPosition() : "";
            String hrName = entity.getHrName() != null ? entity.getHrName() : "";
            try {
                if (blackCompanies != null && blackCompanies.stream().anyMatch(companyName::contains)) filtered = true;
                if (!filtered && blackJobs != null && blackJobs.stream().anyMatch(positionName::contains)) filtered = true;
                // HR 黑名单：与投递主循环口径一致 —— 姓名和职位都比（2026-12-09）
                if (!filtered && blackRecruiters != null
                        && ((!hrName.isEmpty() && blackRecruiters.stream().anyMatch(hrName::contains))
                            || (!hrPosition.isEmpty() && blackRecruiters.stream().anyMatch(hrPosition::contains)))) {
                    filtered = true;
                }
            } catch (Throwable ignore) {}

            // 2026-12-09 移除 filter_dead_hr 标记：该开关已从页面删除，字段只剩历史值，
            // 继续按它把岗位标成"已过滤"只会让入库状态失真。活跃度统一由「本地判定」判。

            entity.setDeliveryStatus(filtered ? "已过滤" : "未投递");

            // 入库（若不存在），优先以 encrypt_id + encrypt_user_id 去重；若 userId 缺失，则以 encrypt_id 去重
            if (encryptId != null) {
                try {
                    boolean exists = false;
                    if (encryptUserId != null) {
        exists = bossService.existsBossJob(encryptId, encryptUserId);
                    } else {
        exists = bossService.existsBossJobByEncryptId(encryptId);
                    }
                    if (!exists) {
        bossService.insertBossJob(entity);
                        log.debug("岗位入库：{} | 公司：{} | HR：{} | 状态：{}", entity.getJobName(), entity.getCompanyName(), entity.getHrName(), entity.getDeliveryStatus());
                    }
                } catch (Exception e) {
                    log.warn("岗位入库失败：{}", e.getMessage());
                }
            }
        } catch (Throwable e) {
            log.debug("解析岗位详情 JSON 失败：{}", e.getMessage());
        }
    }

    public String decodeSalary(String text) {
        Map<Character, Character> fontMap = new HashMap<>();
        fontMap.put('\uE8F0', '0');
        fontMap.put('\uE8F1', '1');
        fontMap.put('\uE8F2', '2');
        fontMap.put('\uE8F3', '3');
        fontMap.put('\uE8F4', '4');
        fontMap.put('\uE8F5', '5');
        fontMap.put('\uE8F6', '6');
        fontMap.put('\uE8F7', '7');
        fontMap.put('\uE8F8', '8');
        fontMap.put('\uE8F9', '9');
        StringBuilder result = new StringBuilder();
        for (char c : text.toCharArray()) {
            result.append(fontMap.getOrDefault(c, c));
        }
        return result.toString();
    }

    // 安全获取单个文本内容
    public String safeText(Locator root, String selector) {
        Locator node = root.locator(selector);
        try {
            if (node.count() > 0 && node.innerText() != null) {
                return node.innerText().trim();
            }
        } catch (Exception e) {
            // ignore
        }
        return "";
    }

    // 安全获取多个文本内容
    public List<String> safeAllText(Locator root, String selector) {
        try {
            return root.locator(selector).allInnerTexts();
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    // Boss姓名+活跃状态拆分
    public String[] splitBossName(String raw) {
        String[] bossParts = raw.trim().split("\\s+");
        String bossName = bossParts[0];
        String bossActive = bossParts.length > 1 ? String.join(" ", Arrays.copyOfRange(bossParts, 1, bossParts.length)) : "";
        return new String[]{bossName, bossActive};
    }

    // Boss公司+职位拆分
    public String[] splitBossTitle(String raw) {
        String[] parts = raw.trim().split(" · ");
        String company = parts[0];
        String job = parts.length > 1 ? parts[1] : "";
        return new String[]{company, job};
    }

    // 匹配命中词条（用于日志输出过滤原因）
    private String findMatchedTerm(java.util.Collection<String> patterns, String text) {
        if (patterns == null || text == null) return null;
        try {
            for (String p : patterns) {
                if (p != null && !p.isEmpty() && text.contains(p)) {
                    return p;
                }
            }
        } catch (Exception ignore) {
        }
        return null;
    }

    /**
     * 构造岗位列表 URL：<b>只带城市，不带任何筛选参数</b>（2026-12-09 起）。
     *
     * <p>站点筛选是单档精确匹配，会把相邻档位（「经验不限」「其他规模」等）提前排除，
     * 实测表现为"配了筛选反而投不出去"。现在站点只负责按关键词 + 城市搜到岗位，
     * 学历/经验/规模/薪资全部由 {@link #localFilterSkipReason} 读取统一配置在本地判定。</p>
     */
    public static String buildSearchUrl(BossConfig config, String cityCode) {
        return buildSearchUrl(config, cityCode, null, null, null, null);
    }

    /**
     * 带单值筛选的搜索 URL（2026-12-14）。
     * <p>组合展开后每个维度只有一个值，这里把它带给站点，让站点侧也按这一档检索。
     * 值为 null / 空 / 「不限」/「0」时不带该参数，交给本地判定。</p>
     */
    public static String buildSearchUrl(BossConfig config, String cityCode,
                                        String experience, String degree, String scale, String salary) {
        String baseUrl = "https://www.zhipin.com/web/geek/jobs";
        if (config == null) {
            return baseUrl;
        }
        List<String> params = new ArrayList<>();
        addParam(params, JobUtils.appendParam("city", cityCode));
        if (hasValue(experience)) {
            addParam(params, JobUtils.appendListParam("experience", List.of(experience)));
        }
        if (hasValue(degree)) {
            addParam(params, JobUtils.appendListParam("degree", List.of(degree)));
        }
        if (hasValue(scale)) {
            addParam(params, JobUtils.appendListParam("scale", List.of(scale)));
        }
        if (hasValue(salary)) {
            addParam(params, JobUtils.appendListParam("salary", List.of(salary)));
        }
        if (params.isEmpty()) {
            return baseUrl;
        }
        return baseUrl + "?" + String.join("&", params);
    }

    private static boolean hasValue(String v) {
        return v != null && !v.trim().isEmpty()
                && !"不限".equals(v.trim())
                && !com.offerpilot.worker.utils.Constant.UNLIMITED_CODE.equals(v.trim());
    }

    private static void addParam(List<String> params, String param) {
        if (param == null || param.isEmpty()) {
            return;
        }
        params.add(param.startsWith("&") ? param.substring(1) : param);
    }

    /**
     * 统一活跃度配置 → 新鲜度等级上限。
     * <p>"一天以内"=今日及更近，"三天以内"=三日内，"一周以内"=本周内；
     * 返回 -1 表示不限（不筛）。</p>
     */
    private int activeFreshMaxLevel() {
        java.util.List<String> sel = com.offerpilot.application.service.LocalFilterService.split(lf().getActivity());
        if (sel.isEmpty()) {
            return -1;
        }
        // 活跃度没有"岗位标注不限"这种文案，勾「不限」等价于不限制（与经验/学历语义不同）
        if (sel.contains("不限")) {
            return -1;
        }
        int max = -1;
        for (String s : sel) {
            if (s.contains("一天") || s.contains("今日") || s.contains("一天以内")) {
                max = Math.max(max, com.offerpilot.worker.utils.ActivityFreshness.TODAY);
            } else if (s.contains("三天") || s.contains("3日")) {
                max = Math.max(max, com.offerpilot.worker.utils.ActivityFreshness.THREE_DAYS);
            } else if (s.contains("一周") || s.contains("7日") || s.contains("本周")) {
                max = Math.max(max, com.offerpilot.worker.utils.ActivityFreshness.WEEK);
            } else if (s.contains("一个月") || s.contains("30日")) {
                max = Math.max(max, com.offerpilot.worker.utils.ActivityFreshness.STALE);
            }
        }
        return max;
    }

    /** 读取统一本地判定配置；未注入时返回空对象（等价"全部不限"） */
    /**
     * 本轮配置快照（2026-12-09）。
     * <p>此前每个岗位过滤都调一次 {@code localFilterService.get()}，等于逐岗位查库。
     * 配置在一轮内不会变，缓存到实例字段即可。</p>
     */
    private com.offerpilot.application.entity.LocalFilterConfigEntity localFilterSnapshot;

    private com.offerpilot.application.entity.LocalFilterConfigEntity lf() {
        if (localFilterService == null) {
            return new com.offerpilot.application.entity.LocalFilterConfigEntity();
        }
        if (localFilterSnapshot == null) {
            localFilterSnapshot = localFilterService.get();
        }
        return localFilterSnapshot;
    }

    /**
     * 学历 / 经验 / 企业规模 / 薪资 的本地判定（2026-12-09 新增）。
     *
     * <p>背景：站点层已不再下发任何筛选参数。Boss 的档位枚举与统一配置不同名
     * （站点写 "0-20人"、"1000-9999人"，配置写 "1-49人"、"1000-2000人"），
     * 所以规模不能做字符串精确匹配，必须解析成人数区间后按交集判定，否则全部误杀。</p>
     *
     * @return null 表示通过；否则返回跳过原因
     */
    private String localFilterSkipReason(String salaryText, String degree, String exp, String scale) {
        // 2026-12-09：统一走 LocalFilterMatcher —— 学历按等级、年限/规模/薪资按区间交集，
        // 不再用字符串 contains / equals 比对（Boss 的 "0-20人" 与配置 "1-49人" 现在按区间求交）。
        com.offerpilot.application.entity.LocalFilterConfigEntity f = lf();
        if (!com.offerpilot.worker.utils.LocalFilterMatcher.matchDegree(
                com.offerpilot.application.service.LocalFilterService.split(f.getDegree()), degree)) {
            return "学历要求【" + degree + "】不在所选范围";
        }
        if (!com.offerpilot.worker.utils.LocalFilterMatcher.matchExperience(
                com.offerpilot.application.service.LocalFilterService.split(f.getExperience()), exp)) {
            return "工作年限【" + exp + "】不在所选范围";
        }
        if (!com.offerpilot.worker.utils.LocalFilterMatcher.matchCompanySize(
                com.offerpilot.application.service.LocalFilterService.split(f.getCompanySize()), scale)) {
            return "公司人数【" + scale + "】不在所选范围";
        }
        return com.offerpilot.worker.utils.LocalFilterMatcher.salarySkipReason(
                f.getSalaryMin(), f.getSalaryMax(), salaryText);
    }





    /**
     * 进入岗位列表页。
     * <p>
     * 优先模拟真人路径：回首页 -> 在搜索框里逐字输入关键词 -> 点搜索按钮，
     * 而不是冷启动直接把拼好的列表页 URL 丢给浏览器。
     * <p>
     * UI 搜索只能带上关键词和首页当前城市，config 里的城市/薪资/经验等筛选项仍然只能靠 URL，
     * 所以落地之后如果条件对不上，会再做一次同标签页跳转 —— 此时已经是热会话 + 同源 referer，
     * 和冷启动直闯不是一回事。UI 搜索任何一步失败都会退回原来的直接跳转，不影响主流程。
     */
    private void openJobList(String keyword, String targetUrl, String cityCode) {
        boolean uiSearchDone = USE_UI_SEARCH && searchFromHomePage(keyword);
        if (!uiSearchDone) {
            navigateToJobList(targetUrl);
        } else if (needsUrlFilters(targetUrl, cityCode)) {
            log.info("【{}】UI搜索已落地，补充筛选条件跳转：{}", keyword, targetUrl);
            navigateToJobList(targetUrl);
        }
        warnIfSecurityCheck(keyword);
    }

    /**
     * 在 Boss 首页搜索框里做一次真实的 UI 搜索。
     *
     * @return 是否成功落到岗位列表页
     */
    private boolean searchFromHomePage(String keyword) {
        try {
            String current = page.url();
            if (current == null || !current.startsWith(BOSS_HOME_URL) || current.contains("/web/geek/")) {
                navigateTo(BOSS_HOME_URL);
            }
            // 首页落地后还会自己跳一次（/shanghai/?seoRefer=index 之类），
            // 不等它跳完就找搜索框，会卡在 "waiting for navigation to finish" 直到超时
            waitForPageSettled();

            Locator input = page.locator(HOME_SEARCH_INPUT).first();
            input.waitFor(new Locator.WaitForOptions().setTimeout(10_000));
            input.click();
            input.fill("");
            // 逐字输入，模拟真人打字节奏；一次性 fill 在输入行为层面太干净了
            input.pressSequentially(keyword, new Locator.PressSequentiallyOptions().setDelay(140));
            PlaywrightUtil.sleep(1);

            Locator searchBtn = page.locator(HOME_SEARCH_BUTTON).first();
            if (searchBtn.count() > 0) {
                searchBtn.click();
            } else {
                input.press("Enter");
            }
            // 表单提交是当前标签页跳转；若 Boss 改成新开标签页，这里会超时并退回直接跳转
            page.waitForURL("**/web/geek/jobs**", new Page.WaitForURLOptions().setTimeout(15_000));
            log.info("【{}】已通过首页搜索框进入岗位列表：{}", keyword, page.url());
            return true;
        } catch (Exception e) {
            log.warn("【{}】首页UI搜索失败，退回直接跳转：{}", keyword, e.getMessage());
            return false;
        }
    }

    /**
     * UI 搜索落地后，判断还需不需要用 URL 把筛选条件补上。
     */
    private boolean needsUrlFilters(String targetUrl, String cityCode) {
        String landed = page.url();
        if (landed == null) {
            return true;
        }
        // 首页搜索用的是首页当前城市，不一定等于配置里的城市
        if (cityCode != null && !cityCode.isEmpty() && !landed.contains("city=" + cityCode)) {
            return true;
        }
        // 除 city/query 外还有别的筛选项（薪资、经验、学历……），UI 搜索带不上
        int queryStart = targetUrl.indexOf('?');
        if (queryStart < 0) {
            return false;
        }
        for (String param : targetUrl.substring(queryStart + 1).split("&")) {
            int eq = param.indexOf('=');
            String name = eq < 0 ? param : param.substring(0, eq);
            String value = eq < 0 ? "" : param.substring(eq + 1);
            if (value.isEmpty() || "city".equals(name) || "query".equals(name)) {
                continue;
            }
            return true;
        }
        return false;
    }

    private void navigateToJobList(String url) {
        navigateTo(url);
    }

    /**
     * 导航并重试一次。
     * <p>
     * Boss 页面自己会做客户端跳转，撞上时 Playwright 报 net::ERR_ABORTED；
     * 这类失败重试一次基本就过了，不该让整个投递任务因此中止。
     */
    private void navigateTo(String url) {
        // Boss 的 SPA 在网络不佳或被限流时，15 秒常常不够，之前实测连着两次都超时
        Page.NavigateOptions options = new Page.NavigateOptions()
                .setWaitUntil(com.microsoft.playwright.options.WaitUntilState.DOMCONTENTLOADED)
                .setTimeout(45_000);
        try {
            page.navigate(url, options);
        } catch (Exception first) {
            // 导航期间页面自己又跳了一次时，Playwright 会抛 "Object doesn't exist: request@/frame@"，
            // 但页面其实已经到位了。先看落地 URL，别白白重试一遍。
            if (landedOn(url)) {
                log.debug("导航报了失效对象异常但页面已到位，忽略：{}", first.getMessage());
                settleAfterNavigation();
                return;
            }
            log.warn("导航失败，1秒后重试一次：{} | {}", url, first.getMessage());
            PlaywrightUtil.sleep(1);
            try {
                page.navigate(url, options);
            } catch (Exception second) {
                if (!landedOn(url)) {
                    throw second;
                }
                log.debug("重试同样报失效对象异常但页面已到位，忽略：{}", second.getMessage());
            }
        }
        settleAfterNavigation();
    }

    /**
     * 判断页面是否已经落在目标地址上（只比较路径，查询参数会被 Boss 改写）。
     */
    private boolean landedOn(String targetUrl) {
        try {
            String current = page.url();
            if (current == null) {
                return false;
            }
            String targetPath = targetUrl.split("\\?")[0];
            return current.startsWith(targetPath);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 等页面真正稳定下来再继续。
     * <p>
     * DOMCONTENTLOADED 返回之后 Boss 还会自己做客户端跳转，此时 frame 被替换，
     * 后续任何 locator 调用都会报 "Object doesn't exist: frame@..."。
     */
    private void settleAfterNavigation() {
        waitForPageSettled();
    }

    /**
     * 等页面进入 domcontentloaded，最多等 {@value #LOAD_STATE_TIMEOUT} 毫秒。
     * <p>
     * 两个坑都踩过了：
     * 一是不能等 LOAD/NETWORKIDLE —— Boss 是 SPA + WebSocket 长连接，这两个状态可能永远不到；
     * 二是必须显式给超时 —— 不给超时就是无限期挂起，而"卡住"不是异常，
     * 外面包 try/catch 完全没用（实测把线程挂了两分钟以上还在等）。
     */
    private void waitForPageSettled() {
        try {
            page.waitForLoadState(com.microsoft.playwright.options.LoadState.DOMCONTENTLOADED,
                    new Page.WaitForLoadStateOptions().setTimeout(LOAD_STATE_TIMEOUT));
        } catch (Exception ignore) {
            // 等不到就算了，后面的 locator 调用自己有超时
        }
        PlaywrightUtil.sleep(2);
    }

    /**
     * 判断是不是 Playwright 的"对象已失效"异常。
     * <p>
     * 页面频繁增删 frame 时，Playwright Java 在派发事件时会引用到已经销毁的对象，
     * 抛 "Object doesn't exist: frame@..."。这个异常和当时在飞的那个调用没有因果关系，
     * 连接本身仍然可用，重试即可。
     */
    private static boolean isStaleObjectError(Throwable e) {
        String message = e.getMessage();
        if (message == null) {
            return false;
        }
        // 两类都是"页面在动"导致的瞬时异常，跟调用本身没有因果关系，重试就好：
        // - Object doesn't exist: frame@/request@  事件派发时引用到已销毁的对象
        // - Execution context was destroyed         求值期间页面发生了导航
        return message.contains("Object doesn't exist")
                || message.contains("Execution context was destroyed");
    }

    /**
     * 进入岗位列表并等列表渲染出来，整段带重试。
     * Boss 首页/列表页在登录态下会连着跳好几次，一次失败很正常。
     */
    private void openJobListWithRetry(String keyword, String targetUrl, String cityCode) {
        // 只重试一次：每次都要走导航(最长45秒×2) + 等列表(15秒×3)，
        // 试三轮的话一个关键词失败要耗掉好几分钟，界面上看着就是"卡住不动"
        RuntimeException last = null;
        for (int attempt = 1; attempt <= 2; attempt++) {
            // 一轮导航 + 等列表最坏有几分钟（45s×2 + 15s×3），不心跳会被看门狗误判成卡死
            if (playwrightManager != null) {
                playwrightManager.heartbeat("boss");
            }
            try {
                openJobList(keyword, targetUrl, cityCode);
                waitForJobList();
                return;
            } catch (RuntimeException e) {
                last = e;
                // 账号级封禁：不重试、不换关键词，直接往上抛。这是本轮最后一个请求。
                if (accountBlocked) {
                    throw e;
                }
                if (riskControlAbort) {
                    // 已经在验证页上：再重试一次等于再撞一次风控，直接抛给上层终止
                    throw e;
                }
                // 重试前再看一眼落地页：403 经常是"导航成功了、列表页换成了拦截页"，
                // 不检查就会在封禁页上再发一次导航（11-28 那 5 轮补刀就是这么来的）
                if (isAccountBlockedUrl(safeUrl())) {
                    abortOnAccountBlocked(keyword, safeUrl());
                }
                log.warn("【{}】进入岗位列表失败（第{}/2次）：{}", keyword, attempt,
                        e.getMessage() == null ? e.toString() : e.getMessage().split("\n")[0]);
                if (attempt < 2) {
                    PlaywrightUtil.sleep(3);
                }
            }
        }
        throw last;
    }

    /**
     * 统计当前列表里的岗位卡片数量，对失效对象异常做重试。
     */
    private int countJobCards() {
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                return page.locator(JOB_LIST_SELECTOR).count();
            } catch (Exception e) {
                if (!isStaleObjectError(e) || attempt == 3) {
                    if (isStaleObjectError(e)) {
                        log.warn("统计岗位数量始终失败，按 0 处理：{}", e.getMessage());
                        return 0;
                    }
                    throw e;
                }
                PlaywrightUtil.sleep(1);
            }
        }
        return 0;
    }

    /**
     * 等待岗位列表容器出现，带重试。
     * 页面在这期间可能还在跳转，一次失败不代表真的没有列表。
     */
    private void waitForJobList() {
        // Boss 改版频繁，推荐页和搜索结果页的容器类名不一样。
        // 用逗号把候选选择器拼成一个，让 Playwright 一次性等"任意一个先出现"，
        // 不要逐个 8 秒串行试 —— 那样一轮就要 48 秒，页面正常时也慢得像卡死。
        String containers = String.join(", ",
                "ul.rec-job-list",
                "ul.job-list-box",
                ".job-list-box",
                ".search-job-result",
                "li.job-card-box",
                "li.job-card-wrapper");

        for (int attempt = 1; attempt <= 3; attempt++) {
            if (playwrightManager != null) {
                playwrightManager.heartbeat("boss");
            }
            // 列表等不到，最常见的原因就是被弹到了安全验证页 —— 先识别再等，
            // 否则会白白耗掉 3×15 秒然后抛异常跳过整个关键词（任务看起来"自己停了"）
            //
            // 2026-11-28：403 必须在这一步就分流掉。它是账号级拦截，没有"等它过"的选项，
            // 混在下面的 waitForSliderVerify 里会一直等下去（日志刷"已等待 N 秒"），
            // 而每次重试都在给风控加证据。
            if (isAccountBlockedUrl(safeUrl())) {
                abortOnAccountBlocked("(等待列表)", safeUrl());
            }
            if (isSecurityVerifyUrl(safeUrl())) {
                log.warn("等待列表期间检测到安全验证页，转去等待验证：{}", safeUrl());
                waitForSliderVerify(page);
                if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
                    throw new IllegalStateException("用户取消投递");
                }
                // 验证通过后页面已经回到列表，继续按正常流程等一次
            }
            try {
                page.waitForSelector(containers,
                        new Page.WaitForSelectorOptions().setTimeout(15_000));
                log.info("岗位列表容器已出现（第{}次尝试）", attempt);
                return;
            } catch (Exception e) {
                log.warn("等待岗位列表失败（第{}/3次），当前页面: {}", attempt, safeUrl());
                settleAfterNavigation();
            }
        }
        dumpListPageStructure();
        throw new IllegalStateException("岗位列表始终未出现，当前页面: " + safeUrl());
    }

    private String safeUrl() {
        try {
            return page.url();
        } catch (Exception e) {
            return "(取不到URL)";
        }
    }

    /**
     * 列表容器一个都没命中时，把页面上的候选列表结构打出来，方便修选择器。
     */
    private void dumpListPageStructure() {
        try {
            Object info = page.evaluate("""
                    () => {
                      const uls = Array.from(document.querySelectorAll('ul,div'))
                        .filter(el => el.className && typeof el.className === 'string'
                                   && /job|list|rec/i.test(el.className))
                        .slice(0, 15)
                        .map(el => el.tagName.toLowerCase() + '.' + el.className.trim().replace(/\\s+/g, '.')
                                 + ' (children=' + el.childElementCount + ')');
                      return { title: document.title, url: location.href, candidates: uls };
                    }""");
            log.warn("列表页结构快照: {}", info);
        } catch (Exception e) {
            log.warn("抓取列表页结构失败: {}", e.getMessage());
        }
    }

    /**
     * 落地后检查是否被弹到风控/验证页，日志里能直接看出是哪一步触发的。
     */
    private void warnIfSecurityCheck(String keyword) {
        String url = page.url();
        if (url == null) {
            return;
        }
        // 403 账号封禁必须先判：它没有"完成验证"这条路，等下去只会一直空转
        if (isAccountBlockedUrl(url)) {
            abortOnAccountBlocked(keyword, url);
            return;
        }
        if (isSecurityVerifyUrl(url)) {
            log.warn("【{}】进入岗位列表时被跳转到验证页：{}", keyword, url);
            if (progressCallback != null) {
                progressCallback.accept("触发Boss安全校验，请手动完成验证", 0, 0);
            }
            waitForSliderVerify(page);
        }
    }

    /**
     * 命中账号级封禁：<b>置位并抛异常，让整轮立刻结束。</b>
     *
     * <p>这里刻意不用"返回 true/false 让调用方跳过关键词"的写法 —— 跳过就等于
     * 换一个关键词继续发请求，而账号此刻是被站点拒绝的状态，每多发一条都在加深标记。
     * 抛异常是唯一能穿透 <pre>postJobByCity</pre> 里那几层
     * {@code catch (Exception)} 并终止整轮的方式（各层已按
     * {@link #accountBlocked} 做了透传判断）。</p>
     */
    private void abortOnAccountBlocked(String keyword, String url) {
        accountBlocked = true;
        accountBlockedUrl = url == null ? "" : url;
        // 顺手把站点给的解封时刻读出来，供上层按真实时间记冷却（读不到就保持 0，回落 8 小时）
        accountBlockedUntil = parseRestoreTimeFromBlockPage();
        String shortUrl = url == null ? "?" : url.replaceAll("\\?.*", "");
        log.error("【{}】命中Boss账号级封禁（403），立即停止整轮，不再换关键词重试：{}", keyword, shortUrl);
        if (accountBlockedUntil > 0) {
            log.warn("站点页面给出的解封时间：{}（冷却将按此设置，而非固定 8 小时）",
                    java.time.LocalDateTime.ofInstant(
                            java.time.Instant.ofEpochMilli(accountBlockedUntil), ZoneId.systemDefault()));
        }
        if (progressCallback != null) {
            progressCallback.accept("Boss账号已被限制访问（403），本次任务立即停止，请勿重启重试", 0, 0);
        }
        throw new IllegalStateException("Boss账号级封禁（403），立即停止：" + shortUrl);
    }

    /**
     * 从 403 拦截页读取站点给出的解封时刻。
     *
     * <p>页面原文形如：</p>
     * <pre>您的账户存在异常行为，已暂时被限制访问！
     * 将于 2026-12-01 16:59 恢复正常</pre>
     *
     * <p>用宽松正则匹配（全角/半角冒号、多余空格都容错），解析失败一律返回 0，
     * 由调用方回落到默认冷却时长 —— 宁可多等，不能因为页面改版就把冷却写没了。</p>
     *
     * @return 解封时刻的 epoch 毫秒；解析不到返回 0
     */
    private long parseRestoreTimeFromBlockPage() {
        try {
            if (page == null) {
                return 0L;
            }
            String text = page.locator("body").innerText();
            if (text == null || text.isEmpty()) {
                return 0L;
            }
            Matcher m = Pattern.compile(
                    "将于\\s*(\\d{4})-(\\d{1,2})-(\\d{1,2})\\s+(\\d{1,2})[:：](\\d{2})\\s*恢复")
                    .matcher(text);
            if (!m.find()) {
                return 0L;
            }
            LocalDateTime until = LocalDateTime.of(
                    Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)),
                    Integer.parseInt(m.group(4)), Integer.parseInt(m.group(5)));
            long epochMs = until.atZone(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli();
            // 站点给的时间应当在未来；若明显是过去（页面残留/时区错乱），不采信
            return epochMs > System.currentTimeMillis() ? epochMs : 0L;
        } catch (Exception e) {
            log.debug("解析 403 页面解封时间失败（回落默认冷却）：{}", e.getMessage());
            return 0L;
        }
    }

    /**
     * 判断异常是否属于"页面/浏览器级故障"——这类错误继续点同一个页面只会连环报错，
     * 而普通业务异常（元素没找到、超时）应该跳过当前岗位就能继续。
     */
    private boolean isPageBrokenError(Throwable error) {
        Throwable cur = error;
        while (cur != null) {
            String name = cur.getClass().getSimpleName();
            String msg = cur.getMessage() == null ? "" : cur.getMessage();
            if (name.contains("TargetClosed")
                    || msg.contains("Target page, context or browser has been closed")
                    || msg.contains("has been closed")
                    || msg.contains("Browser has been closed")
                    || msg.contains("Connection closed")) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    /** 只取异常首行；Playwright 的异常带几十行 Call log，整条打出来会把日志刷爆 */
    private static String firstLine(String msg) {
        if (msg == null) return "";
        int nl = msg.indexOf('\n');
        return nl < 0 ? msg : msg.substring(0, nl).trim();
    }

    /**
     * 这个岗位是否可以凭库内记录直接判定为"已沟通过"、从而跳过打开详情页。
     *
     * <p>三个不跳过的例外，都是宁可多花几秒也不能误判的：
     * <ul>
     *   <li><b>开了重复沟通</b>：用户就是要对已沟通的 HR 再发一条消息，跳过等于把功能关掉；</li>
     *   <li><b>集合为空</b>：说明加载失败或首次使用，退化为原流程；</li>
     *   <li><b>拿不到 encryptId</b>：没有稳定标识就不能断言"这个岗位聊过"。</li>
     * </ul>
     */
    private boolean shouldSkipAsAlreadyChat(Job job) {
        if (Boolean.TRUE.equals(config.getAllowRepeatChat())) {
            return false;
        }
        if (chattedEncryptIds == null || chattedEncryptIds.isEmpty() || job == null) {
            return false;
        }
        String id = job.getEncryptId();
        return id != null && !id.isBlank() && chattedEncryptIds.contains(id);
    }

    /** 把刚沟通成功的岗位记进集合，供同一轮后续关键词跳过 */
    private void rememberChatted(Job job) {
        if (job != null && chattedEncryptIds != null) {
            String id = job.getEncryptId();
            if (id != null && !id.isBlank()) {
                chattedEncryptIds.add(id);
            }
        }
    }

    /**
     * 备注：目前Boss无法通过新标签页打开立即沟通按钮，所以只能点击更多详情，然后从更多详情里打开聊天按钮
     */
    @SneakyThrows
    private boolean resumeSubmission(String keyword, Job job) {
        // 每次进入先复位，只有真的命中"已沟通"分支才会置 true
        lastSkipWasAlreadyChat = false;
        // 若收到停止指令，直接短路返回
        if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
            log.info("停止指令已触发，跳过投递 | 公司：{} | 岗位：{}", job.getCompanyName(), job.getJobName());
            return false;
        }
        // 调试模式：仅遍历不投递
        if (Boolean.TRUE.equals(config.getDebugger())) {
            log.info("调试模式：仅遍历岗位，不投递 | 公司：{} | 岗位：{}", job.getCompanyName(), job.getJobName());
            return false;
        }

        // 1. 查找"查看更多信息"按钮（必须存在且新开页）
        Locator moreInfoBtn = page.locator("a.more-job-btn");
        if (moreInfoBtn.count() == 0) {
            log.warn("未找到\"查看更多信息\"按钮，跳过...");
            return false;
        }
        // 强制用js新开tab
        String href = moreInfoBtn.first().getAttribute("href");
        if (href == null || !href.startsWith("/job_detail/")) {
            log.warn("未获取到岗位详情链接，跳过...");
            return false;
        }
        String detailUrl = "https://www.zhipin.com" + href;
        // 岗位身份，供本方法内所有日志与弹窗判定共用。
        // 2026-12-06：12-04 那 91 条日志只有一句状态描述、没有公司/岗位/ID，
        // 事后完全无法定位是哪条岗位 —— 这个上下文必须每条日志都带。
        String jobContext = "公司：" + job.getCompanyName()
                + " | 岗位：" + job.getJobName()
                + " | encryptId：" + job.getEncryptId();
        // 2. 在新窗口打开详情页
        Page detailPage = page.context().newPage();
        try (BossChatNavigator navigator = new BossChatNavigator(detailPage, jobContext)) {
            detailPage.navigate(detailUrl);
            // 2026-12-06：详情页停留从固定 1 秒改为 3-8 秒随机。
            // 原来 navigate 完 1 秒就点按钮，"打开详情→立即点击"的阅读时长恒为 0，
            // 本身就是脚本特征；同时 1 秒常常读到按钮的旧文案（2026-12-06 采样：
            // 打开后 51-68ms 读到「立即沟通」，之后是否翻转成「继续沟通」来不及观察）。
            dwellOnDetailPage();
            // 2026-12-06 采样基准：后面所有耗时都以"详情页打开"为起点。
            long detailOpenedAt = System.currentTimeMillis();

            // 详情页打开后先看有没有配额提示：Boss 达到当日沟通上限时，
            // 会在详情页/沟通入口处弹"今日沟通次数已达上限"之类的提示，
            // 此时继续点「立即沟通」全是无效请求，应当直接收尾整轮任务。
            if (checkDailyLimit(detailPage)) {
                try { detailPage.close(); } catch (Exception ignore) {}
                return false;
            }
            // 2026-12-06 P1-1：每 10 个岗位用站点的「今日已与 M 位BOSS沟通」
            // 与库内计数对一次账，偏差过大就停下（不再让日额度安全网形同虚设）。
            probeQuotaBaseline(detailPage);

            // 3. 根据开关选择是否允许对已沟通过的Boss再次发送消息
            Locator chatBtn = detailPage.locator("a.btn-startchat, a.op-btn-chat");
            boolean foundChatBtn = false;
            boolean repeatChat = false;
            String repeatMessage = null;
            // 按钮文案稳定判定用（见下方轮询说明）
            String previousButtonText = null;
            String stableButtonText = null;
            for (int i = 0; i < 8; i++) {
                if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
                    log.info("停止指令已触发，结束查找聊天按钮 | 公司：{} | 岗位：{}", job.getCompanyName(), job.getJobName());
                    try { detailPage.close(); } catch (Exception ignore) {}
                    return false;
                }
                String buttonText = null;
                if (chatBtn.count() > 0) {
                    buttonText = chatBtn.first().textContent();
                    // 2026-12-06 采样：记录每次轮询读到的原始文案，用来确认按钮是否
                    // 先渲染「立即沟通」、加载完才翻转成「继续沟通」。只读，不影响分支。
                    log.debug("[采样] 按钮轮询 #{} | 距打开详情页 {}ms | {}",
                            i + 1, System.currentTimeMillis() - detailOpenedAt,
                            sampleButtonState(chatBtn.first()));
                }
                // ===== 2026-12-06 P0-3：文案要"连续两次读到同一个值"才算稳定 =====
                // 2026-12-06 采样实测：详情页打开后 51-68ms 读到的是「立即沟通」，
                // 而页面完全加载后，已沟通过的岗位显示的是「继续沟通」。
                // 旧实现"首次读到就 break"，于是在拿到旧文案的那一刻就把已沟通岗位
                // 当成未沟通去点了 —— 既产生无效点击，也让"按钮文案"这条判据看起来像失效。
                String normalized = buttonText == null ? null : buttonText.replaceAll("\\s+", "");
                boolean stable = normalized != null && normalized.equals(previousButtonText);
                previousButtonText = normalized;
                if (stable) {
                    stableButtonText = normalized;
                    break;
                }
                PlaywrightUtil.sleep(1);
            }
            // 兜底：8 次轮询都没读到连续两次相同（页面一直在变），用最后读到的值判定，
            // 但只用来"跳过"，绝不用来"点击"——避免拿未确定的文案去投递。
            if (stableButtonText == null) {
                if (previousButtonText != null
                        && (previousButtonText.contains("继续沟通")
                            || previousButtonText.contains("已沟通过")
                            || previousButtonText.contains("已沟通")
                            || previousButtonText.contains("已投递"))) {
                    stableButtonText = previousButtonText;
                }
            }
            if (stableButtonText != null) {
                if (stableButtonText.contains("继续沟通")
                        && !Boolean.TRUE.equals(config.getAllowRepeatChat())) {
                    log.info("已关闭重复沟通，跳过已沟通Boss | 公司：{} | 岗位：{}", job.getCompanyName(), job.getJobName());
                    // 交给调用方统计"连续已沟通"，用于提前结束已经投完的关键词
                    lastSkipWasAlreadyChat = true;
                    try { detailPage.close(); } catch (Exception ignore) {}
                    return false;
                }
                // 「已沟通过 / 已沟通 / 继续沟通（开关已关）」这类文案都表示沟通过，
                // 一并按"已沟通"跳过。原来只认"继续沟通"三个字，其它写法会漏进
                // foundChatBtn=false 的路径，最后被当成"未找到沟通按钮 → 疑似日上限"，
                // 既误报配额、又不计入连续已沟通（关键词永远判定不了"已投完"）。
                if (stableButtonText.contains("已沟通过")
                        || stableButtonText.contains("已沟通")
                        || stableButtonText.contains("已投递")) {
                    log.info("详情页按钮显示【{}】，该 BOSS 此前已沟通过，跳过 | 公司：{} | 岗位：{}",
                            stableButtonText, job.getCompanyName(), job.getJobName());
                    lastSkipWasAlreadyChat = true;
                    try { detailPage.close(); } catch (Exception ignore) {}
                    return false;
                }
                if (stableButtonText.contains("立即沟通")
                        || (stableButtonText.contains("继续沟通") && Boolean.TRUE.equals(config.getAllowRepeatChat()))) {
                    foundChatBtn = true;
                    repeatChat = stableButtonText.contains("继续沟通");
                }
            }
            if (!foundChatBtn) {
                // 沟通按钮消失常常就是"今日已达上限"的表现：Boss 会把按钮换成
                // "今日沟通次数已达上限"的提示。先确认，是配额就结束整轮任务。
                if (checkDailyLimit(detailPage)) {
                    log.warn("未找到沟通按钮，且详情页提示今日已达上限，结束本轮投递 | 岗位：{}", job.getJobName());
                    try { detailPage.close(); } catch (Exception ignore) {}
                    return false;
                }
                log.warn("未找到可用的沟通按钮，跳过岗位: {}", job.getJobName());
                // 关闭详情页
                try {
                    detailPage.close();
                } catch (Exception ignore) {
                }
                return false;
            }
            if (repeatChat) {
                // 重复沟通：文案列表为空也只是"不发消息"，不再跳过岗位。
                // 以前这里 return false 会让"允许重复沟通 + 没配文案"等于全部跳过，
                // 和不发消息的新策略冲突。
                repeatMessage = config.randomRepeatChatMessage();
                if (repeatMessage == null) {
                    log.info("重复沟通文案未配置，该岗位只建立沟通、不发送消息：{}", job.getJobName());
                }
            }
            log.info("[沟通] 即将点击 | {} | 距打开详情页 {}ms | repeatChat={} | allowRepeat={} | url={}",
                    jobContext, System.currentTimeMillis() - detailOpenedAt, repeatChat,
                    Boolean.TRUE.equals(config.getAllowRepeatChat()), detailUrl);
            BossChatNavigator.OpenResult openResult = navigator.open(chatBtn.first(), repeatChat,
                    Boolean.TRUE.equals(config.getAllowRepeatChat()), shouldStopCallback, 20_000);
            BossChatNavigator.Chat chat = openResult.chat();
            if (chat == null) {
                // 明确"此前已沟通过"：这不是故障，是本该跳过的岗位。
                // 置上标记让上层走"连续已沟通"计数，否则这类岗位会被当成普通失败，
                // 关键词永远不会判定"已投完"。这条路径不记账（本次没发出）。
                if (openResult.alreadyChat()) {
                    lastSkipWasAlreadyChat = true;
                    log.info("该 BOSS 此前已沟通过，跳过本岗位 | {} | 证据：{}", jobContext, openResult.evidence());
                    try { detailPage.close(); } catch (Exception ignore) {}
                    return false;
                }
                // ===== 2026-12-06 P0-2：点击即记账 =====
                // 投递不可逆。只要点击已生效，消息就已经发出去了；"没等到聊天页"只说明
                // 我们没法继续发自定义文案，不代表"没投出去"。12-04 的 91 次就是在这里
                // 被整段丢弃的（手机 110+、库里 12）。
                if (openResult.sent()) {
                    // 唯一需要反悔的情况：没进聊天页、且页面提示今日已达上限——
                    // 那说明点「立即沟通」被站点拦下了，本次实际没发出，不能记假账。
                    if (openResult.unconfirmed()
                            && (checkDailyLimit(detailPage) || hasDailyLimitSignal(detailPage))) {
                        log.warn("未进入聊天页且提示今日已达上限，判定本次未发出、不记账 | {}", jobContext);
                        try { detailPage.close(); } catch (Exception ignore) {}
                        return false;
                    }
                    boolean recorded = recordDelivery(job, detailUrl, repeatChat, "点击已生效");
                    log.warn("已点击沟通入口但未进入聊天页，按投递成功记账（不再丢弃）"
                                    + " | {} | 结果={} | 记账={} | 证据：{}",
                            jobContext, openResult.outcome(), recorded, openResult.evidence());
                    try { detailPage.close(); } catch (Exception ignore) {}
                    return recorded;
                }
                // 未执行点击（停止指令等）
                log.info("未执行点击，跳过本岗位 | {} | 结果={} | 证据：{}",
                        jobContext, openResult.outcome(), openResult.evidence());
                checkDailyLimit(detailPage);
                try { detailPage.close(); } catch (Exception ignore) {}
                return false;
            }
            detailPage = chat.page();
            repeatChat = chat.repeat();
            // 重复沟通状态由岗位按钮决定，通知框本身不代表旧会话。
            if (repeatChat && repeatMessage == null) {
                repeatMessage = config.randomRepeatChatMessage();
            }
            Locator inputLocator = chat.input();

            // 进入聊天页后再确认一次：部分账号是在"建立第 N 个会话"时被卡住的
            if (checkDailyLimit(detailPage) || hasDailyLimitSignal(detailPage)) {
                log.warn("聊天页出现今日上限提示，结束本轮投递 | 岗位：{}", job.getJobName());
                dailyLimitReached = true;
                try { detailPage.close(); } catch (Exception ignore) {}
                return false;
            }

            // 5. 招呼语：say_hi 为空 = 不发任何文字，只靠点「立即沟通」建立沟通。
            // 这里不再兜底默认文案：以前为空时会自动填一句
            // "您好，我对这个岗位很感兴趣，方便聊聊吗？"，等于所有岗位发同一句，
            // 既容易被识别成模板群发，也不是用户想要的（用户明确要求不发东西）。
            String message = repeatChat ? repeatMessage : config.getSayHi();
            boolean wantSend = isValidString(message);

            // 必须先判页面还活着：Boss 的轻量聊天窗会在这期间被站点自己关掉，
            // 此时直接 click 就抛 TargetClosedError，一路冒泡成"整个关键词失败"。
            if (detailPage.isClosed()) {
                log.warn("聊天页在发送前已被关闭，跳过本岗位 | 公司：{} | 岗位：{}",
                        job.getCompanyName(), job.getJobName());
                return false;
            }

            boolean sendSuccess = false;
            if (!wantSend) {
                // 不发消息模式：点「立即沟通」已经把会话建立起来了，
                // 后面的"点输入框 → 填文案 → 点发送"三步全部跳过，直接算投递成功。
                // 好处是每岗位少 3 次交互、少 2 秒左右，也彻底消除"输入框点不到"这类失败。
                log.info("未配置打招呼语，仅建立沟通、不发送消息 | 公司：{} | 岗位：{}",
                        job.getCompanyName(), job.getJobName());
                sendSuccess = true;
            } else {
                // 6. 输入打招呼语
                Locator input = inputLocator.first();
                // 这里必须显式给超时：不传的话走 page.setDefaultTimeout(30s)，
                // 聊天页没就绪时会干等 30 秒才抛（120 次/轮的"卡住"多数耗在这种空等上）。
                // 用 force 是因为输入框偶尔被工具栏/浮层压住，正常点击会等可点性检查到超时。
                try {
                    input.click(new Locator.ClickOptions().setTimeout(INPUT_CLICK_TIMEOUT_MS));
                } catch (Exception clickErr) {
                    log.warn("输入框常规点击失败，改用 force 点击 | 岗位：{} | 原因：{}",
                            job.getJobName(), firstLine(clickErr.getMessage()));
                    input.click(new Locator.ClickOptions().setTimeout(INPUT_CLICK_TIMEOUT_MS).setForce(true));
                }
                Object tagObj = input.evaluate("el => el.tagName.toLowerCase()");
                if (tagObj instanceof String && ((String) tagObj).equals("textarea")) {
                    input.fill(message);
                } else {
                    // 对 contenteditable 节点写入文本并派发 input 事件
                    input.evaluate("(el, msg) => { el.innerText = msg; el.dispatchEvent(new Event('input')); }", message);
                }

                // 7. 点击发送按钮（div.send-message 或 button.btn-send）
                Locator sendText = detailPage.locator("div.send-message, button[type='send'].btn-send, button.btn-send");
                if (sendText.count() > 0) {
                    // 同样显式给超时：默认 30 秒空等在"卡住"里占比很高
                    try {
                        sendText.first().click(new Locator.ClickOptions().setTimeout(SEND_CLICK_TIMEOUT_MS));
                        PlaywrightUtil.sleep(1);
                        sendSuccess = true;
                    } catch (Exception sendErr) {
                        log.warn("发送按钮点击失败，跳过本岗位 | 岗位：{} | 原因：{}",
                                job.getJobName(), firstLine(sendErr.getMessage()));
                    }
                } else {
                    log.warn("未找到发送按钮，自动跳过！岗位：{}", job.getJobName());
                }
            }

            // 8. 简历发送功能已移除：这里只打招呼，不再发图片简历 / 附件简历

            if (wantSend) {
                log.info("投递完成 | 公司：{} | 岗位：{} | 薪资：{} | 招呼语：{}", job.getCompanyName(), job.getJobName(), job.getSalary(), message);
            } else {
                log.info("投递完成（未发消息） | 公司：{} | 岗位：{} | 薪资：{}", job.getCompanyName(), job.getJobName(), job.getSalary());
            }

            // 9. 关闭新打开的详情页
            try {
                detailPage.close();
            } catch (Exception ignore) {
            }
            PlaywrightUtil.sleep(1);

            // 10. 更新数据库投递状态 & 成功投递加入结果
            if (sendSuccess) {
                // 记账逻辑抽到 recordDelivery：另一条路径（点击已生效但没进聊天页）
                // 也要记同一笔账，不能两处各写一遍（2026-12-06 P0-2）。
                recordDelivery(job, detailUrl, repeatChat, "已进入聊天页");
                resultList.add(job);
            } else {
                // 若发生发送失败，也进行状态更新（不覆盖已投递/重复沟通，见 BossService）
                String encryptId = extractEncryptId(detailUrl);
                if (encryptId == null || encryptId.isBlank()) {
                    encryptId = job.getEncryptId();
                }
                String encryptUserId = encryptId != null ? encryptIdToUserId.get(encryptId) : null;
                if (encryptId != null) {
                    try {
                        // 失败状态不会覆盖「已投递 / 重复沟通」，见 BossService#doUpdateDeliveryStatus
                        int affected = bossService.updateDeliveryStatus(encryptId, encryptUserId, "投递失败");
                        log.warn("投递失败 | 公司：{} | 岗位：{} | encryptId：{} | encryptUserId：{} | 影响行数：{}",
                                job.getCompanyName(), job.getJobName(), encryptId, encryptUserId, affected);
                    } catch (Exception e) {
                        log.warn("更新投递状态为投递失败异常：{}", e.getMessage());
                    }
                }
            }
            // 真的发送失败才计入"连续失败"：连续多次通常意味着已被限流，需要退避冷一下。
            // 成功计数在调用方（postJobByCity）里做，避免重复累加。
            if (!sendSuccess) {
                riskGuard.onFailure(() -> shouldStopCallback != null
                        && Boolean.TRUE.equals(shouldStopCallback.get()));
            }
            return sendSuccess;
        }
    }

    

    /**
     * 注册页面响应监听：拦截 /wapi/zpgeek/job/detail.json 请求并解析写库
     */
    private void attachJobDetailResponseListener() {
        if (page == null) return;
        page.onResponse(resp -> {
            try {
                String url = resp.url();
                if (url == null) return;
                // 仅处理 Boss 岗位详情接口（GET）
                if (url.contains("/wapi/zpgeek/job/detail.json") &&
                        "GET".equalsIgnoreCase(resp.request().method())) {
                    // 回调线程不能同步读 body（会死锁），这里只排队
                    responseBodyExecutor.execute(() -> handleJobDetailResponse(resp));
                }
            } catch (Throwable e) {
                log.debug("监听岗位详情响应处理异常：{}", e.getMessage());
            }
        });
    }


    /**
     * 追加保存原始 JSON 到 target/job.txt
     */
    private void appendRawJson(String body) {
        try {
            java.io.File dir = new java.io.File("target");
            if (!dir.exists()) dir.mkdirs();
            java.io.File file = new java.io.File(dir, "job.txt");
            // ===== 2026-12-06 P2：加时间戳 + 按 encryptId 当日去重 =====
            // 原来 1115 条记录没有任何时间信息，同一岗位最多被写入 28 遍，
            // 事后既无法把日志和记录对上，也看不出重复。
            // 时间戳单独写一行 "# " 注释，JSON 行保持原样 —— 现有解析脚本
            // 都是"跳过不以 { 开头的行"，读法不受影响。
            String encryptId = extractRawJsonEncryptId(body);
            String today = java.time.LocalDate.now().toString();
            if (encryptId != null && !encryptId.isBlank()) {
                if (!rawJsonWrittenKeys.add(today + "|" + encryptId)) {
                    return; // 今天已经写过这个岗位的详情，跳过
                }
            }
            try (java.io.FileWriter fw = new java.io.FileWriter(file, true)) {
                fw.write("# " + java.time.LocalDateTime.now()
                        + " | encryptId=" + (encryptId == null ? "?" : encryptId));
                fw.write(System.lineSeparator());
                fw.write(body);
                fw.write(System.lineSeparator());
                fw.write("\n");
            }
        } catch (Exception e) {
            log.debug("写入 target/job.txt 失败：{}", e.getMessage());
        }
    }

    /**
     * job.txt 当日已写过的岗位键（P2 去重用）；进程内缓存，重启后重新计数。
     * <p>用并发集合：写入有两个来源 —— 点击卡片的主线程，以及详情响应监听线程
     * （{@code responseBodyExecutor}），普通 HashSet 并发 add 会丢键或损坏。</p>
     */
    private final java.util.Set<String> rawJsonWrittenKeys =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** 从详情接口响应里取第一个 encryptId（通常是 jobInfo.encryptId）。 */
    private String extractRawJsonEncryptId(String body) {
        if (body == null || body.isEmpty()) return null;
        java.util.regex.Matcher matcher = RAW_ENCRYPT_ID_PATTERN.matcher(body);
        return matcher.find() ? matcher.group(1) : null;
    }

    private static final java.util.regex.Pattern RAW_ENCRYPT_ID_PATTERN =
            java.util.regex.Pattern.compile("\"encryptId\"\\s*:\\s*\"([^\"]+)\"");

    /**
     * 2026-12-06 P0-2：把"消息已发出"这一事实落库。
     *
     * <p>抽成独立方法是因为现在有<b>两条</b>路径都要记账：正常进入聊天页，
     * 以及"点击已生效但没等到聊天页"。后者旧实现直接 {@code return false}，
     * 正是 12-04 漏记 91 条（手机 110+、库里 12）的根因。</p>
     *
     * @param source 哪条路径记的账，写进日志方便事后核对
     * @return 是否成功落库
     */
    private boolean recordDelivery(Job job, String detailUrl, boolean repeatChat, String source) {
        String encryptId = extractEncryptId(detailUrl);
        // 详情页 URL 提取失败时退到列表阶段拿到的 encryptId（detail.json 里的同一个值）。
        if (encryptId == null || encryptId.isBlank()) {
            encryptId = job.getEncryptId();
        }
        if (encryptId == null || encryptId.isBlank()) {
            log.warn("投递已发出但拿不到岗位 ID，无法落库 | 公司：{} | 岗位：{} | detailUrl：{} | 来源：{}",
                    job.getCompanyName(), job.getJobName(), detailUrl, source);
            return false;
        }
        String encryptUserId = encryptIdToUserId.get(encryptId);
        // 重复沟通必须和首次沟通分成两种状态：dailyQuotaReached() 只认「已投递」，
        // 若重复沟通也写这个值，一天里对被重复骚扰的 HR 也会把 150 的额度吃掉
        // （11-30 实测：119 次沟通全部是重复沟通，额度被整段吃空）。
        String targetStatus = repeatChat ? DELIVERY_STATUS_REPEAT : DELIVERY_STATUS_DELIVERED;
        try {
            int affected = bossService.updateDeliveryStatus(encryptId, encryptUserId, targetStatus);
            log.info("{} | 来源：{} | 公司：{} | 岗位：{} | encryptId：{} | encryptUserId：{}",
                    repeatChat ? "重复沟通成功（不占日额度）" : "投递成功",
                    source, job.getCompanyName(), job.getJobName(), encryptId, encryptUserId);
            if (affected == 0) {
                // 招呼已经发出去了，但库里没有这条岗位（detail.json 没回写 / 接口超时）。
                // 补一条最小记录，保证今日数量、累计数量和日额度都不缺行。
                log.warn("投递成功但库内无对应岗位记录（UPDATE 影响 0 行），改走兜底补录"
                                + " | 公司：{} | 岗位：{} | encryptId：{}",
                        job.getCompanyName(), job.getJobName(), encryptId);
                bossService.insertDeliveredJobIfAbsent(encryptId, encryptUserId, targetStatus,
                        job.getCompanyName(), job.getJobName(), job.getSalary());
            }
            deliveryTimestamps.add(System.currentTimeMillis());
            return true;
        } catch (Exception e) {
            log.warn("更新投递状态为{}失败：{}", targetStatus, e.getMessage());
            return false;
        }
    }

    /**
     * 详情页停留：3-8 秒随机（debugger 模式 1 秒，方便调试）。
     *
     * <p>原来固定 {@code sleep(1)}：打开详情页 1 秒就点按钮，"阅读时长"恒为 0，
     * 是清晰的脚本特征；而且 1 秒常常读到按钮的旧文案（2026-12-06 采样：
     * 详情页打开 51-68ms 时读到的是「立即沟通」）。</p>
     */
    private void dwellOnDetailPage() {
        int seconds = Boolean.TRUE.equals(config.getDebugger())
                ? 1 : ThreadLocalRandom.current().nextInt(3, 9);
        PlaywrightUtil.sleep(seconds);
    }

    /**
     * 从详情页 URL 中提取 encrypt_id
     */
    private String extractEncryptId(String detailUrl) {
        try {
            if (detailUrl == null) return null;
            String key = "/job_detail/";
            int idx = detailUrl.indexOf(key);
            if (idx < 0) return null;
            int start = idx + key.length();
            int end = detailUrl.indexOf(".html", start);
            if (end < 0) end = detailUrl.length();
            return detailUrl.substring(start, end);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 2026-12-06 采样用：只读一次按钮的文案 / class / href，不参与任何判定。
     * <p>存在的目的只有一个——确认详情页按钮是否先渲染「立即沟通」、
     * 等异步数据回来才翻转成「继续沟通」。旧逻辑首次读到「立即沟通」就 break，
     * 如果翻转发生在这之后，就会把"已沟通"的岗位当成"未沟通"点下去。</p>
     */
    private String sampleButtonState(Locator button) {
        try {
            Object state = button.evaluate("""
                    (el) => {
                      const text = ((el.innerText || el.textContent || '').replace(/\\s+/g, ' ')).trim();
                      const href = el.getAttribute('href') || '';
                      return '文案「' + text + '」 class=' + String(el.className || '')
                             + (href ? ' href=' + href : '');
                    }
                    """);
            return String.valueOf(state);
        } catch (Exception e) {
            return "读取按钮失败(" + e.getMessage() + ")";
        }
    }

    /**
     * 是否是一个"真的有内容"的字符串。
     * <p>必须按 trim 后判空：配置里填成 "  " 这种纯空白时，旧实现会认为"有值"，
     * 于是走 fill("  ") → 发送按钮保持禁用 → 整批岗位全部投递失败。
     * 现在空白一律当"没配"，走"不发消息"分支。</p>
     */
    public boolean isValidString(String str) {
        return str != null && !str.trim().isEmpty();
    }

    /** 在独立线程里读详情接口 body：保存原始 JSON + 记录 encryptId→encryptUserId 映射 */
    private void handleJobDetailResponse(Response resp) {
        try {
            String body;
            try {
                body = resp.text();
            } catch (Throwable ignore) {
                return;
            }
            if (body == null || body.isEmpty()) {
                return;
            }

            // 保存原始 JSON 到 target/job.txt
            appendRawJson(body);

            // 仅记录映射与原始 JSON；入库逻辑已移动到点击卡片时
            JSONObject root = new JSONObject(body);
            JSONObject zpData = root.optJSONObject("zpData");
            if (zpData == null) {
                return;
            }
            JSONObject jobInfo = zpData.optJSONObject("jobInfo");
            if (jobInfo == null) {
                return;
            }
            String encryptId = jobInfo.optString("encryptId", null);
            String encryptUserId = jobInfo.optString("encryptUserId", null);
            if (encryptId != null && encryptUserId != null) {
                encryptIdToUserId.put(encryptId, encryptUserId);
            }
        } catch (Throwable e) {
            log.debug("处理 Boss 岗位详情响应失败: {}", e.getMessage());
        }
    }

    /**
     * 检查岗位薪资是否符合预期
     *
     * @return boolean
     * true 不符合预期
     * false 符合预期
     * 期望的最低薪资如果比岗位最高薪资还小，则不符合（薪资给的太少）
     * 期望的最高薪资如果比岗位最低薪资还小，则不符合(要求太高满足不了)
     */
    private boolean isSalaryNotExpected(String salary) {
        try {
            // 1. 如果没有期望薪资范围，直接返回 false，表示"薪资并非不符合预期"
            List<Integer> expectedSalary = config.getExpectedSalary();
            if (!hasExpectedSalary(expectedSalary)) {
                return false;
            }

            // 2. 清理薪资文本（比如去掉 "·15薪"）
            salary = removeYearBonusText(salary);

            // 3. 如果薪资格式不符合预期（如缺少 "K" / "k"），直接返回 true，表示"薪资不符合预期"
            if (!isSalaryInExpectedFormat(salary)) {
                return true;
            }

            // 4. 进一步清理薪资文本，比如去除 "K"、"k"、"·" 等
            salary = cleanSalaryText(salary);

            // 5. 判断是 "月薪" 还是 "日薪"
            String jobType = detectJobType(salary);
            salary = removeDayUnitIfNeeded(salary); // 如果是按天，则去除 "元/天"

            // 6. 解析薪资范围并检查是否超出预期
            Integer[] jobSalaryRange = parseSalaryRange(salary);
            return isSalaryOutOfRange(jobSalaryRange,
                    getMinimumSalary(expectedSalary),
                    getMaximumSalary(expectedSalary),
                    jobType);

        } catch (Exception e) {
            log.error("岗位薪资获取异常！薪资文本【{}】,异常信息【{}】", salary, e.getMessage(), e);
            // 出错时，您可根据业务需求决定返回 true 或 false
            // 这里假设出错时无法判断，视为不满足预期 => 返回 true
            return true;
        }
    }

    /**
     * 是否存在有效的期望薪资范围
     */
    private boolean hasExpectedSalary(List<Integer> expectedSalary) {
        return expectedSalary != null && !expectedSalary.isEmpty();
    }

    /**
     * 去掉年终奖信息，如 "·15薪"、"·13薪"。
     */
    private String removeYearBonusText(String salary) {
        if (salary.contains("薪")) {
            // 使用正则去除 "·任意数字薪"
            return salary.replaceAll("·\\d+薪", "");
        }
        return salary;
    }

    /**
     * 判断是否是按天计薪，如发现 "元/天" 则认为是日薪
     */
    private String detectJobType(String salary) {
        if (salary.contains("元/天")) {
            return "day";
        }
        return "mouth";
    }

    /**
     * 如果是日薪，则去除 "元/天"
     */
    private String removeDayUnitIfNeeded(String salary) {
        if (salary.contains("元/天")) {
            return salary.replaceAll("元/天", "");
        }
        return salary;
    }

    private Integer getMinimumSalary(List<Integer> expectedSalary) {
        return expectedSalary != null && !expectedSalary.isEmpty() ? expectedSalary.get(0) : null;
    }

    private Integer getMaximumSalary(List<Integer> expectedSalary) {
        return expectedSalary != null && expectedSalary.size() > 1 ? expectedSalary.get(1) : null;
    }

    private boolean isSalaryInExpectedFormat(String salaryText) {
        return salaryText.contains("K") || salaryText.contains("k") || salaryText.contains("元/天");
    }

    private String cleanSalaryText(String salaryText) {
        salaryText = salaryText.replace("K", "").replace("k", "");
        int dotIndex = salaryText.indexOf('·');
        if (dotIndex != -1) {
            salaryText = salaryText.substring(0, dotIndex);
        }
        return salaryText;
    }

    /**
     * 薪资上限兜底倍数：岗位薪资上限超过"期望上限 × 这个倍数"就跳过。
     * <p><b>2026-11-27 新增，与猎聘、智联统一。</b>Boss 原来的判定是
     * {@code jobSalary[1] > maxSalary} —— 一点余量都没有，配 10-25K 时
     * 「Agent开发工程师 30-60K」「大模型算法工程师（多模态）35-60K」直接被判掉，
     * 而那些正是该投的岗。放到 2 倍（50K）之后仍能挡住「60-100K 资深架构师」。</p>
     */
    private static final double SALARY_UPPER_RATIO = 2.0;

    private boolean isSalaryOutOfRange(Integer[] jobSalary, Integer miniSalary, Integer maxSalary,
                                       String jobType) {
        if (jobSalary == null) {
            return true;
        }
        if (miniSalary == null) {
            return false;
        }
        if (Objects.equals("day", jobType)) {
            // 期望薪资转为平均每日的工资
            maxSalary = BigDecimal.valueOf(maxSalary).multiply(BigDecimal.valueOf(1000))
                    .divide(BigDecimal.valueOf(21.75), 0, RoundingMode.HALF_UP).intValue();
            miniSalary = BigDecimal.valueOf(miniSalary).multiply(BigDecimal.valueOf(1000))
                    .divide(BigDecimal.valueOf(21.75), 0, RoundingMode.HALF_UP).intValue();
        }
        // 纯交集判定（2026-12-04 按用户要求，与猎聘、智联统一）：
        // 只要岗位区间和期望区间有重叠就放行，包括"下限低于期望下限但上限落在期望内"
        // （如期望 10-25K、岗位 8-12K）和"下限在期望内但上限更高"（18-35K）两种。
        // 原来的两条额外限制（下限不能低于期望下限、上限不能超 2 倍）会把这类
        // 有交集、完全可谈的岗位误杀。只有两区间完全错开才判掉。
        if (miniSalary == null || maxSalary == null) {
            return false; // 期望薪资不完整，无法判定 → 放行
        }
        return jobSalary[0] > maxSalary || jobSalary[1] < miniSalary;
    }

    /**
     * 当前搜索城市是否要启用 {@code areaFilter} 地域白名单。
     *
     * <p>用户的实际配置是「北京 + 深圳 + 杭州 + 成都 + 南京 + 容城县」这类多选。
     * 如果只看 {@code areaFilter} 非空就过滤，容城县的白名单会把北京等城市的
     * 岗位全部判掉（地域里当然没有"容城县"），表现为"加了个城市，其它城市全不投了"。
     *
     * <p>所以必须跟当前 {@code cityCode} 绑定：
     * <ul>
     *   <li>{@code areaFilterScope} 有值 → 只有当前城市在这个范围里才过滤；</li>
     *   <li>{@code areaFilterScope} 为空（老配置/单城市） → 退化成原来的全局行为。</li>
     * </ul>
     */
    private boolean areaFilterActive(String cityCode) {
        if (config.getAreaFilter() == null || config.getAreaFilter().isEmpty()) {
            return false;
        }
        List<String> scope = config.getAreaFilterScope();
        if (scope == null || scope.isEmpty()) {
            return true;
        }
        return cityCode != null && scope.contains(cityCode);
    }

    /**
     * 文本是否命中列表中任意一个词（子串匹配，忽略大小写）。
     * <p>原来这里是个 {@code containsDeadStatus(activeTimeText, deadStatus)} 的黑名单判定，
     * 全项目零调用点（死代码），2026-11-27 改活跃度白名单时顺手换成通用工具方法。</p>
     */
    private static boolean containsAny(String text, List<String> words) {
        if (text == null || words == null) {
            return false;
        }
        for (String w : words) {
            if (w != null && !w.isEmpty() && text.contains(w)) {
                return true;
            }
        }
        return false;
    }

    private Integer[] parseSalaryRange(String salaryText) {
        try {
            return Arrays.stream(salaryText.split("-")).map(s -> s.replaceAll("[^0-9]", "")) // 去除非数字字符
                    .map(Integer::parseInt) // 转换为Integer
                    .toArray(Integer[]::new); // 转换为Integer数组
        } catch (Exception e) {
            log.error("薪资解析异常！{}", e.getMessage(), e);
        }
        return null;
    }

    /** wait_time 没配或配得不合法时用的秒数 */
    private static final int DEFAULT_WAIT_TIME_SECONDS = 10;

    /**
     * 取配置里的 wait_time（秒），非法值一律退回默认值。
     */
    private int resolveWaitTimeSeconds() {
        try {
            String raw = config == null ? null : config.getWaitTime();
            if (raw != null && !raw.isBlank()) {
                int parsed = Integer.parseInt(raw.trim());
                if (parsed > 0) {
                    return parsed;
                }
            }
        } catch (NumberFormatException ignored) {
            // 配置里塞了非数字，用默认值
        }
        return DEFAULT_WAIT_TIME_SECONDS;
    }

    /**
     * 每处理完一个岗位后的停顿。
     * <p>
     * 上一轮实测 7 分钟连刷 297 个岗位详情，直接把 Boss 风控触发了，
     * 后续关键词全部被弹到安全验证页。这里按 wait_time 降速：
     * 正常模式在 [wait_time/2, wait_time] 之间随机，避免固定节奏本身成为特征；
     * 调试模式固定用最大值 wait_time，方便观察。
     */
    private void pauseBetweenJobs() {
        int waitTime = resolveWaitTimeSeconds();
        int seconds;
        if (Boolean.TRUE.equals(config.getDebugger())) {
            seconds = waitTime;
        } else {
            int min = Math.max(1, waitTime / 2);
            seconds = min >= waitTime ? waitTime
                    : ThreadLocalRandom.current().nextInt(min, waitTime + 1);
        }
        log.debug("岗位间停顿 {} 秒（wait_time={}，debugger={}）", seconds, waitTime, config.getDebugger());
        // 分段睡：wait_time 允许配得很大，一次性 sleep 几十秒会被卡死看门狗误判成线程卡死
        long deadline = System.currentTimeMillis() + seconds * 1000L;
        while (System.currentTimeMillis() < deadline) {
            if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
                return;
            }
            if (playwrightManager != null) {
                playwrightManager.heartbeat("boss");
            }
            long remainMs = deadline - System.currentTimeMillis();
            PlaywrightUtil.sleep((int) Math.max(1, Math.min(5, (remainMs + 999) / 1000)));
        }
    }

    /**
     * 判断是不是 Boss 的安全验证页。
     * <p>
     * 实测密集遍历后会被弹到 /web/passport/zp/verify.html（极验滑块，页面上是
     * div.geetest_success_correct 那一套），而原来的判断只认 verify-slider，
     * 导致真正遇到验证时程序把关键词当失败跳过，人也不知道要去过验证。
     *
     * <p><b>2026-11-28 补上 /web/passport/zp/403.html 和 code=32。</b>
     * 这是账号级拦截页，跟滑块验证是两回事：滑块是"证明你是人"，过了就继续；
     * 403 是"这个账号现在不许访问"，没有可过的验证，继续发请求只会加深标记。
     * 因此判定收进这里（凡是"被站点拦下来"都算命中），但处理方式由
     * {@link #isAccountBlockedUrl(String)} 分流 —— 403 走硬停，滑块走等待。</p>
     */
    private static boolean isSecurityVerifyUrl(String url) {
        if (url == null) {
            return false;
        }
        return url.contains("/web/user/safe/verify-slider")
                || url.contains("/web/passport/zp/verify")
                || url.contains("/web/passport/zp/security")
                || url.contains("security-check")
                || isAccountBlockedUrl(url);
    }

    /**
     * 是不是<b>账号级封禁页</b>（与滑块验证区分）。
     *
     * <p>判定依据是 11-28 实测：访问 {@code /web/passport/zp/403.html?...&code=32}
     * 时站点直接返回拦截页，页面里没有滑块控件，也没有"完成验证"入口 ——
     * 拿它当滑块去等，结果是永远等不到、日志一直刷"已等待 N 秒"，
     * 而每次重试都在给风控加证据。这类页面必须<b>立刻停</b>。</p>
     *
     * <p>同时认 {@code code=32}：Boss 的 403 页面有时不带完整 callbackUrl，
     * 只剩 {@code ?code=32}，光比路径会漏。</p>
     */
    private static boolean isAccountBlockedUrl(String url) {
        // 判定规则统一收到 AccountBlockGuard，三个平台共用一份：猎聘/智联的封禁识别
        // 就是照着这里的路径来的，散在各处改一处漏两处（2026-12-03）。
        return AccountBlockGuard.isBlockedUrl("boss", url);
    }

    /**
     * 自动重试过滑块的周期：等待人工的期间，每这么久再自动试一次。
     * <p>旧版是"总共只试一次，然后等 5 分钟就放弃"；现在改成周期性重试，
     * 配合"永不超时"的等待，让任务能在人不在电脑前时也自己恢复。
     * 间隔不宜太短：过于频繁的自动尝试本身会被判为机器。</p>
     */
    /**
     * 人工过验证的最长等待（2026-12-06 P1-3）。
     * <p>旧版是"每 60 秒自动重试一次 + 永不超时"。12-04 实测：首次自动尝试失败后，
     * 账号在 {@code verify.html?code=36} 上挂了 40 分钟 —— 合成轨迹过不了极验，
     * 而"滑块被机器反复拖动"本身会被记录，每 60 秒重试等于持续补证据。
     * 现在既不做周期性重试，也不做进入时的那 1 次（{@link #AUTO_SLIDER_PASS_ENABLED}=false），
     * 纯等人工；超过这个上限就硬停本轮。</p>
     */
    private static final long SLIDER_MANUAL_WAIT_MAX_MS = 15 * 60_000L;
    /** 等待期间重复提示的间隔 */
    private static final long SLIDER_VERIFY_NOTIFY_INTERVAL_MS = 20_000L;
    /** 自动过滑块的尝试次数：单轮内试一次，失败就交还人工（不再周期性重试） */
    private static final int AUTO_SLIDER_ATTEMPTS = 1;

    /**
     * <b>是否允许机器去拖滑块。默认关闭，即纯人工。</b>
     *
     * <p>2026-12-06 定案依据：12-04 那次验证在 {@code verify.html?code=36} 上挂了
     * 40 分钟，期间机器自动拖了 <b>29 次、28 次失败</b>（成功 0 次）。合成轨迹过不了
     * 极验的距离/时间模型，这一点用 29 个样本已经证伪了"多试几次总能过"的假设。</p>
     *
     * <p>而每次拖动都会被极验记录一份设备指纹与轨迹特征 —— 也就是说，自动拖动
     * <b>收益接近零、成本明确为正</b>：它给风控补的证据，比它可能通过的概率更有价值。
     * 关掉之后只剩一条路径：提示用户手动过一次，几秒钟的事，且轨迹是真人。</p>
     *
     * <p>保留这个开关而不是删掉整段代码，是为了万一某天极验降级、真人轨迹不再必需时，
     * 可以一键打开而不用重写。</p>
     */
    private static final boolean AUTO_SLIDER_PASS_ENABLED = false;

    /**
     * 在安全验证页上先尝试自动过一次滑块，不行再等人工。
     * <p>
     * 旧实现只有"等"：撞到 verify.html 就空转 5 分钟，人不在电脑前这一轮就白跑，
     * 界面上表现就是"任务跑了一会儿自己变回开始投递"。
     * 现在先做一次自动尝试，能过就根本不停顿。
     *
     * <p>自动尝试为什么能提高通过率：Boss 这里用的是极验（Geetest）滑块，
     * 轨迹校验是它的核心特征之一——Playwright 默认的 {@code mouse.move(x, y)}
     * 是瞬移（不产生中间移动事件、时间戳间隔为 0），几乎必然判"机器"。
     * 这里用分段贝塞尔式曲线 + 随机抖动 + 变速（先快后慢、末段微调）
     * 加 {@code steps} 参数逐步移动，并模拟按下时的停顿与释放后的短停留。
     *
     * <p>失败不回退成"直接放弃"：仍然走后面的人工等待，5 分钟内人过了验证就继续。
     * 这样自动尝试只是"多给一次机会"，不改变原有的兜底语义。
     */
    private boolean tryAutoPassSlider(Page page, String url) {
        if (!AUTO_SLIDER_PASS_ENABLED) {
            log.info("【滑块验证】自动拖动已禁用（避免给风控补机器轨迹），等待人工完成");
            return false;
        }
        for (int attempt = 1; attempt <= AUTO_SLIDER_ATTEMPTS; attempt++) {
            try {
                if (page == null || page.isClosed()) {
                    return false;
                }
                if (!isSecurityVerifyUrl(page.url())) {
                    return true;
                }
                log.info("【滑块验证】开始自动尝试（第{}次），当前页面：{}", attempt, url);

                // 1) 等滑块控件渲染出来（不同版式下 class 名不同，用多个候选）
                Locator handle = null;
                String[] handleSelectors = {
                        ".geetest_slider_button",           // 极验 3 经典版
                        ".geetest_btn",                     // 极验 4
                        ".nc_iconfont.btn_slide",           // 阿里 NoCaptcha（部分站点混用）
                        "[class*='slider-btn']",
                        "[class*='slide-btn']"
                };
                long waitDeadline = System.currentTimeMillis() + 8_000L;
                while (System.currentTimeMillis() < waitDeadline) {
                    for (String sel : handleSelectors) {
                        try {
                            Locator cand = page.locator(sel).first();
                            if (cand.count() > 0 && cand.isVisible()) {
                                handle = cand;
                                break;
                            }
                        } catch (Exception ignored) {
                        }
                    }
                    if (handle != null) {
                        break;
                    }
                    // 有些版式要先点一下"点击按钮开始验证"才会出现滑块
                    try {
                        Locator startBtn = page.locator(
                                ".geetest_wait, .geetest_radar_tip, [class*='verify-btn'], [class*='start-verify']").first();
                        if (startBtn.count() > 0 && startBtn.isVisible()) {
                            startBtn.click(new Locator.ClickOptions().setTimeout(2_000));
                            PlaywrightUtil.sleepMs(1_000);
                        }
                    } catch (Exception ignored) {
                    }
                    PlaywrightUtil.sleepMs(500);
                }

                if (handle == null) {
                    log.info("【滑块验证】未找到滑块控件（第{}次自动尝试），转为等待人工", attempt);
                    return false;
                }

                // 2) 量取滑块与轨道宽度
                var box = handle.boundingBox();
                if (box == null) {
                    log.info("【滑块验证】滑块不可见（第{}次自动尝试），转为等待人工", attempt);
                    return false;
                }
                double trackWidth = measureSliderTrack(page, box.width);

                log.info("【滑块验证】开始自动过滑块（第{}次）：轨道宽度约 {} px", attempt, (int) trackWidth);

                // 3) 模拟人类拖拽
                double startX = box.x + box.width / 2;
                double startY = box.y + box.height / 2;
                page.mouse().move(startX, startY);
                PlaywrightUtil.sleepMs(300);
                page.mouse().down();
                PlaywrightUtil.sleepMs(250);

                long moveDeadline = System.currentTimeMillis() + 4_000L;
                double moved = 0.0;
                int pieces = 28;
                while (moved < trackWidth && System.currentTimeMillis() < moveDeadline) {
                    double remain = trackWidth - moved;
                    // 变速：起步快、接近终点时明显放慢，末段只做 1~3px 微调
                    double step;
                    if (remain > trackWidth * 0.6) {
                        step = remain * 0.22 + ThreadLocalRandom.current().nextDouble(0.0, 3.0);
                    } else if (remain > 6) {
                        step = remain * 0.12 + ThreadLocalRandom.current().nextDouble(0.0, 1.6);
                    } else {
                        step = ThreadLocalRandom.current().nextDouble(0.5, Math.max(1.0, remain));
                    }
                    step = Math.min(step, remain);
                    moved += step;
                    // 纵向小幅抖动：真人拖动不会是一条绝对水平线
                    double yJitter = ThreadLocalRandom.current().nextDouble(-1.2, 1.2);
                    page.mouse().move(startX + moved, startY + yJitter,
                            new com.microsoft.playwright.Mouse.MoveOptions().setSteps(
                                    Math.max(1, (int) Math.ceil(pieces / 6.0))));
                    // 越接近终点停顿越长（极验的轨迹模型对"匀速到底"很敏感）
                    long pauseMs = moved >= trackWidth ? 0L
                            : (long) (40 + (moved / trackWidth) * 120)
                                    + ThreadLocalRandom.current().nextLong(0, 40);
                    PlaywrightUtil.sleepMs(pauseMs);
                }
                // 4) 终点微调 + 松开前的小停顿
                page.mouse().move(startX + trackWidth, startY,
                        new com.microsoft.playwright.Mouse.MoveOptions().setSteps(4));
                PlaywrightUtil.sleepMs(600);
                page.mouse().up();

                // 5) 等结果：验证成功后 URL 会离开验证页
                long resultDeadline = System.currentTimeMillis() + 10_000L;
                while (System.currentTimeMillis() < resultDeadline) {
                    if (playwrightManager != null) {
                        playwrightManager.heartbeat("boss");
                    }
                    if (!isSecurityVerifyUrl(page.url())) {
                        log.info("【滑块验证】自动尝试成功，已离开验证页：{}", page.url());
                        return true;
                    }
                    PlaywrightUtil.sleepMs(1_000);
                }
                log.warn("【滑块验证】第{}次自动尝试未通过（当前仍在 {}），转为等待人工", attempt, page.url());
            } catch (Exception e) {
                log.warn("【滑块验证】自动尝试异常（第{}次），转为等待人工：{}", attempt, firstLine(e.getMessage()));
            }
        }
        return false;
    }

    /**
     * 估算滑块轨道总宽度（滑块需要拖动的距离）。
     * <p>优先读轨道容器的实际宽度；读不到就按经验值回退：
     * 极验的缺口距离通常是轨道宽度的 78%~88%，取中间值并留一点随机。</p>
     */
    private double measureSliderTrack(Page page, double handleWidth) {
        String[] trackSelectors = {
                ".geetest_slider", ".geetest_slider_track", ".geetest_slider_bar",
                "[class*='slider-track']", "[class*='slide-track']", "[class*='slider-wrap']"
        };
        for (String sel : trackSelectors) {
            try {
                Locator track = page.locator(sel).first();
                if (track.count() > 0 && track.isVisible()) {
                    var tb = track.boundingBox();
                    if (tb != null && tb.width > 100) {
                        // 轨道宽度 = 滑块起点到终点的可用行程，减去滑块自身宽度
                        double travel = tb.width - handleWidth;
                        if (travel > 50) {
                            return travel * ThreadLocalRandom.current().nextDouble(0.82, 0.92);
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        }
        // 回退：极验经典版轨道约 300px
        return 260 + ThreadLocalRandom.current().nextDouble(0, 30);
    }

    /**
     * 在安全验证页上等待人工通过。
     * <p>
     * <b>2026-12-06 最终形态：</b>撞到 verify 页后，提示用户到浏览器里手动过一次，
     * 之后纯等待 —— <b>不再自动拖动滑块，也不再周期性重试</b>（{@link #AUTO_SLIDER_PASS_ENABLED}）。
     * 12-04 实测 29 次自动拖动 0 成功，只会持续给账号补机器轨迹证据。
     * <p>
     * 等待上限 {@link #SLIDER_MANUAL_WAIT_MAX_MS}（15 分钟），超过就置
     * {@code riskControlAbort} 硬停本轮 —— 长时间挂在验证页上本身也是一种异常信号。
     * 用户点「停止投递」可随时结束，不计入风控失败。
     */
    private void waitForSliderVerify(Page page) {
        // 先给自动过一次的机会：过了就不用停，也不用等人
        String entryUrl = null;
        try {
            entryUrl = page == null ? null : page.url();
        } catch (Exception ignored) {
        }
        if (entryUrl != null && isSecurityVerifyUrl(entryUrl)) {
            if (progressCallback != null) {
                progressCallback.accept(AUTO_SLIDER_PASS_ENABLED
                        ? "检测到Boss安全验证，先尝试自动通过"
                        : "检测到Boss安全验证，请在浏览器中手动完成（最多等 "
                                + (SLIDER_MANUAL_WAIT_MAX_MS / 60_000L) + " 分钟）", 0, 0);
            }
            if (tryAutoPassSlider(page, entryUrl)) {
                return;
            }
        }

        long waitStart = System.currentTimeMillis();
        long lastNotify = 0L;
        while (true) {
            if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
                log.info("等待滑块验证期间收到停止指令，结束等待");
                // 用户主动停止不算风控失败，不该标记整轮终止
                return;
            }

            String url;
            try {
                url = page == null ? null : page.url();
            } catch (Exception e) {
                log.warn("等待滑块验证时页面已不可用，结束等待：{}", firstLine(e.getMessage()));
                return;
            }
            if (!isSecurityVerifyUrl(url)) {
                log.info("已离开安全验证页，继续投递：{}", url);
                return;
            }

            long now = System.currentTimeMillis();

            // ===== 2026-12-06 P1-3：不再周期性自动重试 =====
            // 12-04 首次自动尝试失败后账号在 verify.html?code=36 挂了 40 分钟。
            // 合成轨迹过不了极验，而"滑块被机器反复拖动"本身会被记录，
            // 等于每 60 秒主动给风控补一次证据。现在只保留进入时的那 1 次尝试。
            if (now - waitStart >= SLIDER_MANUAL_WAIT_MAX_MS) {
                riskControlAbort = true;
                log.warn("【滑块验证】等待人工验证已超过 {} 分钟仍未通过，硬停本轮"
                                + "（继续挂机只会让账号在验证页上停留更久，加深风控标记）",
                        SLIDER_MANUAL_WAIT_MAX_MS / 60_000L);
                if (progressCallback != null) {
                    progressCallback.accept("Boss滑块验证等待超时，本轮已停止", 0, 0);
                }
                return;
            }

            if (now - lastNotify >= SLIDER_VERIFY_NOTIFY_INTERVAL_MS) {
                lastNotify = now;
                long waited = (now - waitStart) / 1000;
                log.warn("【滑块验证】等待人工完成验证（已等待 {} 秒，最多等 {} 分钟）：{}",
                        waited, SLIDER_MANUAL_WAIT_MAX_MS / 60_000L, url);
                if (progressCallback != null) {
                    progressCallback.accept("等待Boss滑块验证（已等待" + waited
                            + "秒，请在浏览器中手动完成，最多等待 "
                            + (SLIDER_MANUAL_WAIT_MAX_MS / 60_000L) + " 分钟）", 0, 0);
                }
            }
            // 等待期间也要打心跳，否则看门狗会把"人工过验证"误判成线程卡死
            if (playwrightManager != null) {
                playwrightManager.heartbeat("boss");
            }
            PlaywrightUtil.sleep(2);
        }
    }


    /**
     * <b>我们自己的投递量刹车：单轮 + 单日双阈值。</b>
     *
     * <p>为什么不靠站点提示：11-28 全天投出 269 个，
     * {@code 今日沟通/投递已达上限} 命中 <b>0 次</b> —— 这个提示只在部分账号、
     * 部分路径（点「立即沟通」被拦）才出现，拿它当唯一刹车等于没有刹车。
     * 结果就是一路投到被 403 拦住才发现"早就该停了"。</p>
     *
     * <p>两道阈值：</p>
     * <ul>
     *   <li>单轮 {@link #RUN_DELIVERY_QUOTA}（30 个）：本轮投满就收尾，交给 service
     *       的轮间休整，不让自己一口气跑完整个当日额度；</li>
     *   <li>单日 {@link #DAILY_DELIVERY_QUOTA}（90 个）：查库统计，
     *       <b>跨进程有效</b> —— 重启程序不会把计数清零。</li>
     * </ul>
     *
     * @return true 表示已达阈值，调用方应停止本关键词/本轮
     */
    private boolean runQuotaReached() {
        if (deliveredThisRun >= RUN_DELIVERY_QUOTA) {
            return true;
        }
        // 2026-12-06 P1-2：新增小时级节流与静默时段。
        // 日额度 150 已贴官方上限，但"几小时内匀速刷满"本身就是异常画像；
        // 凌晨持续活跃更不像人。两道都只结束"本轮"，不做账号级判定。
        if (hourlyQuotaReached()) {
            return true;
        }
        if (inQuietHours()) {
            return true;
        }
        if (quotaDriftDetected) {
            return true;
        }
        return dailyQuotaReached();
    }

    /** 站点「今天已与 M 位BOSS沟通，还剩 N 次沟通机会。」的数字提取（P1-1 校准用）。 */
    private static final java.util.regex.Pattern SITE_QUOTA_PATTERN =
            java.util.regex.Pattern.compile("已与\\s*(\\d+)\\s*位\\s*BOSS\\s*沟通[^\\d]{0,12}(\\d+)\\s*次");

    /**
     * 2026-12-06 P1-1：用站点的权威数字给本地账本做一次体检。
     *
     * <p>12-04 的账实差距（手机 110+ / 库里 12）说明<b>只靠本地计数不可信</b>。
     * 站点提示里的「今天已与 M 位BOSS沟通」是服务端口径，拿它和
     * {@code countDeliveredToday()} 一比，就知道账本还缺不缺。</p>
     *
     * <p>每 10 个岗位才读一次 body（innerText 是重操作，不能进热路径）。</p>
     *
     * <p><b>两边口径必须都是"单账号"（2026-12-08）：</b>站点这个 M 是当前账号的，
     * {@code countDeliveredToday()} 改成按 {@code account_key} 统计之后两者才对得上。
     * 早先库内按平台统计，多账号用户会被算成"库内比站点多"，白触发一次
     * {@code quotaDriftDetected} 把本轮收掉。</p>
     */
    private void probeQuotaBaseline(Page scope) {
        if (quotaProbeTick++ % 10 != 0 || scope == null || scope.isClosed()) {
            return;
        }
        try {
            String text = scope.locator("body").innerText(
                    new Locator.InnerTextOptions().setTimeout(800));
            java.util.regex.Matcher matcher = SITE_QUOTA_PATTERN.matcher(text);
            if (!matcher.find()) {
                return;
            }
            int siteUsed = Integer.parseInt(matcher.group(1));
            int siteLeft = Integer.parseInt(matcher.group(2));
            long dbCount = bossService.countDeliveredToday();
            long diff = Math.abs(siteUsed - dbCount);
            log.info("额度校准：站点显示今日已沟通 {} 位、还剩 {} 次；库内记为 {} | 差额 {}",
                    siteUsed, siteLeft, dbCount, diff);
            if (siteLeft <= 0) {
                log.warn("站点显示还剩 0 次沟通机会，按日上限收尾");
                dailyLimitReached = true;
                localQuotaReached = true;
                return;
            }
            long tolerance = Math.max(10L, Math.round(siteUsed * 0.2));
            if (diff > tolerance) {
                quotaDriftDetected = true;
                log.warn("账实不符：站点 {} / 库内 {}，差 {} 条（容差 {}）—— 说明仍有漏记路径，"
                                + "继续投只会把日额度安全网彻底废掉，本轮收尾",
                        siteUsed, dbCount, diff, tolerance);
            }
        } catch (Exception e) {
            log.debug("额度校准读取失败（忽略）：{}", e.getMessage());
        }
    }

    /** 最近 60 分钟内的投递数上限（P1-2）。 */
    private static final int HOURLY_DELIVERY_QUOTA = 40;
    /** 静默时段：凌晨 1 点到 7 点不投递（P1-2）。 */
    private static final int QUIET_START_HOUR = 1;
    private static final int QUIET_END_HOUR = 7;
    /** 小时级节流是否已经因超限停过本轮的标记（避免每轮重复刷日志） */
    private volatile boolean hourlyQuotaHit = false;
    private volatile boolean quietHoursHit = false;

    /**
     * 滑动窗口小时配额：清掉一小时前的记录，剩下的就是"最近 60 分钟投了多少"。
     * <p>只做节流、不写库：进程重启后窗口清零，但那意味着人工重开，本身已构成中断。</p>
     */
    private boolean hourlyQuotaReached() {
        long hourAgo = System.currentTimeMillis() - 3_600_000L;
        Long head = deliveryTimestamps.peekFirst();
        while (head != null && head < hourAgo) {
            deliveryTimestamps.pollFirst();
            head = deliveryTimestamps.peekFirst();
        }
        int lastHour = deliveryTimestamps.size();
        if (lastHour >= HOURLY_DELIVERY_QUOTA) {
            if (!hourlyQuotaHit) {
                hourlyQuotaHit = true;
                log.warn("Boss最近 60 分钟已投递 {} 个，达到小时上限 {}，本轮收尾"
                                + "（长时间高频活跃本身是风控特征，不是投得越多越好）",
                        lastHour, HOURLY_DELIVERY_QUOTA);
            }
            return true;
        }
        return false;
    }

    /** 是否处于静默时段（凌晨不跑）。 */
    private boolean inQuietHours() {
        int hour = java.time.LocalTime.now().getHour();
        if (hour >= QUIET_START_HOUR && hour < QUIET_END_HOUR) {
            if (!quietHoursHit) {
                quietHoursHit = true;
                log.info("当前处于静默时段（{}:00-{}:00），Boss 本轮不投递",
                        QUIET_START_HOUR, QUIET_END_HOUR);
            }
            return true;
        }
        return false;
    }

    /**
     * 生成"为什么停"的人话原因，供日志和前端进度共用。
     *
     * <p>为什么需要它：{@link #runQuotaReached()} 把<b>两道阈值合并成一个布尔</b>
     * （单轮 {@link #RUN_DELIVERY_QUOTA} / 单日 {@link #DAILY_DELIVERY_QUOTA}），
     * 调用点如果自己写死文案，必然有一半的场合是错的。11-29 线上日志实测：</p>
     * <pre>
     * Boss今日累计已投递 90 个，达到日上限 90，主动收尾（不依赖站点弹窗）
     * 【Agent】本轮已投递 0 个，达到单轮上限 30，主动收尾不再换关键词
     * </pre>
     * <p>两句在同一毫秒输出，后一句的前半截"本轮已投递 0 个"和后半截
     * "达到单轮上限 30"直接对撞 —— 0 个不可能达到 30 个。排查时这种日志比没有还糟。</p>
     *
     * <p>调用前必须先调用 {@link #runQuotaReached()}，因为日上限的
     * {@code localQuotaReached} 标记是在 {@link #dailyQuotaReached()} 里才置上的。</p>
     */
    private String describeQuotaStop() {
        // 日上限优先：它是"今天到此为止"，比"该歇一轮"更强
        if (isLocalQuotaReached()) {
            return "Boss 当前账号今日累计投递已达设定上限 " + DAILY_DELIVERY_QUOTA + " 个";
        }
        if (dailyLimitReached) {
            return "Boss今日沟通次数已被站点判定达上限";
        }
        // 2026-12-06：小时级/时段限制也必须有自己的文案，
        // 否则会误报成"本轮已投递 N 个，达到单轮上限 30"（N 远小于 30）。
        if (hourlyQuotaHit) {
            return "Boss最近 60 分钟投递已达小时上限 " + HOURLY_DELIVERY_QUOTA + " 个";
        }
        if (quietHoursHit) {
            return "当前处于静默时段（" + QUIET_START_HOUR + ":00-" + QUIET_END_HOUR + ":00），Boss 不投递";
        }
        if (quotaDriftDetected) {
            return "站点沟通数与库内记账偏差过大（疑似漏记），本轮先停下等核对";
        }
        return "本轮已投递 " + deliveredThisRun + " 个，达到单轮上限 " + RUN_DELIVERY_QUOTA;
    }

    /**
     * 只判"单日累计 90 个"这一道（查库，跨进程有效）。
     *
     * <p>单独拆出来是给 {@link #checkDailyLimit} 用的：那里返回 true 会被调用方
     * 当作"站点说今日配额满了"从而置 {@code dailyLimitReached}、结束整个任务。
     * 这个语义只有"单日额度耗尽"配得上 —— 单轮 30 个只是"该歇一轮了"，
     * 若也走这条路径，任务会在第 30 个就整体收尾，2 轮上限等于白设。</p>
     */
    private boolean dailyQuotaReached() {
        try {
            long todayCount = bossService.countDeliveredToday();
            if (todayCount >= DAILY_DELIVERY_QUOTA) {
                log.warn("Boss当前账号今日累计已投递 {} 个，达到日上限 {}，主动收尾（不依赖站点弹窗）",
                        todayCount, DAILY_DELIVERY_QUOTA);
                localQuotaReached = true;
                dailyLimitReached = true;
                return true;
            }
        } catch (Exception e) {
            log.debug("统计当日投递量失败（忽略，仅按单轮阈值刹车）：{}", e.getMessage());
        }
        return false;
    }

    /**
     * 外部可读的封禁状态：service 据此写冷却、不在任务结束时当作"正常完成"。
     */
    public boolean isAccountBlocked() {
        return accountBlocked;
    }

    /**
     * 结束原因是<b>我们自己的日上限</b>（{@link #DAILY_DELIVERY_QUOTA}），
     * 而不是站点弹的"今日沟通已达上限"。决定收尾文案，别把"到设定为止"说成"额度用完了"。
     */
    public boolean isLocalQuotaReached() {
        return dailyLimitReached && localQuotaReached;
    }

    /**
     * 被 403 拦下来的页面 URL，写进冷却原因里，方便事后核对。
     */
    public String getAccountBlockedUrl() {
        return accountBlockedUrl;
    }

    /**
     * 检测 Boss 是否提示"今日沟通/投递已达上限"。
     *
     * <p>命中即置 {@link #dailyLimitReached} 并让整轮任务主动退出：这类配额
     * 当天不会恢复，继续点只会产生一串无效请求，界面上看还像卡死。</p>
     *
     * <p><b>2026-11-28 新增自建量闸兜底。</b>原来这个方法<b>完全依赖站点弹窗</b>——
     * 站点不弹，就一路投到底。实测 11-28 当天投出 269 个，而站点"今日上限"提示
     * 一次都没出现，最后是被 403 强行打断的。所以这里补一层<b>不看站点脸色</b>的判断：
     * 只要<b>单日</b>累计达到 {@link #DAILY_DELIVERY_QUOTA}，就主动按"到上限"处理，
     * 走和站点弹窗完全一致的收尾路径。收益是所有调用点（投递前、聊天页检查、
     * 详情页检查）自动获得这层保护，不用在每个地方各加一遍。</p>
     *
     * <p>注意这里只兜底<b>单日</b>那道阈值，不含单轮的 30 个：本方法返回 true 会被
     * 调用方当作"站点说配额满了"从而结束整个任务，而"该歇一轮"配不上这个语义
     * （详见 {@link #dailyQuotaReached()}）。</p>
     *
     * <p>检测口径刻意收窄，只认带"上限"且指向沟通/投递量的说法，避免把
     * "薪资上限""经验上限"这类岗位文案误判成配额（那会导致任务被误停）。</p>
     *
     * @param scope 当前要检查的页面（详情页 / 聊天页 / 列表页 shorts）
     * @return true 表示已确认达到上限（站点说的，或我们自己刹车）
     */
    private boolean checkDailyLimit(Page scope) {
        // 先判单日量闸：不依赖页面，即使 scope 已关闭也要生效
        if (dailyQuotaReached()) {
            return true;
        }
        if (scope == null || scope.isClosed()) {
            return dailyLimitReached;
        }
        try {
            String text = scope.locator("body").innerText(
                    new Locator.InnerTextOptions().setTimeout(1500));
            if (!matchDailyLimitText(text)) {
                return false;
            }
            log.warn("Boss提示今日沟通/投递已达上限，主动退出投递任务（配额当天不会恢复）");
            dailyLimitReached = true;
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** 页面正文是否出现配额提示（轻量版，用于高频轮询处，读不到就当作没有） */
    private boolean hasDailyLimitSignal(Page scope) {
        try {
            if (scope == null || scope.isClosed()) {
                return false;
            }
            String text = scope.locator("body").innerText(
                    new Locator.InnerTextOptions().setTimeout(800));
            return matchDailyLimitText(text);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 判断一段正文里有没有"今日配额已满"的系统提示。
     * <p>
     * <b>为什么不用整段 substring 匹配（2026-11-26 修正）：</b>
     * 岗位详情页会把整篇 JD 塞进 {@code body}，JD 里出现"名额达到上限后不再接收投递"
     * 这种句子时，"上限 + 投递"两个词就都齐了 —— 旧写法会直接判定配额已满、
     * 把正在正常投递的任务停掉，正好和"投递不中断"的要求相反。
     * 所以这里改成<b>行级</b>判定，并且必须同时满足三个条件：</p>
     * <ol>
     *   <li>当日语义（今日 / 今天 / 明天 / 次日）；</li>
     *   <li>配额语义（上限 / 用完 / 已满）；</li>
     *   <li>动作语义（沟通 / 投递 / 打招呼 / 开聊 / 发起）。</li>
     * </ol>
     * <p>
     * 另加长度约束：系统提示都是短句，超过 100 字的行基本是正文段落，直接跳过。
     * 允许相邻两行合并后判定（提示被换行拆开的情况）。
     * </p>
     * <p>
     * <b>取舍：宁可漏判、不可误判。</b>漏判的后果是任务继续跑（用户还能手动停），
     * 误判的后果是任务莫名结束 —— 后者才是不可接受的。
     * </p>
     */
    private boolean matchDailyLimitText(String text) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        String[] lines = text.split("\n");
        for (int i = 0; i < lines.length; i++) {
            if (isDailyLimitLine(lines[i])) {
                log.info("命中Boss配额提示行：{}", lines[i].trim());
                return true;
            }
            // 提示可能被 UI 拆成两行（"今日沟通次数" / "已达上限"），合并后再判一次
            if (i + 1 < lines.length) {
                String merged = (lines[i].trim() + " " + lines[i + 1].trim()).trim();
                if (merged.length() <= 120 && isDailyLimitLine(merged)) {
                    log.info("命中Boss配额提示行（跨行）：{}", merged);
                    return true;
                }
            }
        }
        return false;
    }

    /** 单行文本是否等于"今日配额已满"提示（三个条件必须同时满足） */
    private boolean isDailyLimitLine(String line) {
        if (line == null) {
            return false;
        }
        String s = line.trim();
        // 系统提示都是短句：超长基本是岗位描述 / 公司介绍正文
        if (s.isEmpty() || s.length() > 100) {
            return false;
        }
        boolean dayWord = s.contains("今日") || s.contains("今天")
                || s.contains("明天") || s.contains("次日");
        boolean quotaWord = s.contains("上限") || s.contains("用完")
                || s.contains("已满") || s.contains("用尽");
        boolean deliverWord = s.contains("沟通") || s.contains("投递")
                || s.contains("打招呼") || s.contains("开聊") || s.contains("发起");
        return dayWord && quotaWord && deliverWord;
    }

    private boolean isLoginRequired() {
        try {
            Locator buttonLocator = page.locator(LOGIN_BTNS);
            if (buttonLocator.count() > 0 && buttonLocator.textContent().contains("登录")) {
                return true;
            }
        } catch (Exception e) {
            try {
                page.locator(PAGE_HEADER).waitFor();
                Locator errorLoginLocator = page.locator(ERROR_PAGE_LOGIN);
                if (errorLoginLocator.count() > 0) {
                    errorLoginLocator.click();
                }
                return true;
            } catch (Exception ex) {
                log.info("没有出现403访问异常");
            }
            log.info("cookie有效，已登录...");
            return false;
        }
        return false;
    }

}
