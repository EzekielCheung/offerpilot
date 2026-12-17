package com.offerpilot.worker.zhilian;

import com.offerpilot.application.entity.ZhilianJobDataEntity;
import com.offerpilot.application.service.ZhilianService;
import com.offerpilot.application.service.BlacklistService;
import com.offerpilot.worker.service.RejectPhrases;
import com.offerpilot.worker.manager.PlaywrightManager;
import com.offerpilot.worker.utils.AccountBlockGuard;
import com.offerpilot.worker.utils.AccountBlockedException;
import com.offerpilot.worker.utils.Job;
import com.offerpilot.worker.utils.RiskGuard;
import com.offerpilot.worker.utils.JobRelevance;
import com.offerpilot.worker.utils.ActivityFreshness;
import com.offerpilot.worker.utils.PlaywrightUtil;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

/**
 * @author OfferPilot
 * OfferPilot 职航 - 求职自动化控制台
 * 智联招聘自动投递 - Playwright版本
 */
@Slf4j
@Component
@Scope("prototype")
@RequiredArgsConstructor
public class ZhiLian {

    @Setter
    private Page page;

    @Setter
    private ZhilianConfig config;

    /** 组合轮转游标（落盘，重启不丢进度） */
    private final com.offerpilot.application.service.TaskCursorService cursorService;

    /** 本地判定配置（三平台共用一套；站点层下发平台配置的薪资/年限/学历单值，本地判定兜底） */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.offerpilot.application.service.LocalFilterService localFilterService;

    /**
     * 单轮最多跑多少个搜索组合（2026-12-09，与猎聘口径一致）。
     * <p>组合展开后总量可能上千，一轮跑完不现实，必须分批 + 轮转。</p>
     */
    public static final int MAX_COMBOS_PER_ROUND = 8;

    /**
     * 组合轮转游标：记录上一轮跑到全量组合列表的哪个位置。
     * <p><b>必须是 static</b>：本类由 JobService 每轮新建实例（prototype），
     * 实例字段会被重置成 0，导致每轮都从第一个组合开始、后面的永远跑不到。</p>
     */
    /** 组合轮转游标 key（2026-12-09 落盘，重启不丢进度） */
    private static final String COMBO_CURSOR_KEY = "zhilian.combo";


    @Setter
    private ProgressCallback progressCallback;

    @Setter
    private Supplier<Boolean> shouldStopCallback;

    private final List<Job> resultList = new ArrayList<>();
    private boolean isLimit = false;
    /** 触发 {@link #isLimit} 的是我们自己的日上限（不是站点弹窗），决定收尾文案 */
    private boolean localQuotaHit = false;
    /** 新版站点的岗位卡片选择器（旧版是 div.joblist-box__item，改版后已不存在） */
    private static final String CARD_SELECTOR = "div.job-card";

    /**
     * 单个关键词最多处理多少屏（一屏约 20 条，滚一次加载一屏）。
     * <p><b>2026-11-27 从 30 屏改为只取第 1 屏。</b>30 屏等于要滚约 480 个岗位，
     * 但相关性排序只有第 1 屏是真正"对口"的，后面全是"沾边不对口"的岗位 ——
     * 投不出去还占满时间。改成只吃第 1 屏（约 20 条），把时间留给更多关键词。</p>
     */
    /**
     * 单个关键词最多处理多少屏（一屏约 20 条，滚一次加载一屏）。
     *
     * <p><b>2026-11-27 从 30 屏砍到 1 屏 → 2026-11-29 又回调到 5 屏。</b>
     * 当初砍到 1 屏的理由是"相关性排序只有第 1 屏真正对口，后面全是沾边不对口的，
     * 投不出去还占满时间"。11-29 用日志实测这个判断是错的：</p>
     * <ul>
     *   <li>智联 14:49→17:37（2 小时 48 分）总共只投出 <b>5 个</b>；
     *       光"方向无关"就过滤了 <b>2411 次</b>（产品经理 545 / 运营 173 / 项目经理 136 / 专员 99…）；</li>
     *   <li>也就是说第 1 屏 20 条里通常 18 条被过滤 —— 真正的对口岗位<b>恰恰在后面几屏</b>，
     *       只吃一屏等于每 20 条里赌 2 次机会；</li>
     *   <li>而且每轮循环都重新导航、重新滚到第 1 屏，同一批岗位被反复重扫
     *       （「AI产品工程师 7000-9000元」一天被过滤 7 次以上）。</li>
     * </ul>
     * <p>取 5 屏而不是 30：5 屏 = 约 100 条/关键词，足够把被过滤埋掉的对口岗位捞出来，
     * 又不会像 30 屏那样单关键词就滚 600 条（几十个全是泛匹配，纯浪费请求和风控分）。
     * 滚动本身有 {@code loadMoreByScroll} 的"无新增即停"判断，实际跑不到 5 屏也不会硬跑。</p>
     *
     * <p><b>2026-12-01 从 5 提到 10，并配 {@link #MAX_IDLE_SCREENS} 做动态收口。</b>
     * 依据是 11-30 的真实日志：当天有 <b>19 次</b>是「已达屏数上限」被动截断的，
     * 其中「智能体」12 次、「大模型应用」6 次、「RAG」1 次 —— 这些关键词明明还有岗位，
     * 却被我们主动停了。硬性 5 屏对"深池子"的词是一种浪费。
     * <p>单纯调大上限也不行：对已经枯竭的词（Agent / AI应用开发 当天多次第 2-3 屏就到底）
     * 只会多滚几屏全是老岗位。所以配合"连续 2 屏 0 产出就提前结束"，
     * 深池子能挖到底，浅池子也不会空转。</p>
     *
     * <p><b>2026-12-03 从 10 改回 1（按用户要求）。</b>当天日志证实相关性衰减极快：
     * 只有第 1 屏真正对口，往后全是泛匹配 —— 594 次薪资过滤、540 次方向无关、
     * 214 次标题未命中，Agent / 智能体多次「连续 4 屏无投递产出」，全天只投出 45 个。
     * 继续滚到 10 屏拿不到新岗位，只是重复消耗请求和风控分。改成 1 屏后，
     * 每个关键词扫完第一屏就换下一组（5 词 × 4 城 = 20 组），时间集中在最相关的结果上。
     * 注意：单屏模式下 {@link #MAX_IDLE_SCREENS} 的早停逻辑不再触发（第一轮就到上限退出），
     * 常量保留不影响行为。</p>
     */
    private static final int MAX_PAGES_PER_KEYWORD = 1;

    /**
     * 连续多少<b>屏</b>没有任何投递产出，就判定该关键词已挖完、提前结束。
     *
     * <p>取 2：1 屏太激进（单屏 20 条里偶尔就是一条都不对口，尤其是被过滤得狠的时候），
     * 3 屏又接近"再多试一屏"的浪费。2 屏 = 约 40 条都没一个能投，
     * 后面继续滚的期望产出已经很低了。
     *
     * <p>注意与 {@link #MISS_STREAK_TO_SKIP_SLIDE} 的区别：那个是"本屏内连续几个岗位没命中
     * 就放弃这张卡片、继续滚"，粒度是岗位；这里是"整屏颗粒无收就结束整个关键词"，粒度是屏。
     *
     * <p><b>2026-12-01 从 2 提到 3。</b>原来配着 MISS_STREAK=3 一起用，
     * 两个激进规则叠在一起，智联每一轮都在第 2-3 屏就"判定已挖到底"收工
     * （实测 12:10 那轮：1 分 24 秒、共投递 1 个岗位）。
     * MISS_STREAK 已经放宽到 15，单屏能真正扫完，这里的产出信号才有参考价值；
     * 但仍然留一点余量 —— 连续 3 屏（约 60 条）颗粒无收，才真的说明该关键词没货了。
     *
     * <p><b>2026-12-01 从 3 提到 4。</b>MISS_STREAK 放到 80 之后，单屏能真正扫满
     * （20/60/80 个），一屏的样本量是原来的 4-5 倍，产出的信号才可靠；
     * 但智联对口率低，偶尔连着两屏被薪资/已投递滤干净仍属正常，
     * 所以再多给一屏，避免"刚换城市就因为两屏运气差收工"。
     */
    private static final int MAX_IDLE_SCREENS = 4;

    /**
     * <b>连续多少个岗位被过滤，就提前放弃当前这一屏、滚动加载下一批。</b>
     * （2026-11-30 按用户要求新增，取 3）
     *
     * <p><b>为什么需要这个开关：</b>智联一屏 20 条里通常 18 条被过滤
     * （见 {@link #MAX_PAGES_PER_KEYWORD} 的实测数据：2 小时 48 分投出 5 个、
     * "方向无关"就过滤了 2411 次）。也就是说绝大多数时候程序在做一件没有产出的事：
     * 逐条读卡片、跑方向判定、打一行"跳过"日志，然后什么也没投出去。
     * 既然一屏里大半是垃圾，就没必要把整屏扫完 —— 连着 3 条都没命中，
     * 说明这一屏的岗位质量就是不对，直接滚下一批比继续扫更划算。</p>
     *
     * <p><b>什么算"没命中"：</b>被任意一道过滤闸跳过都算 ——
     * 黑名单、库里已投递过、地域、方向无关、学历、薪资、找不到投递按钮、
     * 已投递过、活跃度不达标。<b>不包括</b>点击/投递过程抛异常（那是"命中但失败了"）。</p>
     *
     * <p><b>2026-12-01 从 3 提到 15：原来那个 3 是个亏本买卖。</b>
     * 实测日志（12:10 那一轮）暴露得很清楚：
     * <pre>关键词【Agent】连续 3 个岗位全部被过滤（最后一个第 3 个，原因：岗位方向无关【标注】），
     * 提前放弃本屏剩余 16 个，滚动加载新一批</pre>
     * 第 1 屏 20 个岗位只看了 4 个就把剩下 16 个扔了，结果整轮投递"共投递 1 个岗位，用时 1 分 24 秒"。
     *
     * <p>算一下就明白为什么：智联一屏里对口岗位通常只有 1-2 个，对口率约 10%，
     * 那么连续 3 个都不对口的概率 = 0.9³ ≈ <b>73%</b> —— 也就是说几乎**每一屏**都会触发跳过，
     * 大量对口岗位在游标推进后再也不会被重扫（滚动回来是新的卡片区间）。
     *
     * <p>而这个"优化"省下的到底是什么？五道过滤（已投递/地域/方向/学历/薪资）
     * <b>全部发生在点击之前，只读卡片上的文本</b>，一次判断是毫秒级的；
     * 真正昂贵的是通过过滤后的"点卡片 → 等详情面板 → 风控间隔"，而那部分本就不受影响。
     * 用一个 73% 概率漏掉对口岗位的规则，去省几毫秒的文本判断，怎么算都不划算。
     *
     * <p>取 15（≈ 3/4 屏）只作为"这个关键词整体不对口"的兜底：真碰上全是销售/外包的
     * 搜索结果时才提前收手，正常混排的列表不会被它拦住。
     *
     * <p><b>2026-12-01 第二次调整：15 → 80（基本等于停用）。</b>
     * 当天 18:01~18:07 的日志暴露了 15 依然不够：智联一屏 60-80 个岗位里对口率只有约 5%，
     * 连续 15 个全不对口的概率 = 0.95¹⁵ ≈ <b>46%</b>，也就是近一半的屏仍然会被整屏放弃。
     * 实测一个"关键词+城市"组合只看了 42 个岗位就扔了 110 个：
     * <pre>第2屏 [20,80)  扫 14 个 → 放弃剩余 45 个
     * 第3屏 [80,160) 扫 14 个 → 放弃剩余 65 个
     * 连续 3 屏无产出 → 判定已挖到底</pre>
     * 结果是投了一整天只有 23 个投递。
     *
     * <p>取 80 = 超过单屏最大跨度，意味着"整屏扫完仍全是垃圾"才会触发。
     * 代价只有几秒（过滤是纯文本判断、毫秒级），换来的是不漏掉任何对口岗位 ——
     * 在这个对口率下，扔掉 65 个岗位的期望损失远大于多花 5 秒。
     */
    private static final int MISS_STREAK_TO_SKIP_SLIDE = 80;

    /**
     * <b>单日投递量上限：100 个</b>（2026-11-29 按用户要求新增）。
     *
     * <p><b>为什么必须加：</b>这个平台原来<b>没有任何本地量闸</b> ——
     * 只靠 {@link #isLimitReached()} 读站点自己弹的"今日已达上限"。
     * 站点不弹就等于没有刹车：11-29 取消自动续跑的轮次上限后，
     * 智联会一路投到天荒地老（Boss 至少有单日 90、猎聘只有空转闸）。
     * 站点弹窗是<b>被动检测</b>，把刹车权交给对方，这不该是计划。</p>
     *
     * <p><b>口径：只算"方向对口、真正投递成功"的数量。</b>
     * 查 {@code zhilian_data.delivery_status = '已投递'} 且 {@code update_time} 落在今天
     * 且 {@code account_key} 属于当前账号
     * （见 {@code ZhilianService#countDeliveredToday()}）。被过滤的岗位不写这个状态，
     * 不占额度。跨进程有效 —— 重启不会把计数清零。</p>
     *
     * <p><b>2026-12-08 修正口径：100 是"单个账号"的额度。</b>智联按账号计配额，
     * 统计也跟着账号走 —— 换号即重新起算，新号不继承旧号当天已投的数量
     * （原来按平台统计，换号后新号一启动就"已满"，两个号的实际产量被摊薄）。</p>
     *
     * <p>取 100 而不是和 Boss 一样 150：智联实测产出极低（11-29 六轮 90 分钟只投 4 个，
     * 库存 1014 个岗位已投 1012 个），100 已经远高于它一天能投出的量，
     * 设更高只是纸面数字，反而让"到上限"永远不触发、等于没有闸。</p>
     */
    private static final int DAILY_DELIVERY_QUOTA = 100;

    /**
     * 每投出几个才查一次库。日上限判据一天只变化 100 次，没必要每个岗位都跑一次 SQL；
     * 第一次检查也放在第 {@code DAILY_QUOTA_CHECK_INTERVAL} 个之后 ——
     * 这样刚开跑时不会白查一次库。取 5 是为了口径偏差不超过 5 个。
     */
    private static final int DAILY_QUOTA_CHECK_INTERVAL = 5;

    /** {@link #DAILY_QUOTA_CHECK_INTERVAL} 的计数（跨关键词累加，prepare 时复位） */
    private int quotaCheckCounter = 0;

    /**
     * 「已投递」岗位的标题+公司集合（清洗过空白，键为 {@code 标题\u0001公司}）。
     *
     * <p><b>为什么需要它（2026-11-29）：</b>实测智联 2 小时 48 分只投出 5 个，
     * 而光"方向无关"就过滤了 2411 次；更糟的是同一批岗位被反复重扫 ——
     * 「AI产品工程师 7000-9000元」在 17:03 / 17:05 / 17:10 / 17:18 / 17:21 / 17:26 / 17:33
     * 被过滤 7 次以上。原因是每轮循环都重新导航、重新滚到第 1 屏，
     * 每屏 20 条要花 7 秒判定，其中大半是库里早就投过的老岗位。</p>
     *
     * <p>拿库里的"已投递"清单做内存去重，卡片层直接跳过 —— 零额外 IO，
     * 把每一屏的时间让给真正的新岗位。</p>
     *
     * <p><b>null = 还没加载</b>，在 {@code prepare()} 里惰性加载。</p>
     */
    private java.util.Set<String> deliveredKeys = null;

    /** 本次运行因为"库里已投递"而跳过的卡片数（用于收尾报告，说明省了多少无效扫描） */
    private int alreadyDeliveredSkips = 0;

    /**
     * 今日已投递数的本地缓存。
     * <p>存在的意义是<b>避免超投</b>：如果每 5 个才查一次库、且只拿库里的数比上限，
     * 那么"今天已经投了 99 个"时这一轮会先投 5 个才发现超标（100→104）。
     * 改成每次投递都让本地数 +1、与上限逐次比较，就不会越过红线；
     * 每隔 {@link #DAILY_QUOTA_CHECK_INTERVAL} 个再从库里校准一次，
     * 保证多进程/手动改库的情况下也准。
     * <p>-1 表示还没从库里读过。
     */
    private long cachedTodayCount = -1L;

    /** 学历 → 智联 URL 参数 el 的取值（2026-11 实测，非猜测） */
    private static final java.util.Map<String, String> DEGREE_CODES = java.util.Map.of(
            "初中及以下", "9", "高中", "7", "中专/中技", "12", "大专", "5", "本科", "4", "硕士", "3");

    /** 工作年限 → 智联 URL 参数 we 的取值（实测：经验不限 = -1，可与具体年限逗号叠加）。
     *  「1年以内」是本地判定（filter 页）的文案，与智联站点的「1年以下」同指 0-1 年；
     *  两个文案都映射到 0001，否则用户在本地判定里勾「1年以内」时智联会静默丢掉这一档。 */
    private static final java.util.Map<String, String> EXPERIENCE_CODES = java.util.Map.of(
            "经验不限", "-1", "1年以下", "0001", "1年以内", "0001", "1-3年", "0103", "3-5年", "0305",
            "5-10年", "0510", "10年以上", "1099");


    private final ZhilianService zhilianService;
    /** 黑名单读写（多平台共用一张表） */
    private final BlacklistService blacklistService;
    /** 心跳打点：让卡死看门狗能区分"页面慢"和"线程卡死" */
    private final PlaywrightManager playwrightManager;
    /** 统一风控：岗位间隔、单次上限、验证页识别、失败退避 */
    private RiskGuard riskGuard = new RiskGuard("zhilian", "智联招聘");
    /** 风控参数配置：每轮 prepare 时按最新 config 表重建 riskGuard */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.offerpilot.worker.utils.RiskConfig riskConfig;

    /**
     * 账号级封禁（403 / 访问受限）状态。
     *
     * <p><b>为什么补这一套（2026-12-03）：</b>智联原来只认「验证页」，
     * 撞上账号级拦截时表现为「列表没渲染出来 → 记一条 warn → 换关键词继续」，
     * 而账号此刻正被站点拒绝，每多发一条请求都是在加深标记。
     * 判定和解封时间解析统一走 {@link AccountBlockGuard}。</p>
     *
     * <p>只在本轮内有效：{@link #prepare()} 复位，service 在轮结束后读它还原因，
     * 真正的冷却由 {@code StartCooldown.markBanned} 落库（扛进程重启）。</p>
     */
    private volatile boolean accountBlocked = false;
    /** 命中封禁时的页面 URL，用于日志与冷却原因 */
    private volatile String accountBlockedUrl = "";
    /** 站点在拦截页上给出的解封时刻（epoch 毫秒），0 表示没解析到、回落默认冷却 */
    private volatile long accountBlockedUntil = 0L;

    /** 本次运行是否命中账号级封禁（供 JobService 决定是否记账 + 停止续跑） */
    public boolean isAccountBlocked() {
        return accountBlocked;
    }

    /** 命中封禁的页面 URL（未命中返回空串） */
    public String getAccountBlockedUrl() {
        return accountBlockedUrl;
    }

    /** 站点给出的解封时刻（epoch 毫秒），0 表示没读到 */
    public long getAccountBlockedUntil() {
        return accountBlockedUntil;
    }

    /**
     * 复核当前页面是不是账号级拦截页；命中就置位并抛 {@link AccountBlockedException}。
     *
     * <p>抛异常而不是「返回 true 让调用方跳过」：跳过等于换关键词继续发请求，
     * 而账号此刻是被站点拒绝的状态。异常能穿透各层的兜底 catch，
     * 一路传到 {@link #execute()} 的最外层，那里才真正结束整轮。</p>
     *
     * @param scene 日志用的场景名（搜索结果页 / 岗位列表 / 投递后 …）
     */
    private void checkAccountBlocked(String scene) {
        if (detectAccountBlocked(scene)) {
            throw new AccountBlockedException("zhilian", accountBlockedUrl);
        }
    }

    /**
     * 只判定并置位，不抛异常。
     *
     * <p>给「兜底 catch」用的：页面可能在某个操作<b>进行期间</b>才被换成拦截页
     * （典型是等岗位列表超时之后才发现是 403），此时异常本身只是一个 TimeoutError，
     * 光看异常类型根本看不出是封禁。兜底分支里补这一次静默判定，才不会把它
     * 当成「这个关键词没结果」跳过（2026-12-03）。</p>
     *
     * @return true 表示当前页面就是拦截页（并且状态已置位）
     */
    private boolean detectAccountBlocked(String scene) {
        if (accountBlocked) {
            return true;
        }
        if (!AccountBlockGuard.isBlockedPage("zhilian", page)) {
            return false;
        }
        String url = AccountBlockGuard.safeUrl(page);
        accountBlocked = true;
        accountBlockedUrl = url;
        accountBlockedUntil = AccountBlockGuard.parseRestoreTime(page);
        log.error("[智联] 在【{}】命中账号级封禁（403），立即停止整轮，不再换关键词重试：{}",
                scene, AccountBlockGuard.shortUrl(url));
        if (accountBlockedUntil > 0) {
            log.warn("[智联] 站点页面给出的解封时间：{}（冷却将按此设置，而非固定 8 小时）",
                    java.time.LocalDateTime.ofInstant(
                            java.time.Instant.ofEpochMilli(accountBlockedUntil),
                            java.time.ZoneId.systemDefault()));
        }
        sendProgress("智联账号被限制访问（403），本次任务立即停止，请勿重启重试", null, null);
        return true;
    }

    /** 每处理多少个岗位复核一次验证页 */
    private static final int VERIFY_PROBE_INTERVAL = 5;
    private int verifyProbeCounter = 0;

    /**
     * 每扫描多少个岗位汇报一次进度。
     * <p>智联单屏 20~80 个岗位，绝大多数会被黑名单/方向/学历/薪资过滤掉，
     * 界面上只有一串"跳过"，看着像卡死。每 10 个汇报一次足够让人知道还在跑。</p>
     */
    private static final int SCAN_REPORT_INTERVAL = 10;

    /**
     * 进度回调接口
     */
    @FunctionalInterface
    public interface ProgressCallback {
        void accept(String message, Integer current, Integer total);
    }

    /**
     * 准备工作：加载配置、初始化数据
     */
    public void prepare() {
        // 每轮用 config 表最新值重建风控参数，下一轮自动生效
        if (riskConfig != null) {
            riskGuard = new RiskGuard("zhilian", "智联招聘", riskConfig.snapshot());
        }
        log.info("智联招聘准备工作开始...");
        resultList.clear();
        isLimit = false;
        localQuotaHit = false;
        quotaCheckCounter = 0;
        // 封禁状态按轮复位：上一轮撞过 403，这里不清掉的话本轮第一个检查点就会直接抛
        accountBlocked = false;
        accountBlockedUrl = "";
        accountBlockedUntil = 0L;
        // -1 = 下一轮第一次投递时重新从库里读基数（不要沿用上一轮的值）
        cachedTodayCount = -1L;
        // 去重集合的加载：本类是 prototype 作用域，每轮都是新实例，
        // 所以这个 if 实际每轮命中一次 —— 每轮一次全表 selectList（库里 ~1000 行，毫秒级），
        // 相对一轮几分钟的投递完全可忽略，因此不额外做跨轮缓存。
        // 注意：本轮新投出去的岗位会在 markDelivered 里补进集合，
        // 所以"同一轮内投完又被别的关键词刷出来"也能被拦住。
        if (deliveredKeys == null) {
            deliveredKeys = new java.util.HashSet<>(zhilianService.listDeliveredTitleCompanyKeys());
            log.info("已加载 {} 条「已投递」记录用于去重（本次不再重复扫描这些岗位）", deliveredKeys.size());
        }
        log.info("智联招聘准备工作完成");
    }

    /** 本次任务是否因"今日投递已达上限"而结束（供 service 生成准确的结果文案） */
    public boolean isLimitReached() {
        return isLimit;
    }

    /**
     * 结束原因是<b>我们自己的日上限</b>（{@link #DAILY_DELIVERY_QUOTA}），
     * 而不是站点弹的"今日已达上限"。
     *
     * <p>两者都要收尾，但文案必须分开：站点提示意味着"账号额度真的用完了，
     * 今天不能再投"；我们的日上限只是"按用户设定到此为止，站点可能还有额度"。
     * 混成一句话会让用户误判明天还能不能投。</p>
     */
    public boolean isLocalQuotaReached() {
        return isLimit && localQuotaHit;
    }

    /**
     * 本次运行因为「库里已投递」而跳过的卡片数。
     * <p>收尾报告里要带上这个数：不然"投递 0 个"会让人以为是筛选太严或程序坏了，
     * 实际可能是这一屏全是早就投过的老岗位 —— 这是两件完全不同的事。</p>
     */
    public int getAlreadyDeliveredSkips() {
        return alreadyDeliveredSkips;
    }

    /**
     * 执行投递任务
     * @return 投递数量
     */
    public int execute() {
        log.info("智联招聘投递任务开始...");
        long startTime = System.currentTimeMillis();
        // 复位风控计数（单次上限 / 连续失败）
        riskGuard.reset();
        // 每轮重新加载黑名单缓存（统一黑名单在「本地判定」维护，含平台历史数据）
        blackTypeCache.clear();
        // 风控等待（退避/过验证/批次休整）期间也要打心跳，否则会被卡死看门狗误判
        riskGuard.setHeartbeat(() -> {
            if (playwrightManager != null) {
                playwrightManager.heartbeat("zhilian");
            }
        });
        // 批次休整 / 等待验证期间响应停止指令
        riskGuard.setStopChecker(this::shouldStop);
        verifyProbeCounter = 0;

        try {
            // 遍历所有关键词进行投递；地区支持多选时，每个城市各跑一轮
            // 每次"重新导航一次搜索页"之前都要随机停顿，第一轮除外。
            // 智联的间隔原来只挂在 loadMoreByScroll 上，每词只取 1 屏时那段几乎执行不到，
            // 换关键词就变成零间隔连发导航 —— 跟猎聘被弹验证页的行为特征一样。
            int navigationCount = 0;
            // 2026-12-14：搜索维度 = 关键词 × 城市 × 工作年限 × 学历 × 活跃度 × 薪资。
            // 站点筛选只认单值，把配置的每一档都当成独立维度展开，保证每一档都被真正检索到。
            // 职责拆分（用户定稿）：
            //   * 平台配置（zhilian_config）→ 只管【搜索】，决定站点 URL 带哪些筛选参数；
            //   * 本地判定配置（local_filter_config）→ 只管【投不投】，在 matchesXxx 里判。
            // 所以展开维度取自 config。
            //
            // 活跃度仍然不参与展开：智联搜索 URL 只有 el/we/sl，没有活跃度参数，
            // 展开它只会让同一组条件重复请求（结果完全相同）。
            java.util.List<com.offerpilot.worker.utils.SearchCombos.Combo> combos =
                    com.offerpilot.worker.utils.SearchCombos.expand(
                            config.getKeywords(), resolveCityCodes(),
                            com.offerpilot.application.service.LocalFilterService.split(config.getExperience()),
                            com.offerpilot.application.service.LocalFilterService.split(config.getDegree()),
                            java.util.List.of(),
                            com.offerpilot.worker.utils.SearchCombos.splitSalaryValues(config.getSalary()));
            log.info("[智联] 搜索组合展开：{} 个组合（关键词{} × 城市{} × 经验{} × 学历{} × 薪资{}；维度取自平台筛选配置）",
                    combos.size(),
                    config.getKeywords() == null ? 0 : config.getKeywords().size(),
                    resolveCityCodes().size(),
                    Math.max(1, com.offerpilot.application.service.LocalFilterService.split(config.getExperience()).size()),
                    Math.max(1, com.offerpilot.application.service.LocalFilterService.split(config.getDegree()).size()),
                    Math.max(1, com.offerpilot.worker.utils.SearchCombos.splitSalaryValues(config.getSalary()).size()));
            int totalCombos = combos.size();
            if (totalCombos == 0) {
                sendProgress("未配置关键词，执行结束", null, null);
                return resultList.size();
            }
            // 分批轮转：一圈可能上千个组合，一轮只跑 MAX_COMBOS_PER_ROUND 个，
            // 游标在每跑完一个组合后推进一位 —— 中途停止也不会把没跑的组合永久跳过。
            int startIdx = cursorService.get(COMBO_CURSOR_KEY, 0) % totalCombos;
            int runCount = Math.min(MAX_COMBOS_PER_ROUND, totalCombos);
            if (runCount < totalCombos) {
                log.info("[智联] 本轮按轮转取 {} 个组合（全量 {} 个，从第 {} 个开始），剩余下一轮继续",
                        runCount, totalCombos, startIdx + 1);
            }
            for (int ci = 0; ci < runCount; ci++) {
                if (shouldStop() || isLimit) {
                    sendProgress("用户取消投递", null, null);
                    break;
                }
                int idx = (startIdx + ci) % totalCombos;
                com.offerpilot.worker.utils.SearchCombos.Combo combo = combos.get(idx);
                // 投满一批会自动休整后继续，任务不结束
                riskGuard.canDeliver();
                if (navigationCount++ > 0) {
                    riskGuard.pauseBetweenKeywords(this::shouldStop);
                    if (shouldStop() || isLimit) {
                        break;
                    }
                }
                deliverByKeyword(combo);
                cursorService.set(COMBO_CURSOR_KEY, (idx + 1) % totalCombos);
            }

            long duration = System.currentTimeMillis() - startTime;
            String message = String.format("智联招聘投递完成，共投递%d个岗位，用时%s",
                resultList.size(), formatDuration(duration));
            log.info(message);
            sendProgress(message, null, null);

            if (!resultList.isEmpty()) {
                log.info("新投递公司如下:");
                resultList.forEach(job -> log.info(job.toString()));
            } else {
                log.info("未投递新的岗位...");
            }

        } catch (AccountBlockedException blocked) {
            // 账号级封禁不是「投递出现异常」：不重试、不续跑，直接结束整轮，
            // 由 ZhilianJobService 记账并写封禁冷却（2026-12-03）
            log.error("智联命中账号级封禁（403），本次任务立即停止", blocked);
            sendProgress("智联账号被限制访问（403），本次任务立即停止，请勿重启重试", null, null);
        } catch (Exception e) {
            log.error("智联招聘投递过程出现异常", e);
            sendProgress("投递出现异常: " + e.getMessage(), null, null);
        } finally {
            // 收尾清理：任务结束时页面上最后一个"已向对方发送简历和打招呼语"浮层
            // 会一直挂在那里（站点不会自动关），用户看到的就是"弹出的窗口不会自己取消掉"。
            // 这里在任务结束/异常/用户停止的所有出口都清一次。
            dismissDeliveryModal(0);
        }

        return resultList.size();
    }

    /**
     * 扫描智联消息中心，把平台标记为「不合适」的会话对应的公司写进黑名单。
     *
     * <p>与猎聘不同，智联的消息页（{@code i.zhaopin.com/im}）有平台自带的分类标签：
     * 全部 / 未读 / 新招呼 / 沟通中 / <b>不合适</b>。直接读「不合适」这个分类，
     * 比用关键词猜准得多——这是平台自己给出的结论，不会把「不好意思」误判成拒绝。
     *
     * <p>页面结构（2026-12-01 实测）：
     * <ul>
     *   <li>会话条目 {@code .im-session-item}</li>
     *   <li>公司名 {@code .im-session-item__company-name}（独立字段，不是拼接的）</li>
     *   <li>岗位 {@code .im-session-item__job}</li>
     *   <li>最后消息 {@code .im-session-item__preview-text}</li>
     * </ul>
     *
     * <p>注意：会话里的公司名常是截断的短名（「北京直朴阳光健康」），
     * 而搜索列表里是全名（「北京直朴阳光健康科技有限公司」）。
     * 因为黑名单匹配用的是 contains，短名反而更容易命中，不需要补齐全名。
     *
     * <p>所有异常都吞掉：拉黑失败不该让一次成功的投递变成失败。
     *
     * @return 本次新增的黑名单公司数
     */
    public int syncBlacklistFromChats() {
        if (page == null) {
            log.warn("[智联] 页面不可用，跳过消息中心扫描");
            return 0;
        }

        int added = 0;
        try {
            sendProgress("正在扫描智联消息中心，自动整理黑名单…", null, null);

            page.navigate("https://i.zhaopin.com/im", new Page.NavigateOptions().setTimeout(30000));
            PlaywrightUtil.sleep(8);

            // 切到「不合适」分类：这是平台侧已经判定过的结论，优先使用
            boolean switched = false;
            try {
                Locator tabs = page.locator(".im-side-panel-tabs__tab");
                int tabCount = tabs.count();
                for (int i = 0; i < tabCount; i++) {
                    String text = tabs.nth(i).textContent();
                    if (text != null && text.trim().equals("不合适")) {
                        tabs.nth(i).click();
                        PlaywrightUtil.sleep(4);
                        switched = true;
                        break;
                    }
                }
            } catch (Exception e) {
                log.debug("[智联] 切换「不合适」分类失败：{}", e.getMessage());
            }
            if (!switched) {
                log.info("[智联] 未找到「不合适」分类，跳过扫描");
                return 0;
            }

            Locator items = page.locator(".im-session-item");
            int count = items.count();
            if (count == 0) {
                log.info("[智联]「不合适」分类下没有会话");
                sendProgress("消息中心里没有被标记为不合适的公司", null, null);
                return 0;
            }
            log.info("[智联]「不合适」分类共 {} 条会话，开始写入黑名单", count);

            java.util.Set<String> existing = blacklistService == null
                    ? java.util.Collections.emptySet()
                    : blacklistService.getCompanies(BlacklistService.PLATFORM_ZHILIAN);

            for (int i = 0; i < count; i++) {
                try {
                    Locator item = items.nth(i);

                    Locator companyEl = item.locator(".im-session-item__company-name");
                    if (companyEl.count() == 0) {
                        continue;
                    }
                    String company = RejectPhrases.cleanCompanyName(companyEl.first().textContent());
                    if (!RejectPhrases.isUsableCompanyName(company)) {
                        continue;
                    }

                    final String finalCompany = company;
                    if (existing.stream().anyMatch(v -> v.contains(finalCompany) || finalCompany.contains(v))) {
                        continue;
                    }

                    if (blacklistService != null
                            && blacklistService.add(BlacklistService.PLATFORM_ZHILIAN,
                                    BlacklistService.TYPE_COMPANY, finalCompany)) {
                        added++;
                        String job = "";
                        try {
                            Locator jobEl = item.locator(".im-session-item__job");
                            job = jobEl.count() > 0 ? jobEl.first().textContent() : "";
                        } catch (Exception e) {
                            // 岗位名只用于日志展示，读不到不影响拉黑本身，但留条 debug 便于对账
                            log.debug("[智联] 读取黑名单会话岗位名失败（不影响拉黑）: {}", e.getMessage());
                        }
                        log.info("[智联] 自动加入黑名单：{}（岗位：{}）", finalCompany, job);
                    }
                } catch (Exception e) {
                    log.debug("[智联] 解析第 {} 条会话失败：{}", i, e.getMessage());
                }
            }

            String msg = added > 0
                    ? String.format("黑名单已更新：新增 %d 家被标记为不合适的公司", added)
                    : "没有新的不合适记录，黑名单未变更";
            sendProgress(msg, null, null);

        } catch (Exception e) {
            log.warn("[智联] 消息中心扫描失败（不影响投递结果）：{}", e.getMessage());
        }
        return added;
    }

    /**
     * 按关键词投递（含翻页）
     */
    private void deliverByKeyword(com.offerpilot.worker.utils.SearchCombos.Combo combo) {
        if (isLimit) {
            return;
        }
        String keyword = combo == null ? "" : combo.keyword;
        String cityCode = combo == null ? "" : combo.city;

        try {
            log.info("开始投递关键词: {}", keyword);
            sendProgress("正在搜索关键词: " + keyword, null, null);

            // 页面要是被关掉了，先重建再导航：否则后面每一步都只会抛 TargetClosedError
            // 重建彻底失败直接抛出，不再让下面 catch 再试一遍（避免"2次+2次"重复重建）
            if (!ensurePageAlive()) {
                throw new IllegalStateException("智联浏览器页面不可用且重建失败");
            }

            // 直接带着关键词打开搜索结果页（新版站点是 /jobs/?jl=城市&pageMode=search&kw=关键词），
            // 比"在搜索框里打字 + 回车"稳定：站点改版后回车经常不触发跳转，页面会停在热门职位页。
            String searchUrl = buildSearchUrl(keyword, cityCode,
                    combo == null ? null : combo.experience,
                    combo == null ? null : combo.degree,
                    combo == null ? null : combo.salary);
            log.info("搜索地址: {}", searchUrl);
            // 换关键词/换城市会 navigate 到新页面，旧页面的弹窗会被浏览器丢弃，
            // 但同一页面内投下一个时遮罩会残留，所以切页前也清一次（防御性）。
            dismissDeliveryModal(0);
            page.navigate(searchUrl);
            PlaywrightUtil.sleep(3);

            // 账号级封禁必须先于「列表没出来」的兜底逻辑判断：
            // 403 页面上当然没有岗位卡片，按旧逻辑会被当成「搜索无结果」跳过，
            // 然后换下一个关键词继续发请求（2026-12-03 前的行为）。
            checkAccountBlocked("搜索结果页");

            try {
                page.waitForSelector(CARD_SELECTOR, new Page.WaitForSelectorOptions().setTimeout(15000));
            } catch (Exception e) {
                // 列表没出来有两种可能：真的没结果，或者被弹到了人机验证页。
                // 后者必须先让人工过验证，否则后面每个关键词都会这样失败。
                // 封禁是第三种：它既不是「没结果」也不是「过验证」，必须硬停。
                checkAccountBlocked("搜索结果页（列表未渲染）");
                if (riskGuard.isVerifyPage(page)) {
                    boolean passed = riskGuard.waitForVerify(page, this::shouldStop,
                            msg -> sendProgress(msg, null, null));
                    if (passed) {
                        // 验证过了，重新加载搜索页再试一次
                        page.navigate(searchUrl);
                        PlaywrightUtil.sleep(3);
                        // 过完验证的这次重载也可能直接落到拦截页（验证通过≠账号恢复）
                        checkAccountBlocked("验证后重载");
                        try {
                            page.waitForSelector(CARD_SELECTOR, new Page.WaitForSelectorOptions().setTimeout(15000));
                        } catch (Exception retryErr) {
                            log.warn("验证通过后仍等不到岗位列表，跳过关键词【{}】", keyword);
                            return;
                        }
                    } else {
                        // waitForVerify 只在用户点停止时返回 false，此时结束本次任务
                        sendProgress("已停止等待智联安全验证，任务结束", null, null);
                        return;
                    }
                } else {
                    log.warn("等待岗位列表超时，跳过当前关键词（搜索无结果）");
                    return;
                }
            }

            // 逐屏投递：新版智联是"滚动加载更多"（SSR 数据里是 pageIndex / pageSize=20 / hasMore / loadingMore），
            // 页面上并没有"下一页"按钮，所以这里滚到底触发加载，直到没有更多数据 / 达到上限 / 用户停止。
            int round = 1;
            int cursor = 0; // 已处理到的卡片下标，保证每次只投新增的那一批
            // 连续多少屏颗粒无收（0 投递）。达到 MAX_IDLE_SCREENS 就提前结束该关键词，
            // 见 MAX_IDLE_SCREENS 的注释：深池子挖到底，浅池子不空转。
            int idleScreens = 0;
            while (round <= MAX_PAGES_PER_KEYWORD) {
                if (shouldStop() || isLimit) {
                    sendProgress("用户取消投递", null, null);
                    return;
                }
                // 投满一批会自动休整后继续，任务不结束
                riskGuard.canDeliver();

                int cardCountBefore = countCards();
                if (cardCountBefore <= cursor) {
                    // 列表里没有待处理的新卡片，先滚一次看看能不能加载出来
                    if (!loadMoreByScroll(cardCountBefore)) {
                        log.info("关键词【{}】已无更多岗位，共投递{}个", keyword, resultList.size());
                        break;
                    }
                    cardCountBefore = countCards();
                    if (cardCountBefore <= cursor) {
                        log.info("关键词【{}】滚动后仍无新岗位，结束该关键词", keyword);
                        break;
                    }
                }

                log.info("关键词【{}】第 {} 屏：处理第 [{} , {}) 条", keyword, round, cursor, cardCountBefore);
                sendProgress(String.format("关键词【%s】第%d屏", keyword, round), round, MAX_PAGES_PER_KEYWORD);

                // 记录本屏开始前的投递数，用差值判断这一屏到底有没有产出
                int deliveredBeforeScreen = resultList.size();
                int handledTo = deliverRange(keyword, cursor, cardCountBefore, cityCode);
                if (handledTo < 0) {
                    // 用户停止 / 达上限 / 页面异常，直接结束该关键词
                    return;
                }

                // 连续 N 屏颗粒无收就提前收尾（见 MAX_IDLE_SCREENS）。
                // 这是把 MAX_PAGES_PER_KEYWORD 从 5 提到 10 的配套：上限放宽给深池子，
                // 同时保证浅池子不会一路滚满 10 屏全是老岗位。
                int deliveredThisScreen = resultList.size() - deliveredBeforeScreen;
                if (deliveredThisScreen <= 0) {
                    idleScreens++;
                    if (idleScreens >= MAX_IDLE_SCREENS) {
                        log.info("关键词【{}】连续 {} 屏无投递产出，判定已挖到底，提前结束（第{}屏）",
                                keyword, idleScreens, round);
                        break;
                    }
                } else {
                    idleScreens = 0;
                }
                // 按"实际处理到哪"推进游标：卡片被列表回收时 deliverRange 会提前返回，
                // 用 cardCountBefore 会把没处理过的岗位直接跳过。
                cursor = Math.max(cursor, handledTo);
                // handledTo == cardCountBefore 有两种含义，必须区分开：
                //   1) 整屏都扫完了 —— 正常；
                //   2) 连续 3 个都没命中、被主动放弃 —— 见 MISS_STREAK_TO_SKIP_SLIDE。
                // 两者都会滚下一批，但日志含义不同，混在一起会让"为什么这一屏只投了 0 个"
                // 变得没法从日志里看出来。
                if (handledTo < cardCountBefore) {
                    log.info("关键词【{}】本屏只处理到第 {} 条（DOM 卡片数 {}），剩余部分靠后续滚动重新抓取",
                            keyword, handledTo, cardCountBefore);
                }

                // 已到本关键词的屏数上限：直接收尾，不再滚一次。
                // 只取 1 屏时这一步是净浪费 —— 滚动要 mouse.wheel 6 次 + 等 10 秒，
                // 换来的下一批岗位根本不会被处理（下一轮 while 就会退出）。
                if (round >= MAX_PAGES_PER_KEYWORD) {
                    log.info("关键词【{}】已达屏数上限（{}屏），结束该关键词", keyword, MAX_PAGES_PER_KEYWORD);
                    break;
                }

                // 滚到底加载下一批；没加载出新卡片就说明到底了
                if (!loadMoreByScroll(cardCountBefore)) {
                    log.info("关键词【{}】已无更多岗位（第{}屏），共投递{}个", keyword, round, resultList.size());
                    break;
                }
                round++;
            }

            log.info("关键词【{}】投递完成", keyword);
        } catch (AccountBlockedException blocked) {
            // 封禁不能被「这个关键词失败就跳过」的逻辑吞掉：换词只会继续给风控加证据
            throw blocked;
        } catch (Exception e) {
            // 页面上可能在这段时间才变成拦截页（等列表超时后才发现），
            // 异常本身只是超时 —— 兜底补一次静默判定，避免被当成「搜索无结果」跳过
            if (detectAccountBlocked("关键词异常兜底")) {
                throw new AccountBlockedException("zhilian", accountBlockedUrl);
            }
            String msg = e.getMessage() == null ? "" : e.getMessage();
            if (msg.contains("重建失败")) {
                // 进来时已经试过重建且失败，不再重复尝试（否则会出现"2次+2次"的白等）
                log.error("关键词【{}】浏览器不可用，本次任务无法继续", keyword);
                throw new IllegalStateException(msg, e);
            }
            if (isPageDead()) {
                // 浏览器被关掉/崩溃：不再只是记一条日志了事，重建后继续下一个关键词，
                // 否则整轮会在一张死页面上空转到结束（0 投递收尾）。
                log.warn("关键词【{}】投递时浏览器页面已关闭，尝试重建：{}", keyword, e.getMessage());
                sendProgress("浏览器已关闭，正在重建...", null, null);
                if (!recoverPageIfDead()) {
                    log.error("关键词【{}】浏览器多次重建失败，本次任务无法继续", keyword);
                    sendProgress("浏览器多次重建失败，本次任务结束", null, null);
                    throw new IllegalStateException("智联浏览器页面不可用且重建失败", e);
                }
                log.info("关键词【{}】浏览器已重建，继续下一个关键词", keyword);
            } else {
                log.error("投递关键词【{}】时出现异常", keyword, e);
            }
        }
    }

    /**
     * 统计当前列表已渲染的岗位卡片数量
     */
    private int countCards() {
        try {
            return page.locator(CARD_SELECTOR).count();
        } catch (Exception e) {
            return 0;
        }
    }

    /**
     * 滚动到底触发"加载更多"，返回是否加载出了新卡片。
     *
     * 新版智联搜索结果页是无限滚动，实测结论（2026-11 真机验证）：
     * - 页面上没有任何分页器（soupager / 上一页 / 下一页 / 加载更多 全部不存在）；
     * - 页面上也没有任何"内部可滚动"的元素（卡片父链 overflowY 全是 visible），
     *   滚动容器就是 window/body，所以 el.scrollTop 那种写法完全无效；
     * - 真正的触发方式是 window 滚到底 + 发 wheel 事件，站点会请求
     *   fe-api.zhaopin.com/c/i/search/positions 并追加一屏（实测 19 → 79 条）。
     *
     * 因此这里必须用 mouse.wheel 产生真实滚动事件，只靠 evaluate 改 scrollTop 不会触发懒加载。
     *
     * @param prevCount 滚动前的卡片数量
     * @return true 表示加载出了新卡片，可以继续投递下一屏
     */
    private boolean loadMoreByScroll(int prevCount) {
        // 滚动加载等价于翻页，是最容易被判定为爬虫的动作之一，先随机停一下
        riskGuard.pauseBetweenPages(this::shouldStop);
        for (int attempt = 0; attempt < 3; attempt++) {
            if (shouldStop() || isLimit) {
                return false;
            }

            try {
                // 1) 先把 window 滚到底（容器就是 body/window，实测无内部滚动元素）
                page.evaluate("() => window.scrollTo(0, document.documentElement.scrollHeight)");
                PlaywrightUtil.sleep(1);

                // 2) 鼠标移到列表区域再发 wheel：站点靠真实滚动事件触发懒加载
                try {
                    page.mouse().move(600, 500);
                } catch (Exception ignored) {
                }
                for (int i = 0; i < 6; i++) {
                    if (shouldStop() || isLimit) {
                        return false;
                    }
                    page.mouse().wheel(0, 1200);
                    PlaywrightUtil.sleep(1);
                }
            } catch (Exception e) {
                log.debug("滚动加载失败: {}", e.getMessage());
                return false;
            }

            // 3) 等新卡片渲染（一次加载一屏约 20 条，给足 10 秒）
            for (int i = 0; i < 10; i++) {
                PlaywrightUtil.sleep(1);
                int now = countCards();
                if (now != prevCount) {
                    // 变少也算"列表动了"：智联会把已经滚过去的卡片节点从 DOM 回收，
                    // 只认"数量增加"会把这种重渲染误判成"没加载出新岗位"，
                    // 然后白等 3 轮（每轮 10 秒）—— 实测就是这么空转的。
                    log.info("滚动后卡片数变化：{} → {}", prevCount, now);
                    // 等卡片数量稳定，避免刚渲染一半就开始点击
                    PlaywrightUtil.sleep(2);
                    return true;
                }
                if (shouldStop() || isLimit) {
                    return false;
                }
            }
            log.info("第 {} 次滚动卡片数无变化（当前 {} 条），重试", attempt + 1, countCards());
        }
        return false;
    }

    /**
     * 记一次"没命中"，并判断是否该放弃当前整屏、滚动加载新的一批岗位。
     *
     * <p>调用点必须写成 {@code if (abandonSlide(...)) return to;} ——
     * 返回 {@code to} 是给 {@link #deliverRange} 调用方的约定：游标直接推到本屏末尾，
     * 由调用方滚动加载下一批新岗位。这里返回 {@code to} 而不是 {@code -1} 是关键：
     * 用 -1 会被上层当成"用户停止 / 达上限 / 页面异常"，直接结束整个关键词。</p>
     *
     * <p>被放弃的那些卡片不会"丢"：游标已经推过它们，后续滚动加载的是新的一批岗位，
     * 本来也扫不到它们了。这正是用户要的效果 —— 与其在一屏垃圾岗位上逐条扫完，
     * 不如赶紧换一批。</p>
     *
     * @param missStreak 连续未命中计数（用数组当可变 int）
     * @param to         本屏结束下标（不含）
     * @param keyword    当前关键词（日志用）
     * @param index      当前卡片下标（日志用）
     * @param reason     本次未命中的原因（日志用）
     * @return true 表示已达到阈值，调用方应立即 {@code return to;}
     */
    private boolean abandonSlide(int[] missStreak, int to, String keyword, int index, String reason) {
        if (++missStreak[0] < MISS_STREAK_TO_SKIP_SLIDE) {
            return false;
        }
        log.info("关键词【{}】连续 {} 个岗位全部被过滤（最后一个第 {} 个，原因：{}），"
                        + "提前放弃本屏剩余 {} 个，滚动加载新一批",
                keyword, missStreak[0], index, reason, Math.max(0, to - index - 1));
        sendProgress(String.format("【%s】连续 %d 个岗位未命中，跳到下一批岗位", keyword, missStreak[0]),
                null, null);
        return true;
    }

    /**
     * 投递 [from, to) 区间内的岗位卡片。
     *
     * 新版站点布局：左侧是岗位卡片列表(div.job-card)，点击卡片后右侧才出现详情面板，
     * 面板里的"立即投递"(button.job-detail-summary__apply) 才是真正的投递入口。
     * 旧版是卡片上直接带投递按钮，改版后必须"先点卡片、再点详情面板按钮"。
     *
     * 无限滚动的场景里卡片总数只会越来越多，必须用游标区间，
     * 否则每轮都从 0 开始会把同一批岗位重复投一遍（既浪费请求又可能被判异常）。
     *
     * @param from 起始下标（含）
     * @param to   结束下标（不含）
     * @param cityCode 本次搜索用的城市码（地域过滤只在对应城市生效）
     * @return 已处理到的下一个下标（>=0）；-1 表示用户停止 / 已达上限 / 页面级异常。
     *         <b>返回 {@code to} 表示本屏被"连续未命中"提前放弃</b>，
     *         调用方会据此滚动加载新一批岗位（见 {@link #MISS_STREAK_TO_SKIP_SLIDE}）。
     */
    private int deliverRange(String keyword, int from, int to, String cityCode) {
        try {
            if (checkIsLimit()) {
                // checkIsLimit 内部已发了"已达上限，任务结束"的进度，这里不再重复一条
                return -1;
            }

            if (from >= to) {
                return from;
            }
            log.info("本轮处理岗位区间: [{} , {})", from, to);
            // 进度打点：智联绝大多数岗位都会被黑名单/方向/学历/薪资过滤掉，界面上只有
            // 一串"跳过"日志，看着就像卡死。每扫 SCAN_REPORT_INTERVAL 个岗位汇报一次
            // "已扫描 x/y，投递 z"，用户就不会误判卡死而去点停止。
            int scanned = 0;
            int deliveredThisRange = 0;
            // 连续"没命中"计数：被任意过滤闸跳过就 +1，投递成功就清零。
            // 用数组是因为要跨 continue 分支累加，而 int 在 lambda/helper 里没法按引用传。
            int[] missStreak = {0};

            int next = from;
            for (int i = from; i < to; i++) {
                // 默认按"已处理"推进：continue 的分支也要算，否则游标不前进会重复处理同一批
                next = i + 1;
                // 每张卡片打一次进度心跳：卡死看门狗靠它区分"页面慢"和"线程卡死"
                if (playwrightManager != null) {
                    playwrightManager.heartbeat("zhilian");
                }
                if (shouldStop()) {
                    sendProgress("用户取消投递或已达上限", null, null);
                    return -1;
                }

                // 智联的列表会回收已经滚过去的卡片节点（实测同一屏里卡片数会在 100/180/240 之间跳），
                // 按绝对下标取 nth(i) 时若元素不存在，Playwright 会一直等到 5 秒超时才报错。
                // 先看一眼当前真实卡片数，越界直接结束本屏，别白等。
                int liveCards = countCards();
                if (i >= liveCards) {
                    log.info("卡片已不足：目标第 {} 个，当前 DOM 只有 {} 张（列表回收），结束本屏，稍后滚动再取", i, liveCards);
                    return i;
                }

                String jobTitle = "";
                String companyName = "";
                try {
                    Locator card = page.locator(CARD_SELECTOR).nth(i);

                    jobTitle = safeGetText(card, ".job-card__title-main");
                    String salary = safeGetText(card, ".job-card__salary");
                    companyName = safeGetText(card, ".job-card__company-name");
                    String location = safeGetText(card, ".job-card__location span");
                    String degree = safeGetText(card, "span.job-card__skill-tag >> nth=0");
                    String experience = safeGetText(card, "span.job-card__skill-tag >> nth=1");

                    // 黑名单：公司名或岗位名命中就跳过（不用打开详情面板，省时间）
                    if (hitBlacklist(jobTitle, companyName)) {
                        log.info("岗位【{}】/公司【{}】命中黑名单，跳过", jobTitle, companyName);
                        if (abandonSlide(missStreak, to, keyword, i, "命中黑名单")) return to;
                        continue;
                    }

                    // 库里已投递的去重（2026-11-29）：卡片层直接跳过，不做任何后续判定。
                    // 这是本屏最快的一个出口 —— 实测同一批老岗位会被重复过滤 7 次以上，
                    // 每条约 0.33 秒，一屏 20 条大半是它们。放在黑名单之后、方向判定之前，
                    // 因为方向判定要走 JobRelevance 的完整匹配，比一次 HashSet.contains 贵。
                    if (isAlreadyDelivered(jobTitle, companyName)) {
                        alreadyDeliveredSkips++;
                        log.debug("岗位【{}】/公司【{}】库里已投递过，跳过", jobTitle, companyName);
                        if (abandonSlide(missStreak, to, keyword, i, "库里已投递过")) return to;
                        continue;
                    }

                    // 地域过滤（可选）：智联城市筛选只到地级市，选保定会连带雄安全部区县。
                    // 想"只投容城"时用 areaFilter 精确收口，地域文案必须命中白名单之一。
                    //
                    // areaFilterScope 限定"搜的是哪个城市才启用"：用户是「北京+深圳+…
                    // +容城县」多选，全局白名单会顺手把北京等城市的结果全部判掉。
                    if (areaFilterActive(cityCode)) {
                        boolean hit = location != null && config.getAreaFilter().stream()
                                .anyMatch(k -> k != null && !k.isEmpty() && location.contains(k));
                        if (!hit) {
                            log.info("岗位【{}】/公司【{}】地域【{}】不在指定范围{}，跳过",
                                    jobTitle, companyName, location, config.getAreaFilter());
                            if (abandonSlide(missStreak, to, keyword, i, "地域不在范围")) return to;
                            continue;
                        }
                    }

                    // 方向闸门（2026-12-09 语义调整）：从"排除"改为"投递方向白名单"。
                    // 标题必须命中配置的方向词之一；不投的（外包/销售/某公司）交给黑名单。
                    String relevanceSkip = null;
                    com.offerpilot.application.entity.LocalFilterConfigEntity zlf = lf();
                    if (zlf.getRelevance() == null || zlf.getRelevance() == 1) {
                        relevanceSkip = JobRelevance.directionSkipReason(
                                jobTitle, com.offerpilot.application.service.LocalFilterService.split(zlf.getRelevanceInclude()));
                    }
                    // 泛技术岗 JD 二次确认（2026-12-04）：标题看不出是不是 AI 岗时，
                    // 先不在这里判死，等详情面板加载后读 JD 正文再定。
                    // 豁免范围见 JobRelevance.shouldExemptForJdConfirm：
                    // 「未命中技术方向」和「专员」放行，其余硬排除（销售/外包/经理/测试…）照常拦。
                    boolean needJdConfirm = JobRelevance.needsAiContext(jobTitle);
                    if (needJdConfirm && JobRelevance.shouldExemptForJdConfirm(relevanceSkip)) {
                        relevanceSkip = null;
                    }
                    if (relevanceSkip != null) {
                        log.info("岗位【{}】/公司【{}】{}，跳过", jobTitle, companyName, relevanceSkip);
                        if (abandonSlide(missStreak, to, keyword, i, relevanceSkip)) return to;
                        continue;
                    }

                    // 学历兜底：URL 上的 el 参数站点经常不认（实测配 本科/大专 仍会返回硕士岗），
                    // 所以按卡片上的学历文案再筛一遍，否则"学历没兜住"。
                    if (!matchesDegreeFilter(degree)) {
                        log.info("岗位【{}】学历【{}】不在配置范围({})内，跳过", jobTitle, degree, config.getDegree());
                        if (abandonSlide(missStreak, to, keyword, i, "学历不符")) return to;
                        continue;
                    }

                    // 工作年限：搜索 URL 不再带 we（年限一进 URL，智联的相关性排序就被筛塌，
                    // 搜出来的全是沾边岗），改按卡片上的年限文案本地判断。
                    if (!matchesExperienceFilter(experience)) {
                        log.info("岗位【{}】工作年限【{}】不在配置范围({})内，跳过", jobTitle, experience, config.getExperience());
                        if (abandonSlide(missStreak, to, keyword, i, "工作年限不符")) return to;
                        continue;
                    }

                    // 薪资范围：平台页的薪资只负责搜索；这里按「本地判定」的投递薪资做最终判定
                    if (!matchesSalaryFilter(salary)) {
                        log.info("岗位【{}】薪资【{}】不在投递期望 {} - {}k 内，跳过",
                                jobTitle, salary, lf().getSalaryMin(), lf().getSalaryMax());
                        if (abandonSlide(missStreak, to, keyword, i, "薪资不符")) return to;
                        continue;
                    }

                    // 上一轮可能还有残留遮罩，先清掉再点，否则 click 会被拦截。
                    // 传 0：这里只是清残留，不等它新弹出来
                    dismissDeliveryModal(0);

                    // 风控闸门：投满一批会自动休整后继续（任务不结束），再按随机间隔降速。
                    // 打开详情面板本身就是一次请求，间隔只管"要点卡片"的岗位，
                    // 被黑名单/薪资过滤掉的岗位不计入节奏，不会无谓拖慢。
                    riskGuard.canDeliver();
                    riskGuard.pauseBetweenJobs(this::shouldStop);

                    // 点开卡片，右侧异步加载详情面板。
                    // 真机上出现过 click 被残留遮罩拦截、白等满 15 秒才报 Timeout 的情况，
                    // 所以这里把超时收窄到 5 秒，并在失败时先清一次遮罩再重试一次，
                    // 只有两次都失败才真正跳过这个岗位 —— 避免一个残留弹窗拖垮整轮投递。
                    boolean cardClicked = false;
                    for (int attempt = 0; attempt < 2 && !cardClicked; attempt++) {
                        try {
                            card.click(new Locator.ClickOptions().setTimeout(5000));
                            cardClicked = true;
                        } catch (Exception clickErr) {
                            if (attempt == 0) {
                                log.debug("卡片点击被拦截，清理浮层后重试：{}", firstLine(clickErr.getMessage()));
                                dismissDeliveryModal(0);
                                PlaywrightUtil.sleep(1);
                            } else {
                                throw clickErr;
                            }
                        }
                    }
                    PlaywrightUtil.sleep(2);

                    Locator applyBtn = page.locator("button.job-detail-summary__apply").first();
                    if (applyBtn.count() == 0) {
                        log.info("岗位【{}】未找到立即投递按钮，跳过", jobTitle);
                        if (abandonSlide(missStreak, to, keyword, i, "无投递按钮")) return to;
                        continue;
                    }

                    String btnText = "";
                    try {
                        btnText = applyBtn.innerText();
                    } catch (Exception ignored) {
                    }
                    if (btnText != null && (btnText.contains("已投递") || btnText.contains("继续沟通"))) {
                        log.info("岗位【{}】已投递过，跳过", jobTitle);
                        if (abandonSlide(missStreak, to, keyword, i, "已投递过")) return to;
                        continue;
                    }

                    // 活跃度筛选：只有打开详情面板才能看到发布者的活跃状态
                    // 实测（2026-11）：真正的活跃信号只在这两个元素上——
                    //   .job-detail-publisher__online        → "在线"
                    //   .job-detail-publisher__activity-tag  → "今日活跃" / "今日回复50+次" / "6分钟前回复"
                    // 之前读整个 .jobs-split-page 面板文本，里面混着"今日发布"（职位发布时间，不是活跃度），
                    // 会让"今日活跃"永远误判命中，等于筛选没生效。
                    String cfgActivity = lf().getActivity();
                    if (cfgActivity != null && !cfgActivity.trim().isEmpty()) {
                        String activityText = readPublisherActivity();
                        if (!matchesActivityFilter(activityText)) {
                            log.info("岗位【{}】发布者不满足活跃度要求({})，活跃信号【{}】，跳过",
                                    jobTitle, cfgActivity, activityText);
                            if (abandonSlide(missStreak, to, keyword, i, "活跃度不达标")) return to;
                            continue;
                        }
                    }

                    // 泛技术岗 JD 二次确认：标题只写「开发工程师/算法工程师/技术专员」
                    // 这类泛岗位词、看不出 AI 属性时，按详情正文里有没有明确 AI 信号决定。
                    // 2026-12-17：读不到正文不再默认放行 —— 选择器实测已对不上当前页面时，
                    // 原来的"空正文放行"等于把泛岗位词变成万能通行证（12-17 当天 17/21 个
                    // 智联投递都是这么进来的），现在空正文和 JD 无 AI 信号一样直接跳过。
                    if (needJdConfirm) {
                        String jdText = readJobDescription();
                        String jdSkip = jdConfirmSkipReason(jdText);
                        if (jdSkip != null) {
                            log.info("岗位【{}】泛技术岗{}，跳过（JD 长度 {}）", jobTitle,
                                    "JD正文读取失败".equals(jdSkip) ? "但读不到 JD 正文" : "但 JD 无 AI 信号",
                                    jdText == null ? 0 : jdText.length());
                            if (abandonSlide(missStreak, to, keyword, i, jdSkip)) return to;
                            continue;
                        }
                    }

                    String jobLink = null;
                    try {
                        jobLink = page.locator("a[href*='jobdetail/']").first().getAttribute("href");
                    } catch (Exception ignored) {
                    }
                    String jobId = extractJobIdFromLink(jobLink);

                    collectJob(jobId, jobTitle, jobLink, salary, location, experience, degree, companyName);

                    applyBtn.click(new Locator.ClickOptions().setTimeout(15000));
                    PlaywrightUtil.sleep(2);

                    // 投递后智联会弹"打招呼/投递成功"浮层，遮罩会拦截后续点击，必须关掉。
                    // 传 3：站点弹层有 1~3 秒延迟，给足等待时间再判，否则会漏判（详见方法注释）
                    dismissDeliveryModal(3);

                    if (checkIsLimit()) {
                        sendProgress("用户取消投递或已达上限", null, null);
                        return -1;
                    }

                    markDelivered(jobId, jobTitle, companyName, salary, experience, degree);
                    riskGuard.onDelivered();
                    deliveredThisRange++;
                    // 投递成功 = 这一屏是有产出的，连续未命中归零，继续老老实实扫剩下的卡片
                    missStreak[0] = 0;
                } catch (AccountBlockedException blocked) {
                    // 封禁不是「这个岗位没投成」：继续下一个岗位就是在给风控加证据
                    throw blocked;
                } catch (Exception clickEx) {
                    // 注意：这里<b>不</b>计入 missStreak。抛异常代表"命中了对口岗位但投递过程失败"，
                    // 恰恰说明这一屏的岗位质量是对的，不该因为投递失败就判定"这屏没货"而放弃。
                    log.warn("岗位【{}】投递失败，继续下一个: {}", jobTitle, clickEx.getMessage());
                    // 连续失败达到阈值会退避一段时间：连着失败通常说明已经被限流
                    riskGuard.onFailure(this::shouldStop);
                }

                // 扫描进度汇报：不是"每投一个报一次"（投递本身已有日志），
                // 而是保证"看着像在动"，避免用户以为卡住而手动点停止。
                if (++scanned >= SCAN_REPORT_INTERVAL) {
                    scanned = 0;
                    sendProgress(String.format("已扫描 %d/%d 个岗位，本轮投递 %d 个",
                            i + 1 - from, to - from, deliveredThisRange), null, null);
                }

                // 每隔几个岗位复核一次是否被弹到验证页（读正文有 1.5 秒开销，不逐岗做）
                if (++verifyProbeCounter >= VERIFY_PROBE_INTERVAL) {
                    verifyProbeCounter = 0;
                    // 先分封禁（硬停）再分验证页（等人工）：403 用「等验证」去处理会一直空转
                    checkAccountBlocked("岗位列表");
                    if (riskGuard.isVerifyPage(page)) {
                        boolean passed = riskGuard.waitForVerify(page,
                                this::shouldStop,
                                msg -> sendProgress(msg, null, null));
                        if (!passed) {
                            sendProgress("智联触发安全验证，任务已停止", null, null);
                            return -1;
                        }
                    }
                }
            }
            // 本屏收尾也报一次，让"整屏扫完投了几个"有明确结论
            if (to > from) {
                sendProgress(String.format("本屏扫描完成：%d 个岗位，投递 %d 个", to - from, deliveredThisRange), null, null);
            }

            return next;
        } catch (AccountBlockedException blocked) {
            // 透传给 execute()：这条不能被下面的「保存页面并返回 -1」吞掉，
            // 否则封禁会被降级成「本屏失败，滚下一屏」（2026-12-03）
            throw blocked;
        } catch (Exception e) {
            // 同上的兜底：投递过程中页面被换成拦截页时，异常只是一次点击超时，
            // 不补判定就会被记成「本屏失败，滚下一屏」继续发请求
            if (detectAccountBlocked("投递异常兜底")) {
                throw new AccountBlockedException("zhilian", accountBlockedUrl);
            }
            log.error("投递当前页面失败", e);
            try {
                saveCurrentPageHtml();
                log.info("已保存当前页面到 src/main/java/com/offerpilot/worker/zhilian/page.html 以便排查");
            } catch (Exception saveEx) {
                log.warn("保存当前页面HTML失败: {}", saveEx.getMessage());
            }
            return -1;
        }
    }

    /**
     * 检查是否达到投递上限。
     *
     * 原来写的是 XPath "//div[@class='a-job-apply-workflow']"，
     * 要求 class 属性**恰好等于**该值；但站点上这个元素通常还带别的类或内联样式，
     * 一旦 class 变成 "a-job-apply-workflow xxx" 就永远匹配不到，上限检测直接失效
     * （表现为：已经投满还在继续点，最后全是无效请求）。
     * 改用 class 包含匹配，并兼容 div 以外的标签。
     */
    /**
     * 检测"今日投递已达上限"提示。
     * <p><b>2026-11-26 最终口径：命中即主动退出投递任务。</b>
     * 上一版曾改成"长休整后继续尝试"，但日配额当天不会恢复，干等没有意义、
     * 界面上还像卡住。现在命中就置 {@code isLimit=true} 并返回 true，
     * 调用方据此结束整轮投递（这是允许任务自行结束的唯一场景）。</p>
     */
    private boolean checkIsLimit() {
        try {
            PlaywrightUtil.sleep(1);
            Locator boxes = page.locator("[class*='a-job-apply-workflow']");
            int n = boxes.count();
            for (int i = 0; i < n; i++) {
                if (shouldStop()) {
                    return false;
                }
                String text = "";
                try {
                    text = boxes.nth(i).textContent();
                } catch (Exception ignored) {
                }
                if (text != null && isDailyLimitHint(text)) {
                    log.info("今日投递已达上限，主动退出投递任务");
                    sendProgress("智联提示今日投递已达上限，任务结束（等配额恢复后再启动）", null, null);
                    isLimit = true;
                    return true;
                }
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 判断某段文案是不是"今日投递已达上限"提示。
     * <p>容器已经限定在 {@code a-job-apply-workflow}（投递流程框），误判面本来就窄，
     * 这里再加两道保险：文案要短（提示都是短句，长段落是正文）、
     * 要么带当日语义、要么带投递/沟通语义。宁可漏判，让任务继续跑。</p>
     */
    private boolean isDailyLimitHint(String text) {
        if (text == null) {
            return false;
        }
        String s = text.trim();
        if (s.isEmpty() || s.length() > 100) {
            return false;
        }
        boolean quotaWord = s.contains("上限") || s.contains("已满") || s.contains("用完");
        if (!quotaWord) {
            return false;
        }
        return s.contains("今日") || s.contains("今天") || s.contains("明天")
                || s.contains("投递") || s.contains("沟通") || s.contains("打招呼");
    }

    /**
     * 解析配置里的城市码，支持多选（逗号分隔）。
     * <p>"0" / 空 = 不限：只跑一轮全国，不做城市循环——否则会拿 "0" 和真实城市各跑一遍。</p>
     */
    private java.util.List<String> resolveCityCodes() {
        java.util.List<String> codes = new java.util.ArrayList<>();
        String raw = config.getCityCode();
        if (raw != null) {
            for (String part : raw.split(",")) {
                String v = part.trim();
                if (!v.isEmpty() && !codes.contains(v)) {
                    codes.add(v);
                }
            }
        }
        if (codes.isEmpty() || codes.contains("0")) {
            return java.util.List.of("0");
        }
        return codes;
    }

    /**
     * 构建新版搜索页地址：https://www.zhaopin.com/jobs/?jl=城市码&pageMode=search&kw=关键词
     * <p>薪资前置检索（2026-12-14）：智联新版搜索页不认 {@code salary=12000,20000}，
     * 真正的参数是 {@code sl=min,max}（单位元/月），见 {@link #appendSalaryFilter}。
     * 站点筛选只负责收窄结果集，是否投递仍由本地判定的期望薪资最终判定。</p>
     */
    private String buildSearchUrl(String keyword, String cityCode, String experience,
                                  String degree, String salary) {
        StringBuilder url = new StringBuilder("https://www.zhaopin.com/jobs/?jl=");
        url.append(cityCode);
        url.append("&pageMode=search&kw=");
        try {
            url.append(java.net.URLEncoder.encode(keyword, java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception e) {
            url.append(keyword);
        }
        // 薪资前置检索：当前组合的单个薪资档位，只负责收窄站点结果集，
        // 最终投不投由本地判定的期望薪资决定
        appendSalaryFilter(url, salary);
        // 2026-12-09：组合展开后每个维度只有一个值，把这一档一并下发给站点，
        // 让站点侧也按这一档检索（单值不会被丢弃）。本地判定仍然兜底，保证语义正确。
        appendFilter(url, "el", DEGREE_CODES, degree);
        appendFilter(url, "we", EXPERIENCE_CODES, experience);
        return url.toString();
    }

    /**
     * 薪资前置检索（2026-12-14）。
     * <p>智联新版搜索页的薪资参数是 {@code sl=min,max}，取值与页面「薪资」下拉的档位代码一致，
     * 单位<b>元/月</b>；传 {@code salary=12000,20000} 会被站点忽略（实测仍返回 5-7k 的岗位）。</p>
     * <p>平台档位代码示例：{@code 0000,4000}（4K以下）、{@code 8001,10000}（8K-10K）、
     * {@code 15001,25000}（15K-25K）。配置里也兼容 {@code 12000,20000} 这类自定义区间；
     * 空、「不限」、「0」或无法解析时不带该参数，交给本地判定。
     * <b>只负责搜索收窄，不决定投递</b>。</p>
     */
    private void appendSalaryFilter(StringBuilder url, String raw) {
        if (raw == null) {
            return;
        }
        String v = raw.trim().replace("，", ",").replace(" ", "");
        if (v.isEmpty() || "不限".equals(v) || "0".equals(v)) {
            return;
        }
        String[] parts = v.split("[,~\\-]");
        if (parts.length < 2) {
            return;
        }
        String loStr = parts[0].replaceAll("[^0-9]", "");
        String hiStr = parts[1].replaceAll("[^0-9]", "");
        if (loStr.isEmpty() || hiStr.isEmpty()) {
            return;
        }
        try {
            long lo = Long.parseLong(loStr);
            long hi = Long.parseLong(hiStr);
            // 「不限」档位代码（0000,9999999）等价于不筛，不必多带一个参数
            if (hi <= 0 || (lo == 0 && hi >= 9_999_999)) {
                return;
            }
            if (lo > hi) {
                long tmp = lo;
                lo = hi;
                hi = tmp;
                loStr = String.valueOf(lo);
                hiStr = String.valueOf(hi);
            }
            // 保留平台档位的原始写法（如 0000,4000），站点会自行归一化
            url.append("&sl=").append(loStr).append(",").append(hiStr);
        } catch (NumberFormatException e) {
            log.warn("智联薪资范围【{}】无法解析，本次不带薪资筛选（本地仍会判）", raw);
        }
    }

    /**
     * 把某个筛选项拼到 URL 上。"不限"/空/未识别的值一律忽略。
     */
    private void appendFilter(StringBuilder url, String param, java.util.Map<String, String> codes, String value) {
        if (value == null || value.trim().isEmpty()) {
            return;
        }
        // 支持多选：配置里存 "本科,硕士"，智联的 URL 也是逗号分隔（实测 el=4,3 生效）
        java.util.List<String> picked = new java.util.ArrayList<>();
        for (String part : value.split(",")) {
            String v = part.trim();
            // 「不限」是前端显式选项，表示不加这个筛选条件，静默忽略（不当成未知值告警）
            if (v.isEmpty() || "不限".equals(v)) {
                continue;
            }
            String code = codes.get(v);
            if (code == null) {
                log.warn("智联筛选项【{}】不在已知取值里，忽略该条件", v);
                continue;
            }
            picked.add(code);
        }
        if (picked.isEmpty()) {
            return;
        }
        url.append("&").append(param).append("=").append(String.join(",", picked));
    }

    /**
     * 读取当前详情面板里"职位发布者"的活跃信号。
     *
     * 实测样本（2026-11，多个岗位）：
     *   职位发布者 李红艳 在线 今日回复50+次 HR · xxx
     *   职位发布者 唐奕竹 在线 今日活跃 人事经理 · xxx
     * 对应 DOM：
     *   .job-detail-publisher__online        → "在线"
     *   .job-detail-publisher__activity-tag  → "今日活跃" / "今日回复50+次"
     * 注意不要读整个面板，否则会混入"今日发布"（发布时间，不是活跃度）。
     *
     * <p>2026-12-04 重写：原实现逐个枚举 class（__online / __activity-tag），
     * 站点换个文案或换个节点就整个读不到 ——「13分钟前在线」「周一活跃」就是这样漏的。
     * 现在改为读整个发布者块（BEM 命名下所有子元素都带 job-detail-publisher__ 前缀），
     * 拿到一块文本后交给 {@link #matchOneActivity} 按"在线/活跃"关键词判断，
     * 不再依赖具体文案。只有在发布者块读不到时才退回原来的精确节点。</p>
     *
     * @return 拼接后的活跃信号文本；读不到返回空串（调用方会放行，避免误杀）
     */
    private String readPublisherActivity() {
        StringBuilder sb = new StringBuilder();
        // 首选：整个发布者块，一次拿到所有在线/活跃文案，站点怎么改文案都不漏
        try {
            Locator block = page.locator(".job-detail-publisher").first();
            if (block.count() > 0) {
                String t = safeText(block);
                if (!t.isEmpty()) {
                    sb.append(t);
                }
            }
        } catch (Exception ignored) {
        }
        // 兜底：发布者块没读到时，退回原来的精确节点逐个读
        if (sb.length() == 0) {
            String[] fallbackSelectors = {
                    ".job-detail-publisher__online",
                    ".job-detail-publisher__activity-tag"
            };
            for (String selector : fallbackSelectors) {
                try {
                    Locator nodes = page.locator(selector);
                    int n = nodes.count();
                    for (int i = 0; i < n; i++) {
                        String t = safeText(nodes.nth(i));
                        if (!t.isEmpty() && !sb.toString().contains(t)) {
                            if (sb.length() > 0) sb.append(' ');
                            sb.append(t);
                        }
                    }
                } catch (Exception ignored) {
                }
            }
        }
        return sb.toString();
    }

    /**
     * JD 正文候选选择器（2026-12-17 按智联当前页面 DOM 实测校准，按优先级排列）。
     *
     * <p>实测（工作台左右分栏布局）：
     * <ul>
     *   <li>.job-description__content — 纯 JD 正文（不含"职位描述"标题和技能标签），首选；</li>
     *   <li>.job-description — 正文 + 技能标签；</li>
     *   <li>.job-detail-card__body — 职位描述卡片正文；</li>
     *   <li>.job-detail-modules__body — 右侧详情模块正文（含"职位描述"小标题）。</li>
     * </ul>
     *
     * <p>旧选择器 .job-detail-summary__content / .job-detail-content / .job-describe 在当前页面
     * 已全部不存在；而原来兜底的 .jobs-split-page 是整个页面外层容器，里面混着顶部导航、
     * 筛选栏和左侧岗位列表 —— 搜"大模型/Agent/RAG"类关键词时，左侧任意一个卡片的标题
     * 都含 AI 信号词，读它等于永远判定「JD 有 AI 信号」。因此 2026-12-17 起彻底移除宽容器
     * 兜底，只认详情区内的正文节点。</p>
     */
    static final List<String> JD_CONTENT_SELECTORS = List.of(
            ".job-description__content",
            ".job-description",
            ".job-detail-card__body",
            ".job-detail-modules__body"
    );

    /**
     * 泛技术岗 JD 二次确认的判定结果（2026-12-17：空正文不再默认放行）。
     *
     * @param jdText 详情区读到的 JD 正文
     * @return null 表示通过（JD 含明确 AI 信号）；否则返回跳过原因
     */
    static String jdConfirmSkipReason(String jdText) {
        if (jdText == null || jdText.trim().isEmpty()) {
            return "JD正文读取失败";
        }
        if (!JobRelevance.jdHasAiSignal(jdText)) {
            return "JD无AI信号";
        }
        return null;
    }

    /**
     * 读取详情面板里的职位描述正文（泛技术岗 JD 二次确认用）。
     *
     * <p>按 {@link #JD_CONTENT_SELECTORS} 顺序取第一个非空文本；首选节点最多等 3 秒，
     * 给详情面板异步渲染留时间。读不到返回空串，由 {@link #jdConfirmSkipReason} 判为
     * 跳过（宁可漏投，不能因为选择器失效把不对口岗位全放进来）。</p>
     */
    private String readJobDescription() {
        return readJobDescriptionFrom(page);
    }

    static String readJobDescriptionFrom(Page page) {
        if (page == null) {
            return "";
        }
        try {
            page.waitForSelector(JD_CONTENT_SELECTORS.get(0),
                    new Page.WaitForSelectorOptions().setTimeout(3000));
        } catch (Exception ignored) {
            // 3 秒内没等到首选节点，仍按候选顺序各试一次（可能命中兼容布局）
        }
        for (String selector : JD_CONTENT_SELECTORS) {
            try {
                String text = safeText(page.locator(selector).first());
                if (!text.isEmpty()) {
                    return text;
                }
            } catch (Exception ignored) {
            }
        }
        return "";
    }

    /** 元素文本，失败返回空串 */
    private static String safeText(Locator locator) {
        try {
            if (locator.count() == 0) {
                return "";
            }
            String t = locator.innerText();
            return t == null ? "" : t.replaceAll("\\s+", " ").trim();
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * 发布者活跃度筛选：新版页面没有 URL 参数，只能在打开详情面板后读文案判断。
     * 读不到文案时一律放行，避免误杀。
     */
    private boolean matchesActivityFilter(String activityText) {
        String want = lf().getActivity();
        if (want == null || want.trim().isEmpty() || activityText == null || activityText.isEmpty()) {
            return true;
        }
        // 活跃度没有"岗位标注不限"这种文案，勾「不限」等价于不限制（与经验/学历语义不同）
        if (want.contains("不限")) {
            return true;
        }
        // 多选：命中任意一个即可
        for (String part : want.split(",")) {
            String t = part.trim();
            if (!t.isEmpty() && matchOneActivity(t, activityText)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 单个活跃度条件是否命中。
     *
     * activityText 来自 readPublisherActivity()，只包含发布者的真实活跃信号，
     * 例如："在线 今日活跃"、"在线 今日回复50+次"、"在线 6分钟前回复 今日回复50+次"。
     *
     * <p>2026-12-04 重写：不再枚举具体文案（"今日活跃"/"13分钟前在线"/"周一活跃"…
     * 永远补不全），改为把文案解析成新鲜度等级，按档位比较。
     * 见 {@link ActivityFreshness}。</p>
     */
    private boolean matchOneActivity(String want, String activityText) {
        if (want.contains("在线")) {
            return ActivityFreshness.within(activityText, ActivityFreshness.ONLINE);
        }
        if (want.contains("今日")) {
            return ActivityFreshness.within(activityText, ActivityFreshness.TODAY);
        }
        if (want.contains("3日") || want.contains("三日")) {
            return ActivityFreshness.within(activityText, ActivityFreshness.THREE_DAYS);
        }
        if (want.contains("周")) {
            return ActivityFreshness.within(activityText, ActivityFreshness.WEEK);
        }
        // 未识别的档位：放行，避免误杀
        return true;
    }

    /**
     * 关闭投递后弹出的浮层（"已向对方发送简历和打招呼语"）。
     * 不关掉的话，遮罩 .deliver-greeting-modal__mask 会拦截后续所有点击。
     *
     * 实测真实结构（2026-11 真机抓取）：
     * <div class="deliver-greeting-modal" style="display:none">
     *   <div class="deliver-greeting-modal__mask"></div>
     *   <div class="deliver-greeting-modal__wrapper">
     *     <div class="deliver-greeting-modal__box">
     *       <button class="deliver-greeting-modal__close"><img class="...__close-icon"></button>
     *       ...
     *       <button class="...__btn ...__btn--secondary">留在此页</button>
     *       <button class="...__btn ...__btn--primary">继续沟通</button>
     *
     * 两个关键点：
     * 1. DOM 里弹窗**常驻**，只靠 style="display:none" 隐藏。所以不能拿 mask 的 count()>0
     *    当作"弹窗出现"，必须判可见性，否则每投一个岗位都会白等一轮点击超时。
     * 2. 关闭按钮的真实类名是 .deliver-greeting-modal__close（命中 [class*='close']，
     *    原选择器可用）；但文案里没有"取消/关闭/知道了"，那三个 button:has-text 选择器
     *    永远不会命中，属于无效兜底，"留在此页"才是真正该点的。
     *
     * <p><b>2026-11-24 真机日志定位到的真实根因（不是"没点关闭按钮"）：</b>
     * 日志里同时出现三组数字 ——「检测到投递浮层」48 次、「投递浮层关闭失败」0 次，
     * 却有 30 次 {@code __mask ... intercepts pointer events}。
     * 判定说"关掉了"，遮罩却还在拦点击，只能是判可见那一步判错了。
     *
     * <p>原因是站点**每次投递都新建一个 Vue 弹窗实例**，页面上会累积多个
     * {@code .deliver-greeting-modal}。旧代码用 {@code .first()} 取 DOM 里第一个，
     * 而第一个往往是已经隐藏的旧实例 → {@code isDeliveryModalVisible()} 永远 false
     * → 早退不点任何按钮 → 新实例的遮罩留在页面上
     * → 下一张卡片 click 被拦截 → 白等 15 秒超时 → 该岗位判"投递失败"。
     * （日志里那批 {@code Timeout 15000ms exceeded / subtree intercepts pointer events} 即此）
     *
     * <p>所以这里改成三步：
     * <ol>
     *   <li>用 JS 遍历**所有**实例判是否有可见的（不再用 .first()）；</li>
     *   <li>有可见的就点「留在此页」正常关掉，让站点端状态干净；</li>
     *   <li>不管关没关成功，最后都用 JS 把**所有**实例强制
     *       {@code display:none + pointer-events:none} —— 自动化场景的硬兜底：
     *       即使站点又弹一次，也绝不会再拦截下一次点击。</li>
     * </ol>
     *
     * @param waitSecondsForAppear 最多等几秒让浮层出现（投递刚结束时传 >0，
     *                             因为站点弹窗有 1~3 秒延迟；投递前清残留时传 0）
     */
    private void dismissDeliveryModal(int waitSecondsForAppear) {
        // 页面已关闭时不要往下走：evaluate / click 都会抛 TargetClosedError，
        // 收尾的 finally 里调用它等于又制造一次异常（而且每次要多等好几秒）。
        if (page == null || page.isClosed()) {
            return;
        }
        try {
            // 先给站点一点时间把浮层弹出来（投递刚完成时它常晚 1~3 秒才渲染），
            // 否则我们在"还没弹"的瞬间检查，判无浮层直接走人，浮层随后才盖上来。
            if (waitSecondsForAppear > 0) {
                for (int i = 0; i < waitSecondsForAppear; i++) {
                    if (isDeliveryModalVisible()) {
                        break;
                    }
                    PlaywrightUtil.sleep(1);
                }
            }

            if (!isDeliveryModalVisible()) {
                // 确实没有可见浮层：仍然做一次压制（清掉可能存在的透明残留），然后返回
                suppressDeliveryModal();
                return;
            }

            String modalText = "";
            try {
                modalText = page.locator("div.deliver-greeting-modal").last().innerText().replaceAll("\\s+", " ");
            } catch (Exception ignored) {
            }
            log.info("检测到投递浮层：{}", modalText.length() > 80 ? modalText.substring(0, 80) : modalText);

            // 正常关闭：「留在此页」= 留在搜索结果页继续投下一个，正是我们要的行为。
            // 用 :visible 限定 + 遍历所有实例，避免点到已隐藏的旧实例。
            String[] closeSelectors = {
                "button.deliver-greeting-modal__close:visible",
                ".deliver-greeting-modal__close:visible",
                ".deliver-greeting-modal__btn--secondary:visible",   // "留在此页"
                "button:has-text('留在此页'):visible"
            };
            for (String sel : closeSelectors) {
                if (!isDeliveryModalVisible()) {
                    break;
                }
                try {
                    Locator b = page.locator(sel).last();
                    if (b.count() > 0 && b.isVisible()) {
                        b.click(new Locator.ClickOptions().setTimeout(3000));
                        PlaywrightUtil.sleep(1);
                    }
                } catch (Exception ignored) {
                }
            }

            // ESC 兜底（有些实例的关闭按钮被遮挡时，ESC 仍能触发组件自身的 close）
            if (isDeliveryModalVisible()) {
                try {
                    page.keyboard().press("Escape");
                    PlaywrightUtil.sleep(1);
                } catch (Exception ignored) {
                }
            }

            // 硬兜底：JS 强制隐藏所有实例。到这一步无论前两步行不行，遮罩都不会再拦点击。
            suppressDeliveryModal();

            if (isDeliveryModalVisible()) {
                log.warn("投递浮层视图仍未消失，已强制屏蔽其指针事件（不会影响后续投递）");
            }
        } catch (Exception e) {
            log.debug("关闭投递浮层失败: {}", e.getMessage());
            // 兜底也不能漏：即使上面抛异常，也要保证遮罩不拦点击
            suppressDeliveryModal();
        }
    }

    /**
     * 投递浮层是否真的显示着（遍历**所有**实例，不只看第一个）。
     *
     * <p>弹窗 DOM 常驻且站点会累积多个实例，用 {@code .first()} / 单实例判断会漏判
     * （见 {@link #dismissDeliveryModal(int)} 的根因说明）。这里用 JS 逐个检查
     * computedStyle 和实际占位，只要有一个真的显示着就返回 true。
     */
    private boolean isDeliveryModalVisible() {
        if (page == null || page.isClosed()) {
            return false;
        }
        try {
            Object r = page.evaluate(
                    "() => {\n" +
                    "  const nodes = document.querySelectorAll('.deliver-greeting-modal, .deliver-greeting-modal__mask');\n" +
                    "  for (const el of nodes) {\n" +
                    "    const s = window.getComputedStyle(el);\n" +
                    "    if (s.display === 'none' || s.visibility === 'hidden' || s.opacity === '0') continue;\n" +
                    "    const rect = el.getBoundingClientRect();\n" +
                    "    if (rect.width > 0 && rect.height > 0) return true;\n" +
                    "  }\n" +
                    "  return false;\n" +
                    "}");
            return Boolean.TRUE.equals(r);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 强制屏蔽所有投递浮层实例（硬兜底）。
     *
     * <p>为什么不靠"点按钮关"就够：站点每次投递新建一个实例，关掉当前这个，
     * 下一次投递又弹一个新的；而且实例的显示有 1~3 秒延迟，我们的检查可能跑在
     * 它渲染之前。直接把所有实例（含遮罩）的 {@code display} 与
     * {@code pointer-events} 压成 none，是唯一能保证"绝不拦截下一次点击"的做法。
     * 用 {@code important} 覆盖站点自己的内联样式优先级。
     */
    private void suppressDeliveryModal() {
        if (page == null || page.isClosed()) {
            return;
        }
        try {
            page.evaluate(
                    "() => {\n" +
                    "  const nodes = document.querySelectorAll('.deliver-greeting-modal, .deliver-greeting-modal__mask');\n" +
                    "  for (const el of nodes) {\n" +
                    "    el.style.setProperty('display', 'none', 'important');\n" +
                    "    el.style.setProperty('pointer-events', 'none', 'important');\n" +
                    "  }\n" +
                    "}");
        } catch (Exception e) {
            log.debug("压制投递浮层失败: {}", e.getMessage());
        }
    }

    /**
     * 黑名单命中判断：岗位名或公司名包含任一关键词即命中（忽略大小写）
     */
    private boolean hitBlacklist(String jobTitle, String companyName) {
        // 2026-12-09 修：按类型分开匹配 —— 公司类只比公司名，岗位类只比岗位名。
        // 之前合并成一个列表同时比两边，岗位泛词（产品/运营/专员…）会把「AI产品经理」这类也拦掉。
        String t = jobTitle == null ? "" : jobTitle.toLowerCase();
        String c = companyName == null ? "" : companyName.toLowerCase();
        for (String kw : blackByType(BlacklistService.TYPE_COMPANY)) {
            if (!kw.isEmpty() && !c.isEmpty() && c.contains(kw.toLowerCase())) {
                return true;
            }
        }
        for (String kw : blackByType(BlacklistService.TYPE_JOB)) {
            if (!kw.isEmpty() && !t.isEmpty() && t.contains(kw.toLowerCase())) {
                return true;
            }
        }
        return false;
    }

    /** 按类型取黑名单（带缓存，每轮 execute 开头清空） */
    private java.util.List<String> blackByType(String type) {
        return blackTypeCache.computeIfAbsent(type, k -> {
            java.util.LinkedHashSet<String> merged = new java.util.LinkedHashSet<>();
            try {
                if (blacklistService != null) {
                    merged.addAll(blacklistService.getValues(BlacklistService.PLATFORM_ZHILIAN, k));
                }
            } catch (Exception e) {
                log.warn("[智联] 读取黑名单({})失败：{}", k, e.getMessage());
            }
            // 旧 config.blacklist 当公司类处理
            if (BlacklistService.TYPE_COMPANY.equals(k) && config != null && config.getBlacklist() != null) {
                for (String kw : config.getBlacklist()) {
                    if (kw != null && !kw.trim().isEmpty()) {
                        merged.add(kw.trim());
                    }
                }
            }
            return new java.util.ArrayList<>(merged);
        });
    }


    /** 本轮生效的黑名单关键词缓存（智联是 prototype 作用域，每轮重新取 Bean 自动刷新） */
    /** 按类型缓存的黑名单（company / job），每轮 execute 开头清空 */
    private final java.util.Map<String, java.util.List<String>> blackTypeCache =
            new java.util.concurrent.ConcurrentHashMap<>();


    /**
     * 读取统一本地判定配置（三平台共用）。
     * <p>未注入时返回空对象，等价"全部不限"，保证单测/独立运行时不会 NPE。</p>
     */
    /**
     * 本轮配置快照（2026-12-09）。
     * <p>此前每个岗位过滤都调一次 localFilterService.get()，等于逐岗位查库；
     * 配置一轮内不变，缓存到实例字段即可（Worker 是 prototype，每轮新实例天然刷新）。</p>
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
     * 学历匹配：配置为空/不限 → 全放行；岗位未写学历或写"不限" → 放行；
     * 岗位学历不是学历词（比如那个位置被技能标签占了）→ 放行，避免误杀。
     */
    private boolean matchesDegreeFilter(String jobDegree) {
        // 2026-12-09：统一走 LocalFilterMatcher —— 学历按"等级相等"判定，
        // 不再用字符串 contains（"统招本科"与"本科"会归到同一等级）。
        return com.offerpilot.worker.utils.LocalFilterMatcher.matchDegree(
                com.offerpilot.application.service.LocalFilterService.split(lf().getDegree()), jobDegree);
    }

    /**
     * 工作年限匹配（2026-12-04）：配置为空/不限 → 全放行；岗位未写年限或写"不限" → 放行；
     * 岗位年限不是年限文案（那个位置偶尔被技能标签占了，如 Python/人工智能）→ 放行避免误杀；
     * 有值时按区间交集判断，与猎聘 matchYears 口径一致。
     * <p>智联卡片年限取自 skill-tag nth=1，实测格式为带换行的"1-3年"/"3-5年"。</p>
     */
    private boolean matchesExperienceFilter(String jobExperience) {
        // 2026-12-09：统一走 LocalFilterMatcher —— 年限按区间交集判定
        return com.offerpilot.worker.utils.LocalFilterMatcher.matchExperience(
                com.offerpilot.application.service.LocalFilterService.split(lf().getExperience()), jobExperience);
    }


    /**
     * 薪资上限兜底倍数：岗位薪资上限超过"期望上限 × 这个倍数"就跳过。
     * <p><b>2026-11-27 与猎聘、Boss 统一为 2 倍。</b>原来智联用的是最严的
     * "整段落在期望内"口径（{@code job[0] >= cfg[0] && job[1] <= cfg[1]}），
     * 配 10000-25000 时「1.5-3万」「2-3万」这类预算略高、实际完全可谈的岗位全被判掉 ——
     * 实测一轮里 117 条薪资过滤，占智联总过滤量的大头。</p>
     */
    private static final double SALARY_UPPER_RATIO = 2.0;

    /**
     * 薪资是否在可接受范围内。
     *
     * <p>纯交集判定（2026-12-04 按用户要求，与猎聘、Boss 统一）：只要岗位薪资区间和
     * 期望区间有重叠就放行，包括"下限落在期望内、上限更高"（如期望 1-2.5万、
     * 岗位 1.8-3.5万）这类。只有两个区间完全错开才判掉。
     * 解析不出来（如"面议"）时放行，避免误杀。</p>
     */
    private boolean matchesSalaryFilter(String salaryText) {
        // 2026-12-09：统一走 LocalFilterMatcher —— 统一在 k/月 口径下做区间交集，
        // 智联卡片里的"1.5-3万"由匹配器自己换算成 15-30k，不再各写一套单位转换。
        return com.offerpilot.worker.utils.LocalFilterMatcher.matchSalary(
                lf().getSalaryMin(), lf().getSalaryMax(), salaryText);
    }



    /**
     * 采集岗位入库（同一 jobId 只入库一次）
     */
    private void collectJob(String jobId, String jobTitle, String jobLink, String salary,
                            String location, String experience, String degree, String companyName) {
        try {
            String jid = jobId == null ? "" : jobId.trim();
            String jtitle = jobTitle == null ? "" : jobTitle.trim();
            if (jid.isEmpty() || jtitle.isEmpty()) {
                log.debug("岗位缺少jobId或标题，跳过采集：title={}，company={}", jtitle, companyName);
                return;
            }
            if (zhilianService.existsByJobId(jid)) {
                log.info("jobId已存在，跳过采集：jobId={}，title={}", jid, jtitle);
                return;
            }
            ZhilianJobDataEntity entity = new ZhilianJobDataEntity();
            entity.setJobId(jid);
            entity.setJobTitle(jtitle);
            entity.setJobLink(jobLink);
            entity.setSalary(salary);
            entity.setLocation(location);
            entity.setExperience(experience);
            entity.setDegree(degree);
            entity.setCompanyName(companyName);
            entity.setDeliveryStatus("未投递");
            zhilianService.insertJob(entity);
            log.info("已保存岗位数据：jobId={}，title={}，company={}", jid, jtitle, companyName);
        } catch (Exception ex) {
            log.warn("保存岗位数据失败: {}", ex.getMessage());
        }
    }

    /**
     * 卡片层判断「这个岗位库里已投递过」。
     *
     * <p>键必须与 {@code ZhilianService#listDeliveredTitleCompanyKeys()} 生成的完全一致：
     * 标题 + {@code \u0001} + 公司，且两边都去掉所有空白字符。
     * 为什么要洗空白 —— 库里的 {@code company_name} 存的是
     * {@code "\n        成都贝瑞光电科技股份有限公司\n      "}，
     * 不洗的话拿卡片文本永远匹配不上（这也是当年日志被换行截断的同一个根因）。</p>
     *
     * <p>拿不到标题或公司时返回 false（宁可多扫一遍，也不要把没投过的岗位误判成已投）。</p>
     */
    private boolean isAlreadyDelivered(String jobTitle, String companyName) {
        if (deliveredKeys == null || deliveredKeys.isEmpty()) return false;
        String t = jobTitle == null ? "" : jobTitle.replaceAll("\\s+", "");
        String c = companyName == null ? "" : companyName.replaceAll("\\s+", "");
        if (t.isEmpty() || c.isEmpty()) return false;
        return deliveredKeys.contains(t + "\u0001" + c);
    }

    /**
     * 标记投递成功并计入本次结果
     */
    private void markDelivered(String jobId, String jobTitle, String companyName,
                               String salary, String experience, String degree) {
        try {
            if (jobId != null && !jobId.trim().isEmpty()) {
                zhilianService.markDeliveredByJobId(jobId.trim());
                log.info("已标记投递：jobId={}，title={}，company={}", jobId, jobTitle, companyName);
            } else if (jobTitle != null && !jobTitle.trim().isEmpty()
                    && companyName != null && !companyName.trim().isEmpty()) {
                zhilianService.markDeliveredByTitleAndCompany(jobTitle.trim(), companyName.trim());
                log.info("已标记投递：title={}，company={}", jobTitle, companyName);
            }
            // 同步进内存去重集合：同一次运行里如果这个岗位又出现在别的城市/关键词结果里，
            // 不该再重复扫一遍（也是唯一能覆盖"刚投完马上又刷出来"的关键点）
            if (deliveredKeys != null && jobTitle != null && companyName != null) {
                String t = jobTitle.replaceAll("\\s+", "");
                String c = companyName.replaceAll("\\s+", "");
                if (!t.isEmpty() && !c.isEmpty()) deliveredKeys.add(t + "\u0001" + c);
            }
            Job job = new Job();
            job.setJobName(jobTitle);
            job.setSalary(salary);
            job.setCompanyName(companyName);
            job.setJobInfo((experience == null ? "" : experience) + "·" + (degree == null ? "" : degree));
            resultList.add(job);
            // 日上限检查放在"真正投出去一个"之后：这里才是唯一成功出口，
            // 被过滤的岗位根本不经过这一行，所以额度只对口投放计数。
            checkDailyQuota();
        } catch (Exception ex) {
            log.warn("更新投递状态失败: {}", ex.getMessage());
        }
    }

    /**
     * 日投递量闸（2026-11-29 新增）。命中就置 {@link #isLimit}，让整个投递任务收尾。
     *
     * <p><b>判定方式（两段式，避免超投）：</b>
     * <ol>
     *   <li>每次投出去一个，本地 {@link #cachedTodayCount} 就 +1，逐次与
     *       {@link #DAILY_DELIVERY_QUOTA} 比较 —— 保证一个都不会超；</li>
     *   <li>每隔 {@link #DAILY_QUOTA_CHECK_INTERVAL} 个，从库里重新校准一次
     *       （{@code ZhilianService#countDeliveredToday()}），
     *       覆盖"多进程同时跑 / 手动改过库"这类本地计数看不到的情况。</li>
     * </ol>
     * 只查库不本地累加会超投 4~5 个；只本地累加又抓不住外部改动，所以两者都要。</p>
     *
     * <p>口径与用户要求一致：只数"方向对口且真投出去"的 ——
     * 被过滤的岗位根本不走 {@code markDelivered}，不占额度。跨进程有效，重启不清零。</p>
     */
    private void checkDailyQuota() {
        if (isLimit) return;
        if (cachedTodayCount < 0) {
            // 轮次开始后的第一次投递：先把库里的真实基数读出来（跨进程、跨重启都准）
            cachedTodayCount = zhilianService.countDeliveredToday();
        }
        cachedTodayCount++;
        // 每 N 个从库里校准一次，防止本地计数与库脱节
        if (++quotaCheckCounter >= DAILY_QUOTA_CHECK_INTERVAL) {
            quotaCheckCounter = 0;
            long fromDb = zhilianService.countDeliveredToday();
            if (fromDb > cachedTodayCount) {
                log.info("智联今日投递数按库校准：本地 {} → 库 {}", cachedTodayCount, fromDb);
                cachedTodayCount = fromDb;
            }
        }
        if (cachedTodayCount >= DAILY_DELIVERY_QUOTA) {
            log.warn("智联当前账号今日累计已投递 {} 个，达到日上限 {}，主动收尾（不依赖站点弹窗）",
                    cachedTodayCount, DAILY_DELIVERY_QUOTA);
            localQuotaHit = true;
            isLimit = true;
        }
    }

    private String extractJobIdFromLink(String link) {
        if (link == null) return null;
        try {
            int i = link.indexOf("jobdetail/");
            int j = link.lastIndexOf(".htm");
            if (i >= 0 && j > i) {
                return link.substring(i + "jobdetail/".length(), j);
            }
        } catch (Exception e) { log.debug("忽略异常（已降级）: {}", e.getMessage()); }
        return null;
    }

    /**
     * 取异常信息的首行，用于日志（Playwright 的异常带几十行 Call log，全打出来会把日志刷爆）
     */
    private String firstLine(String msg) {
        if (msg == null) {
            return "";
        }
        int idx = msg.indexOf('\n');
        return idx < 0 ? msg : msg.substring(0, idx).trim();
    }

    /**
     * 安全获取文本内容
     */
    private String safeGetText(Locator parent, String selector) {
        try {
            Locator element = parent.locator(selector);
            if (element.count() > 0) {
                return element.textContent();
            }
        } catch (Exception e) {
            log.debug("获取文本失败: {}", e.getMessage());
        }
        return "";
    }

    /**
     * 格式化时长
     */
    private String formatDuration(long millis) {
        long seconds = millis / 1000;
        long minutes = seconds / 60;
        long hours = minutes / 60;

        if (hours > 0) {
            return String.format("%d小时%d分钟", hours, minutes % 60);
        } else if (minutes > 0) {
            return String.format("%d分钟%d秒", minutes, seconds % 60);
        } else {
            return String.format("%d秒", seconds);
        }
    }

    /**
     * 将当前页面内容保存到项目内 page.html，覆盖原文件
     */
    private void saveCurrentPageHtml() {
        try {
            String html = page.content();
            java.nio.file.Path path = java.nio.file.Paths.get("src/main/java/com/offerpilot/worker/zhilian/page.html");
            java.nio.file.Files.createDirectories(path.getParent());
            java.nio.file.Files.write(path, html.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new RuntimeException("写入 page.html 失败", e);
        }
    }

    /**
     * 发送进度消息
     */
    private void sendProgress(String message, Integer current, Integer total) {
        if (progressCallback != null) {
            progressCallback.accept(message, current, total);
        }
    }

    /**
     * 当前搜索城市是否要启用 {@code areaFilter} 地域白名单。
     *
     * <p>用户实际是「北京 + 深圳 + 成都 + 杭州 + 容城县」这类多选。若只看
     * {@code areaFilter} 非空就过滤，容城的白名单会把北京等城市的结果全部判掉
     * （那些岗位的地域里当然没有"容城县"），表现为"加了个城市，其它城市全不投了"。
     *
     * <p>所以跟当前 {@code cityCode} 绑定：{@code areaFilterScope} 有值 → 只在范围内的
     * 城市启用；为空（老配置/单城市）→ 退化成原来的全局行为。
     */
    private boolean areaFilterActive(String cityCode) {
        if (config.getAreaFilter() == null || config.getAreaFilter().isEmpty()) {
            return false;
        }
        java.util.List<String> scope = config.getAreaFilterScope();
        if (scope == null || scope.isEmpty()) {
            return true;
        }
        return cityCode != null && scope.contains(cityCode);
    }

    /**
     * 检查是否应该停止
     */
    private boolean shouldStop() {
        return shouldStopCallback != null && shouldStopCallback.get();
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
     * <p><b>2026-11-26 补：</b>原来智联没有任何页面自愈能力 —— 浏览器一关，
     * 每个关键词都抛 TargetClosedError 被 catch 吞掉，整轮在死页面上空转到结束，
     * 表现为"任务跑一会儿就 0 投递收尾"。现在按猎聘同样的策略重建（最多 2 次）。</p>
     *
     * @return true 表示页面已恢复可用
     */
    private boolean recoverPageIfDead() {
        if (playwrightManager == null) {
            return false;
        }
        for (int attempt = 1; attempt <= 2; attempt++) {
            if (shouldStop()) {
                return false;
            }
            try {
                log.info("智联浏览器已关闭，正在重建（第{}/2次）", attempt);
                playwrightManager.ensureReady("zhilian");
                Page fresh = playwrightManager.getZhilianPage();
                if (fresh != null && !fresh.isClosed()) {
                    this.page = fresh;
                    log.info("智联浏览器重建完成，继续投递");
                    sendProgress("智联浏览器已恢复，继续投递", null, null);
                    return true;
                }
            } catch (Exception e) {
                log.warn("智联浏览器第 {} 次重建失败：{}", attempt, e.getMessage());
            }
            PlaywrightUtil.sleep(attempt == 1 ? 5 : 15);
        }
        return false;
    }

    /** 每个关键词开始前确认页面还活着；死了就重建。
     *  @return true 表示页面可用（原本就好，或重建成功） */
    private boolean ensurePageAlive() {
        if (!isPageDead()) {
            return true;
        }
        return recoverPageIfDead();
    }
}
