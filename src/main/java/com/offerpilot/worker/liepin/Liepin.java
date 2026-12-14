package com.offerpilot.worker.liepin;

import com.offerpilot.worker.utils.AccountBlockGuard;
import com.offerpilot.worker.utils.AccountBlockedException;
import com.offerpilot.worker.utils.JobRelevance;
import com.offerpilot.worker.utils.PlaywrightUtil;
import com.offerpilot.worker.utils.RiskGuard;
import com.offerpilot.worker.manager.PlaywrightManager;
import com.offerpilot.application.service.LiepinService;
import com.offerpilot.application.service.BlacklistService;
import com.offerpilot.worker.service.RejectPhrases;
import com.offerpilot.application.entity.LiepinEntity;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.options.WaitForSelectorState;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Autowired;

// 移除保存页面源码相关的导入
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.function.Supplier;

import static com.offerpilot.worker.liepin.Locators.*;


/**
 * @author OfferPilot
 * OfferPilot 职航 - 求职自动化控制台
 */
@Slf4j
@Component
@Scope("prototype")
public class Liepin {
    static {
        // 在类加载时就设置日志文件名，确保Logger初始化时能获取到正确的属性
        System.setProperty("log.name", "liepin");
    }

    /**
     * 每个"关键词 + 城市"组合最多翻到第几页。
     * <p><b>2026-11-27 从"翻到底"改为只取第 1 页。</b>原来会一直翻到分页条最后一页
     * （实测 16-20 页），但招聘站的相关性排序只有第 1 页是真正"对口"的，
     * 第 2 页往后就开始混入"沾边不对口"的岗位 —— 当天的日志里，第 2 轮翻出的
     * 1252 个岗位被过滤掉 1252 个，点击数为 0，纯属空转。只取第 1 页，
     * 把省下的时间全部用来换关键词（2 个 → 6 个）。</p>
     */
    private static final int MAX_PAGES_PER_KEYWORD = 1;

    /**
     * 薪资上限兜底倍数：岗位薪资上限超过"期望上限 × 这个倍数"就判为预算过高、跳过。
     * <p><b>2026-11-27 从 1.25 放宽到 2。</b>1.25 倍在真实数据上是头号误杀源 ——
     * 配 10-25k 时期望上限 25k 的 1.25 倍 = 31k，于是「FDE工程师 20-40k」
     * 「工业Agent/平台工程师 25-35k」「Agent开发工程师/专家 30-60k」
     * 「多模态模型训练算法工程师 30-50k」这些该投的岗全被挡住。
     * 放宽到 2 倍（50k）覆盖大模型岗的主流薪资带，同时仍能挡住
     * 「60-100k 架构师」这类明显超出预算的岗位。</p>
     */
    private static final double SALARY_UPPER_RATIO = 2.0;

    private int maxPage = MAX_PAGES_PER_KEYWORD;
    private final List<String> resultList = new ArrayList<>();

    /**
     * 本轮一共判定过多少张岗位卡片（含被过滤掉的）。
     * <p>用来给"0 投递"提供准确文案：{@code 投递0个} 和 {@code 扫了656个但都不合适}
     * 是两种完全不同的结果，但以前日志和界面都只显示前者，
     * 用户看到"0 个"会以为任务被中断。</p>
     */
    private int scannedCount = 0;

    /** 本轮判定过的岗位卡片总数（含被过滤的）；供 service 生成"0 投递"时的准确文案 */
    public int getScannedCount() {
        return scannedCount;
    }
    /**
     * 当前这一页的接口岗位数据。
     * <p>读 body 已改成异步线程，主线程不能再对同一个 list 做 clear()——那样会把解析结果
     * 在毫秒级窗口里抹掉，导致"过滤整段被跳过、所有岗位瞎投"。改成解析线程整体替换引用，
     * 现在由导航/翻页时同步抓取，只会被同一个线程整体替换。</p>
     */
    private volatile List<LiepinEntity> lastApiEntities = new ArrayList<>();

    private boolean monitoringRegistered = false;
    @Setter
    private LiepinConfig config;
    @Getter
    private Date startDate;
    @Setter
    private Page page;
    @Autowired
    private LiepinService liepinService;
    /** 黑名单读写（多平台共用一张表） */
    @Autowired
    private BlacklistService blacklistService;

    /** 组合轮转游标（落盘，重启不丢进度） */
    @Autowired
    private com.offerpilot.application.service.TaskCursorService cursorService;
    /** 本地判定配置（三平台共用一套；站点层已不再下发筛选参数） */
    @Autowired
    private com.offerpilot.application.service.LocalFilterService localFilterService;
    /** 心跳打点：让卡死看门狗能区分"页面慢"和"线程卡死" */
    @Autowired
    private PlaywrightManager playwrightManager;
    /** 统一风控：岗位间隔、单次上限、验证页识别、失败退避 */
    private RiskGuard riskGuard = new RiskGuard("liepin", "猎聘");
    /** 风控参数配置：每轮 prepare 时按最新 config 表重建 riskGuard */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.offerpilot.worker.utils.RiskConfig riskConfig;

    /**
     * 账号级封禁（403 / 访问受限）状态。
     *
     * <p><b>为什么补这一套（2026-12-03）：</b>猎聘原来只认「验证页」，
     * 撞上账号级拦截时表现为「列表没渲染出来 → 记一条 warn → 换关键词继续」，
     * 而账号此刻正被站点拒绝，每多发一条请求都是在加深标记。
     * 判定和解封时间解析统一走 {@link AccountBlockGuard}。</p>
     *
     * <p>只在本轮内有效：{@link #execute()} 开头复位，service 在轮结束后读它还原因，
     * 真正的冷却由 {@code StartCooldown.markBanned} 落库（扛进程重启）。</p>
     */
    private volatile boolean accountBlocked = false;

    /**
     * 本次运行是否撞上"今日投递/沟通已达上限"（2026-12-09 新增）。
     * <p>猎聘此前没有这个检测：撞上限后站点弹出"您已突破每日…"提示框，
     * 卡片解析把提示框里的文字当成岗位标题读进来（日志里会出现
     * "岗位【公司·您已突破每】"这种鬼东西），之后每个组合都在空转。
     * 现在检测到就结束本轮，由 service 判定为"达到日上限"收尾。</p>
     */
    @Getter
    private volatile boolean dailyLimitReached = false;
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
            throw new AccountBlockedException("liepin", accountBlockedUrl);
        }
    }

    /**
     * 检测"今日投递/沟通已达上限"（2026-12-09 新增）。
     *
     * <p>猎聘此前没有这个检测。撞上限后站点会弹一个提示框，文案以
     * 「您已突破每日…」开头（实测被卡片解析当成岗位标题，日志里出现
     * "岗位【公司·您已突破每】"）。检测点用这个足够特异的开头，
     * 避免拿一个泛泛的"上限"去全页面搜、误伤正常岗位描述。</p>
     *
     * @return true 表示命中上限，调用方应立即结束本轮
     */
    private boolean detectDailyLimit() {
        if (dailyLimitReached) {
            return true;
        }
        try {
            String body = page.locator("body").innerText();
            if (body == null) {
                return false;
            }
            boolean hit = body.contains("您已突破")
                    || body.contains("沟通次数已达上限")
                    || body.contains("今日沟通已达上限")
                    || body.contains("已达今日沟通上限");
            if (hit) {
                dailyLimitReached = true;
                log.info("[猎聘] 检测到今日投递上限提示，结束本轮剩余组合");
                info("猎聘提示今日投递已达上限，任务结束（等配额恢复后再启动）");
                return true;
            }
        } catch (Exception e) {
            // 读不到正文时按「没到上限」继续投：会撞上限，但比误判成上限提前收工安全。
            // 留 debug 是因为真被限流时这条能对上「为什么没提前停下」。
            log.debug("[猎聘] 检测今日投递上限时读取页面失败（按未命中处理）: {}", e.getMessage());
        }
        return false;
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
        if (!AccountBlockGuard.isBlockedPage("liepin", page)) {
            return false;
        }
        String url = AccountBlockGuard.safeUrl(page);
        accountBlocked = true;
        accountBlockedUrl = url;
        accountBlockedUntil = AccountBlockGuard.parseRestoreTime(page);
        log.error("[猎聘] 在【{}】命中账号级封禁（403），立即停止整轮，不再换关键词重试：{}",
                scene, AccountBlockGuard.shortUrl(url));
        if (accountBlockedUntil > 0) {
            log.warn("[猎聘] 站点页面给出的解封时间：{}（冷却将按此设置，而非固定 8 小时）",
                    java.time.LocalDateTime.ofInstant(
                            java.time.Instant.ofEpochMilli(accountBlockedUntil),
                            java.time.ZoneId.systemDefault()));
        }
        info("猎聘账号被限制访问（403），本次任务立即停止，请勿重启重试");
        return true;
    }

    /** 每处理多少个岗位复核一次验证页 */
    private static final int VERIFY_PROBE_INTERVAL = 5;
    private int verifyProbeCounter = 0;

    /**
     * 本次投递任务内「已判定过」的 jobId 集合 —— 无论结论是投递、过滤还是命中黑名单。
     *
     * <p><b>为什么不是只记"已投递"（2026-12-01 实测修正）：</b>
     * 最初只打算按 {@code delivered=1} 去重，但拿 11-30 的真实日志一算，
     * 当天猎聘判定 <b>12648 次、唯一岗位只有 654 个</b>，重复判定率 95%；
     * 而这 654 个里属于"已投递"的只有 27 个 —— 也就是说，
     * 真正被反复重扫的是**被过滤掉的岗位**（方向不符、薪资超范围等）。
     * 只跳已投递的只能省 4%，等于没做。
     *
     * <p>所以这里记录的是"判定过的全部岗位"：同一个岗位在一轮里被判过之后，
     * 后续任何关键词、任何城市、任何轮次再遇到它，直接跳过。
     *
     * <p><b>正确性边界</b>：判定结论只依赖岗位自身数据（标题/公司/薪资/学历/地域），
     * 一次任务运行期间这些不会变，配置也不会变（页面改了配置也要下次启动才生效），
     * 因此复用判定结论是安全的。任务结束即释放，不会污染下一次运行。
     *
     * <p>由 {@code LiepinJobService} 跨轮持有并注入；单独使用 Liepin 时
     * 在 {@link #prepare()} 里退化为只加载"已投递"集合。
     */
    private java.util.Set<Long> judgedJobIds = null;

    /**
     * 注入跨轮共享的"已判定"集合（由 JobService 持有，一轮跑完不清空）。
     * <p>不注入时 {@link #prepare()} 会自己加载已投递集合兜底。
     */
    public void setJudgedJobIds(java.util.Set<Long> judgedJobIds) {
        this.judgedJobIds = judgedJobIds;
    }

    /** 本次任务因为"已判定过"而跳过的岗位数（用于收尾报告，说明省了多少无效判定） */
    private int alreadyJudgedSkips = 0;

    /**
     * 本轮中途是否因为"用户在验证页过了验证、猎聘把正常页新开到另一个标签"
     * 而把业务页整体换了一张。
     * <p>换页之后，当前这页的卡片数、卡片顺序跟手里的 {@code lastApiEntities} 已经对不上了。
     * 再按原来的下标往下投，会拿错岗位做相关性判定，也会在新页上把刚投过的岗位再打招呼一遍。
     * 所以一换页就结束本页遍历，把剩下的交给外层下一个关键词重走完整流程。</p>
     */
    private boolean pageSwitchedDuringVerify = false;

    public interface ProgressCallback {
        void onProgress(String message, Integer current, Integer total);
    }

    @Setter
    private ProgressCallback progressCallback;
    @Setter
    private Supplier<Boolean> shouldStopCallback;

    /**
     * 猎聘搜索结果接口的响应获取方式（重要）：
     * <p>不要在 {@code page.onResponse} 回调里读 body —— 回调跑在 Playwright 的消息分发线程上，
     * 那里调用 {@code response.text()} 会重入同一条连接并同步等回复，而该线程往往正卡在
     * navigate/click 的等待里，形成"自己等自己"的死锁（线程栈停在 PipeTransport.poll）。</p>
     * <p>也不要把 body 丢到别的线程异步读 —— 那样时序不可控：主线程要么拿到空列表、
     * 要么拿到上一页的数据，结果是相关性过滤被整段跳过（瞎投）或整页被跳过（漏投）。</p>
     * <p>正确做法：用 {@code page.waitForResponse(predicate, options, action)}，
     * 在**执行动作的同一个线程**里等到这条响应，然后同线程读 body —— 无重入、无竞态。</p>
     */

    public void prepare() {
        // 每轮用 config 表最新值重建风控参数，下一轮自动生效
        if (riskConfig != null) {
            riskGuard = new RiskGuard("liepin", "猎聘", riskConfig.snapshot());
        }
        this.startDate = new Date();
        this.resultList.clear();
        // 复位扫描计数：Liepin 是单例 Bean，不清零会累加上一轮的数字
        this.scannedCount = 0;
        // 复位风控计数（单次上限 / 连续失败）
        this.riskGuard.reset();
        // 风控等待（退避/过验证/批次休整）期间也要打心跳，否则会被卡死看门狗误判
        this.riskGuard.setHeartbeat(() -> {
            if (playwrightManager != null) {
                playwrightManager.heartbeat("liepin");
            }
        });
        // 批次休整 / 等待验证期间响应停止指令
        this.riskGuard.setStopChecker(this::shouldStop);
        this.verifyProbeCounter = 0;
        this.pageSwitchedDuringVerify = false;
        this.alreadyJudgedSkips = 0;

        // 已判定集合：优先用 JobService 注入的跨轮共享实例（一轮跑完不清空），
        // 这样第 2..N 轮才能跳过前几轮已经判过的岗位。
        // 没有注入时（单独使用 Liepin 的场景）退化为只加载"已投递"集合——
        // 只取 job_id 单列，一万多行也是毫秒级；加载失败返回空集合，等价于不去重，不影响正确性。
        if (this.judgedJobIds == null) {
            this.judgedJobIds = liepinService == null
                    ? new java.util.HashSet<>()
                    : new java.util.HashSet<>(liepinService.listDeliveredJobIds());
            log.info("已加载 {} 条「已投递」岗位用于去重（本轮不再重复判定）",
                    judgedJobIds.size());
        } else {
            log.info("沿用本次任务已判定的 {} 条岗位记录，本轮跳过这些岗位", judgedJobIds.size());
        }

        // 接口抓取不再依赖 onResponse 监听（详见类内说明），改为在导航/翻页时同步抓取。
    }

    /** 是否猎聘搜索结果接口（排除条件初始化那个接口） */
    private static boolean isSearchApi(String url) {
        return url != null
                && url.contains("com.liepin.searchfront4c.pc-search-job")
                && !url.contains("com.liepin.searchfront4c.pc-search-job-cond-init");
    }

    /** 同线程读响应体并解析；body 拿不到只记 debug，不影响投递 */
    private void parseSearchResponse(Response response) {
        if (response == null) {
            return;
        }
        try {
            String contentType = null;
            try {
                contentType = response.headers().get("content-type");
            } catch (Exception ignored) {
            }
            if (contentType != null && !contentType.contains("application/json")) {
                return;
            }
            String text = response.text();
            if (text != null && !text.isEmpty()) {
                parseAndPersistLiepinData(text);
            }
        } catch (Exception e) {
            log.debug("读取猎聘搜索结果响应体失败: {}", e.getMessage());
        }
    }

    /**
     * 导航到搜索页，并在同一线程等到这一次的搜索结果接口响应。
     * 导航偶发被其他 Playwright 操作干扰（"Object doesn't exist: request@..."），失败时重试一次。
     */
    private Response navigateAndCapture(String url) {
        try {
            return page.waitForResponse(
                    r -> isSearchApi(r.url()) && r.status() == 200,
                    new Page.WaitForResponseOptions().setTimeout(15000),
                    () -> {
                        try {
                            page.navigate(url);
                        } catch (Exception e) {
                            log.warn("猎聘搜索页导航失败（{}），1.5 秒后重试一次", e.getMessage());
                            try {
                                Thread.sleep(1500);
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                            }
                            page.navigate(url);
                        }
                    });
        } catch (Exception e) {
            log.warn("等待猎聘搜索结果接口失败（{}），本页按无数据处理", e.getMessage());
            return null;
        }
    }

    /** 点翻页按钮，并在同一线程等到下一页的搜索结果响应 */
    private Response clickAndCapture(Runnable clickAction) {
        try {
            return page.waitForResponse(
                    r -> isSearchApi(r.url()) && r.status() == 200,
                    new Page.WaitForResponseOptions().setTimeout(15000),
                    clickAction);
        } catch (Exception e) {
            log.warn("翻页后未等到猎聘搜索接口响应（{}）", e.getMessage());
            return null;
        }
    }

    public int execute() {
        if (page == null) {
            throw new IllegalStateException("Liepin.page 未设置");
        }
        if (config == null) {
            throw new IllegalStateException("Liepin.config 未设置");
        }

        // 在开始执行前确保已注册接口监听
        prepare();

        // 封禁状态是「一轮一个生命周期」：上一轮如果撞过 403，这里必须清掉，
        // 否则本轮第一个检查点就会直接抛异常（状态由 service 在轮结束后读走）
        accountBlocked = false;
        accountBlockedUrl = "";
        accountBlockedUntil = 0L;
        // 日上限标记也是"一轮一个生命周期"：上一轮撞过就清掉，否则本轮第一个检查点就会直接退出
        dailyLimitReached = false;

        List<String> keywords = config.getKeywords();
        if (keywords == null || keywords.isEmpty()) {
            log.warn("未配置关键词，执行结束");
            return 0;
        }

        // 地区多选：每个关键词 × 每个城市各跑一轮；没有配置城市时 cityCode 为空，按不限处理
        List<String> cityCodes = config.getCityCode();
        if (cityCodes == null || cityCodes.isEmpty()) {
            cityCodes = java.util.List.of("");
        }

        // 先把「关键词 × 城市」拍平成一个列表再遍历，原因有两个：
        // ① 原来的双层循环是 keyword 在外、city 在内 → 顺序变成
        //    「Agent@北京 → Agent@深圳 → Agent@成都 → Agent@杭州」，同一个关键词连搜 4 个城市。
        //    这是典型的爬虫批量特征：真人换城市会先回首页改地区，不会盯着一个词在四个城市连刷。
        //    拍平后按 city 在外层排，顺序变成「北京连搜 5 个词 → 深圳连搜 5 个词」，
        //    这才像真人找工作：先定城市，再在这个城市里换关键词试。
        // ② 加了单轮上限（MAX_COMBOS_PER_ROUND）之后需要一个稳定的全局下标来做轮转，
        //    双层循环没法表达"上一轮停在第几个组合"。
        // 2026-12-14：搜索维度 = 关键词 × 城市 × 工作年限 × 学历 × 活跃度 × 薪资。
        //
        // 职责拆分（用户定稿）：
        //   * 平台店铺配置（liepin_config）→ 只管【搜索】，决定站点 URL 带哪些筛选参数；
        //   * 本地判定配置（local_filter_config）→ 只管【投不投】，在 multiFilterSkipReason 里判。
        // 所以这里取的是 config（平台配置），不是 localFilterService。
        java.util.List<com.offerpilot.worker.utils.SearchCombos.Combo> combos =
                com.offerpilot.worker.utils.SearchCombos.expand(
                        keywords, cityCodes,
                        com.offerpilot.application.service.LocalFilterService.split(config.getExperience()),
                        com.offerpilot.application.service.LocalFilterService.split(config.getDegree()),
                        com.offerpilot.application.service.LocalFilterService.split(config.getActivity()),
                        com.offerpilot.worker.utils.SearchCombos.splitSalaryValues(config.getSalary()));
        int totalCombos = combos.size();
        if (totalCombos == 0) {
            log.warn("未配置关键词，执行结束");
            return 0;
        }
        log.info("[猎聘] 搜索组合展开：关键词{} × 城市{} × 经验{} × 学历{} × 活跃{} × 薪资{} = {} 个组合（维度取自平台筛选配置）",
                keywords.size(), cityCodes.size(),
                Math.max(1, com.offerpilot.application.service.LocalFilterService.split(config.getExperience()).size()),
                Math.max(1, com.offerpilot.application.service.LocalFilterService.split(config.getDegree()).size()),
                Math.max(1, com.offerpilot.application.service.LocalFilterService.split(config.getActivity()).size()),
                Math.max(1, com.offerpilot.worker.utils.SearchCombos.splitSalaryValues(config.getSalary()).size()),
                totalCombos);

        // 从上次停下的位置开始，绕一圈最多取 MAX_COMBOS_PER_ROUND 个组合。
        // 取模是为了绕回开头 —— 否则跑到末尾那几轮只剩三四个组合，覆盖会很不均匀。
        int startIndex = cursorService.get(COMBO_CURSOR_KEY, 0) % totalCombos;
        int runCount = Math.min(MAX_COMBOS_PER_ROUND, totalCombos);
        if (runCount < totalCombos) {
            log.info("本轮按轮转取 {} 个组合（全量 {} 个，从第 {} 个开始），剩余组合下一轮继续",
                    runCount, totalCombos, startIndex + 1);
            info(String.format("本轮跑 %d 个搜索组合（全量 %d 个，按轮转分批，剩下的下一轮继续）",
                    runCount, totalCombos));
        }
        // 游标不要在这里一次性推进到 startIndex+runCount：那样任务如果跑到一半被停止，
        // 没跑到的组合会被永久跳过（下一轮直接从那之后开始）。
        // 改成每成功跑完一个组合就在循环末尾推进一位，停止时游标正好停在"下一个没跑的"。
        // 每次推进都做取模，所以绕回开头也是连续的。

        // 每次"重新导航一次搜索页"之前都要随机停顿，第一轮除外（还没发生过请求）。
        // 为什么不能只靠 submit 内部的 pauseBetweenPages：那段代码挂在"点下一页"上，
        // 每词只取 1 页（MAX_PAGES_PER_KEYWORD = 1）时几乎执行不到，等于换关键词零间隔连发导航。
        int navigationCount = 0;

        for (int k = 0; k < runCount; k++) {
            // 绕回：从 startIndex 起往后数，超过末尾就从头接上
            int idx = (startIndex + k) % totalCombos;
            com.offerpilot.worker.utils.SearchCombos.Combo combo = combos.get(idx);
            String keyword = combo.keyword;
            String cityCode = combo.city;
            if (shouldStop()) {
                info("收到停止指令，提前结束关键词循环");
                break;
            }
            // 日上限命中后不要继续换组合：配额当天不会恢复，继续跑只是空转 + 加风控证据
            if (dailyLimitReached) {
                info("今日投递已达上限，结束本轮剩余组合");
                break;
            }
            try {
                if (!ensurePageAlive()) {
                    info("浏览器多次重建失败，本次任务无法继续");
                    return resultList.size();
                }
                if (navigationCount++ > 0) {
                    // 换关键词/换城市 = 重新导航一次搜索页。2026-12-09 加强：
                    // 间隔从 20-30 秒拉长到 40-70 秒。猎聘的验证页几乎都出现在
                    // "连续换组合"这一段，单岗位投递间隔保持原样以免整体过慢。
                    riskGuard.pauseBetweenCombos(this::shouldStop);
                    if (shouldStop()) {
                        info("收到停止指令，结束关键词循环");
                        return resultList.size();
                    }
                }
                submit(combo);
            } catch (AccountBlockedException blocked) {
                // 账号级封禁不是「这个关键词失败」：换词重试只会继续给风控加证据。
                // 直接结束整轮，由 LiepinJobService 写封禁冷却并停止续跑。
                log.error("猎聘命中账号级封禁（403），结束本轮全部关键词", blocked);
                return resultList.size();
            } catch (Exception e) {
                // 页面可能是在这次操作「进行期间」才被换成拦截页的（等列表超时后才发现），
                // 异常本身只是个超时，看不出封禁 —— 兜底分支必须补一次静默判定，
                // 否则会被当成「这个关键词没结果」跳到下一个（2026-12-03）
                if (detectAccountBlocked("关键词异常兜底")) {
                    return resultList.size();
                }
                // 单个关键词/城市出问题不该让整个平台任务归零（原来一个超时就丢掉了后面 6 个关键词）
                log.error("猎聘关键词【{}】城市【{}】投递失败，跳过继续下一个", keyword, cityCode, e);
                info(String.format("【%s】投递异常，跳过该城市: %s", keyword, e.getMessage()));
                // 页面挂了就重建浏览器再继续，不再结束整轮任务
                if (isPageDead()) {
                    if (!recoverPageIfDead()) {
                        info("浏览器多次重建失败，本次任务无法继续");
                        return resultList.size();
                    }
                    // 恢复成功：重投当前这个关键词（它刚才因为页面挂掉没跑成）
                    try {
                        submit(combo);
                    } catch (AccountBlockedException blocked) {
                        log.error("猎聘浏览器恢复后重投时命中账号级封禁（403），结束本轮", blocked);
                        return resultList.size();
                    } catch (Exception retryErr) {
                        log.error("猎聘浏览器恢复后重投【{}】仍失败，跳过", keyword, retryErr);
                        info(String.format("【%s】页面恢复后重投失败，跳过该城市", keyword));
                    }
                }
            }
            // 这个组合已经处理过（成功或已尽力重试），游标推进到下一位，
            // 保证下一轮从"真的还没跑过的"那个组合开始
            cursorService.set(COMBO_CURSOR_KEY, (idx + 1) % totalCombos);
        }
        return resultList.size();
    }

    /**
     * 扫描「我的沟通」抽屉，把 HR 明确拒绝过的公司写进黑名单。
     *
     * <p>为什么要做这个：黑名单以前只能靠用户手动维护，而"对方说不要"这个信号
     * 其实已经在聊天里了——每次投递结束都白白丢掉。Boss 早就有这个能力
     * （{@code Boss.updateBlacklistFromChats()}），猎聘一直缺，导致同一家公司的
     * 岗位下一轮还会被重复投递。
     *
     * <p>与 Boss 的差异：猎聘没有平台自带的"不合适"分类，只能读「我的沟通」
     * 列表里的最后一条消息做关键词判断，判定规则统一走 {@link RejectPhrases}。
     *
     * <p>页面结构（2026-12-01 实测）：
     * 入口 {@code .im-ui-basic-entry} 是 JS 组件不是链接，点击后在右侧展开抽屉，
     * 每条会话 {@code .im-ui-contact-info} 内含 HR 名、{@code 职位·公司名}、最后消息。
     * 没有独立 URL（/chat/、/im/、/message/ 均 404），所以只能走点击。
     *
     * <p>整个方法吞掉所有异常：拉黑是投递之后的"锦上添花"，
     * 它失败绝不该让一次已经成功的投递变成失败。
     *
     * @return 本次新增的黑名单公司数
     */
    public int syncBlacklistFromChats() {
        if (page == null || isPageDead()) {
            log.warn("[猎聘] 页面不可用，跳过聊天记录扫描");
            return 0;
        }

        int added = 0;
        try {
            info("正在扫描猎聘聊天记录，自动整理黑名单…");

            // 入口只在首页/搜索结果页的固定浮层上，先去一个稳定页面
            page.navigate("https://c.liepin.com/", new Page.NavigateOptions().setTimeout(30000));
            PlaywrightUtil.sleep(4);

            Locator entry = page.locator(IM_CONTACT_ENTRY);
            if (entry.count() == 0) {
                log.info("[猎聘] 未找到「我的沟通」入口，跳过扫描");
                return 0;
            }
            entry.first().click();
            PlaywrightUtil.sleep(5);

            Locator items = page.locator(IM_CONTACT_ITEM);
            int count = items.count();
            if (count == 0) {
                log.info("[猎聘] 聊天列表为空，跳过扫描");
                return 0;
            }
            log.info("[猎聘] 聊天列表共 {} 条会话，开始判定", count);

            // 已存在的黑名单先读出来，避免重复判定与重复写库
            java.util.Set<String> existing = blacklistService == null
                    ? java.util.Collections.emptySet()
                    : blacklistService.getCompanies(BlacklistService.PLATFORM_LIEPIN);

            for (int i = 0; i < count; i++) {
                try {
                    Locator item = items.nth(i);

                    Locator msgEl = item.locator(IM_CONTACT_LAST_MSG);
                    if (msgEl.count() == 0) {
                        continue;
                    }
                    String message = msgEl.first().textContent();

                    // 只处理"对方在拒绝"的会话，其余一律不动
                    if (!RejectPhrases.isRejection(message)) {
                        continue;
                    }

                    Locator subEl = item.locator(IM_CONTACT_TITLE_SUB);
                    if (subEl.count() == 0) {
                        continue;
                    }
                    String company = extractCompanyFromSub(subEl.first().textContent());
                    company = RejectPhrases.cleanCompanyName(company);
                    if (!RejectPhrases.isUsableCompanyName(company)) {
                        continue;
                    }

                    // 本地已有则跳过，省一次数据库往返
                    final String finalCompany = company;
                    if (existing.stream().anyMatch(v -> v.contains(finalCompany) || finalCompany.contains(v))) {
                        continue;
                    }

                    if (blacklistService != null
                            && blacklistService.add(BlacklistService.PLATFORM_LIEPIN,
                                    BlacklistService.TYPE_COMPANY, finalCompany)) {
                        added++;
                        log.info("[猎聘] 自动加入黑名单：{}（回复：{}）", finalCompany, message);
                    }
                } catch (Exception e) {
                    // 单条会话解析失败不影响其余会话
                    log.debug("[猎聘] 解析第 {} 条会话失败：{}", i, e.getMessage());
                }
            }

            info(added > 0
                    ? String.format("黑名单已更新：新增 %d 家公司", added)
                    : "聊天记录里没有新的拒绝信息，黑名单未变更");

        } catch (Exception e) {
            log.warn("[猎聘] 聊天记录扫描失败（不影响投递结果）：{}", e.getMessage());
        }
        return added;
    }

    /**
     * 合并两个来源的黑名单关键词。
     *
     * <p>历史上猎聘的黑名单是配置表里的一个多行文本框（{@code config.blacklist}），
     * 现在改成了结构化的独立表（与 Boss 共用 {@code boss_blacklist}，靠 platform 区分）。
     * 老用户在文本框里填过的词不能丢，所以这里取**并集**：
     * 新表里的（含自动拉黑自动写入的）+ 旧文本框里的。
     *
     * <p>结果缓存在本轮任务内：一个任务要判定成百上千个岗位，
     * 每次都去查一次数据库既慢又没必要——任务运行期间黑名单不会变（拉黑发生在收尾之后）。
     */
    /**
     * 按类型取黑名单（2026-12-09 新增，带缓存）。
     * <p>公司类只用于匹配公司名，岗位类只用于匹配岗位名——混用会误杀，
     * 例如岗位黑名单里的「产品」会拦掉「AI产品经理」。</p>
     */
    /**
     * 本轮配置快照（2026-12-09）。
     * <p>此前 multiFilterSkipReason 每个岗位都调一次 localFilterService.get()，
     * 等于逐岗位查库。配置一轮内不变，缓存到实例字段即可。</p>
     */
    private com.offerpilot.application.entity.LocalFilterConfigEntity localFilterSnapshot;

    private com.offerpilot.application.entity.LocalFilterConfigEntity localFilter() {
        if (localFilterService == null) {
            return new com.offerpilot.application.entity.LocalFilterConfigEntity();
        }
        if (localFilterSnapshot == null) {
            localFilterSnapshot = localFilterService.get();
        }
        return localFilterSnapshot;
    }

    /**
     * 站点提示/广告位文本的特征词（2026-12-09）。
     * <p>猎聘把"今日投递已达上限""请稍后重试"这类提示也塞进了岗位列表接口，
     * 标题被截断后就成了 {@code 您已突破每} 这种假岗位。</p>
     */
    private static final java.util.List<String> DIRTY_TITLE_HINTS = java.util.List.of(
            "您已突破", "已突破每日", "每日投递已达上限", "请稍后重试",
            "请完成验证", "访问过于频繁", "安全验证");

    /**
     * 是否是站点提示类脏数据（不是真实岗位）。
     * <p>判据：标题为空/单字，或命中站点提示文案。真实岗位标题极少只有 1 个字，
     * 而站点提示语一定有明显特征词，所以阈值放到 2 个字（保留"会计"这类短岗名）。</p>
     */
    private static boolean isDirtyTitle(String title) {
        if (title == null) {
            return true;
        }
        String t = title.trim();
        if (t.length() < 2) {
            return true;
        }
        for (String kw : DIRTY_TITLE_HINTS) {
            if (t.contains(kw)) {
                return true;
            }
        }
        return false;
    }

    private java.util.List<String> blackByType(String type) {
        return blackCache.computeIfAbsent(type, t -> {
            java.util.LinkedHashSet<String> merged = new java.util.LinkedHashSet<>();
            try {
                if (blacklistService != null) {
                    merged.addAll(blacklistService.getValues(BlacklistService.PLATFORM_LIEPIN, t));
                }
            } catch (Exception e) {
                log.warn("[猎聘] 读取黑名单({})失败：{}", t, e.getMessage());
            }
            // 旧 config.blacklist 字段里的都是公司/泛词，归到公司类
            if (BlacklistService.TYPE_COMPANY.equals(t) && config != null && config.getBlacklist() != null) {
                for (String kw : config.getBlacklist()) {
                    if (kw != null && !kw.trim().isEmpty()) {
                        merged.add(kw.trim());
                    }
                }
            }
            return new java.util.ArrayList<>(merged);
        });
    }


    /**
     * 本轮生效的黑名单关键词缓存。用 volatile 是因为扫描线程与投递线程可能先后访问，
     * 缓存失效只在任务实例重建时发生（Liepin 是 prototype 作用域，每轮重新取 Bean）。
     */
    /** 按类型缓存的黑名单（company / job / recruiter），每轮开头清空 */
    private final java.util.Map<String, java.util.List<String>> blackCache =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 这个岗位是否已经判定过（投过 / 判过不合适 / 命中过黑名单）。
     *
     * <p>拿不到 jobId 时返回 false —— 宁可多扫一遍，也不要把没判过的岗位当成判过，
     * 那样会静默漏投，用户完全看不出来。
     */
    private boolean isAlreadyJudged(LiepinEntity e) {
        if (judgedJobIds == null || judgedJobIds.isEmpty() || e == null) {
            return false;
        }
        Long id = e.getJobId();
        return id != null && judgedJobIds.contains(id);
    }

    /**
     * 记下这个岗位已经判定过（不区分结论：投了、过滤了、命中黑名单都算）。
     *
     * <p>必须"判定完就记"，而不是"投成功才记"——95% 的重复判定发生在被过滤的岗位上，
     * 只记投递成功的那部分等于没优化。
     */
    private void rememberJudged(LiepinEntity e) {
        if (e != null && e.getJobId() != null && judgedJobIds != null) {
            judgedJobIds.add(e.getJobId());
        }
    }

    /** 本轮因"已判定过"跳过的岗位数（供服务层生成收尾文案） */
    public int getAlreadyJudgedSkips() {
        return alreadyJudgedSkips;
    }

    /**
     * 标记已投递 = 写库 + 记入已判定集合。
     *
     * <p>两件事必须一起做，所以收成一个入口：只写库会让本轮内的同一岗位再被点一次，
     * 只记内存则下次启动会重复投。原来散在三处的 {@code liepinService.markDelivered(...)}
     * 都改成调这里，新增调用点也不会漏掉内存那一半。
     */
    private void markDeliveredAndRemember(Long jobId) {
        if (jobId == null) {
            return;
        }
        if (liepinService != null) {
            liepinService.markDelivered(jobId);
        }
        if (judgedJobIds != null) {
            judgedJobIds.add(jobId);
        }
    }

    /**
     * 从「招聘·广州星际悦动股份有限公司【usmile】」这样的文本里取出公司名。
     *
     * <p>该字段的格式是「{@code 职位·公司名}」，也可能只有「{@code 职位}」没有公司。
     * 以第一个「·」为界切分；没有分隔符时返回整串（宁可多判一次，也不漏）。
     */
    private static String extractCompanyFromSub(String sub) {
        if (sub == null) {
            return null;
        }
        String text = sub.trim();
        int idx = text.indexOf('·');
        if (idx >= 0 && idx + 1 < text.length()) {
            return text.substring(idx + 1).trim();
        }
        return text;
    }

    /**
     * 页面失效时重建浏览器并刷新页面引用。
     * <p><b>2026-11-26 修正：原来是"页面一死就 return，整个任务结束"。</b>
     * 表现是用户看到任务跑一两分钟就变回「开始投递」，还得手动再点。
     * 现在改成：尽量重建（最多 2 次），重建成功就继续投，只有彻底救不回来才结束。</p>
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
                info(String.format("猎聘浏览器已关闭，正在重建（第%d/2次）", attempt));
                playwrightManager.ensureReady("liepin");
                Page fresh = playwrightManager.getLiepinPage();
                if (fresh != null && !fresh.isClosed()) {
                    this.page = fresh;
                    // 新页面没有旧页面的监听，重新注册一遍
                    prepare();
                    log.info("猎聘浏览器重建完成，继续投递");
                    info("猎聘浏览器已恢复，继续投递");
                    return true;
                }
            } catch (Exception e) {
                log.warn("猎聘浏览器第 {} 次重建失败：{}", attempt, e.getMessage());
            }
            PlaywrightUtil.sleep(attempt == 1 ? 5 : 15);
        }
        return false;
    }

    /**
     * 单轮最多跑多少个「关键词 × 城市」组合。
     *
     * <p><b>2026-11-28 新增。</b>之前是 5 词 × 4 城 = 20 个组合全跑，每个组合都要重新导航一次
     * 搜索页并拉一轮列表接口。配合当时的 8-15 秒间隔，最坏情况 2 分 40 秒内发完 20 个搜索请求，
     * <b>热启动阶段</b>（任务刚开始、账号还没"热身"）的请求密度最高 —— 实测 11-28 重启后
     * 仅 2 分钟就撞上风控验证。</p>
     *
     * <p>削到 10 个组合后，配合 20-30 秒的间隔，同样一轮摊到 3.5-5 分钟，单分钟请求数从约 7.5
     * 降到约 2.5。剩下的组合不会被丢掉：{@link #COMBO_CURSOR_KEY} 会让下一轮从上次停下的位置继续，
     * 连续跑几轮就能把所有组合覆盖一遍，而不是每轮都从第一个关键词开始重复。</p>
     *
     * <p><b>2026-12-09 从 10 降到 8（加强防风控）。</b>配合组合间隔拉长到 40-70 秒，
     * 单轮"重新导航搜索页"的次数从 10 次降到 8 次；一圈（60 组合）由 6 轮变 8 轮，
     * 整体节奏更平缓。空转阈值 {@code LiepinJobService.maxIdleRounds()} 会按本常量
     * 自动换算圈数，改这里不需要同步改别处。</p>
     */
    public static final int MAX_COMBOS_PER_ROUND = 8;

    /**
     * 组合轮转游标：记录上一轮跑到全量组合列表的哪个位置。
     * <p>为什么需要它：加了单轮上限之后，如果每轮都从头开始，10 个组合永远是同一批
     * （前 2.5 个关键词），后面 2.5 个关键词和所有城市的岗位<b>永远投不到</b>。</p>
     *
     * <p><b>2026-12-09 改为落盘持久化：</b>static 只解决了"跨轮次、跨实例"，但<b>跨进程重启依然归零</b>。
     * 实测一天启动 17 次，每次日志都是「从第 1 个开始」——144 个组合里只跑过前 8 个，
     * 后面城市的组合从来没被搜到，配置改得再宽也作用不到它们。
     * 现在游标存进 SQLite 的 {@code task_cursor} 表，重启后从上次停下的位置继续。</p>
     */
    private static final String COMBO_CURSOR_KEY = "liepin.combo";

    /** 本轮开始/每个关键词前确认页面还活着；死了就重建。
     *  @return true 表示页面可用（原本就好，或重建成功） */
    private boolean ensurePageAlive() {
        if (!isPageDead()) {
            return true;
        }
        return recoverPageIfDead();
    }

    /**
     * 验证结束后，把业务页切到"真正可用的那张"。
     *
     * <p><b>为什么必须切（2026-11-28 实测）：</b>猎聘触发风控后，用户在验证页里做完短信验证，
     * 猎聘会把正常页<b>新开</b>在一个新标签里（{@code liepin.com/zhaopin/}），
     * 而原来那张 {@code safe.liepin.com} 的验证页标签<b>不会关</b>。
     * 只把"验证已通过"这个结论带回去是不够的 —— 后面所有导航、翻页、点卡片
     * 都还在 {@code this.page} 上执行，也就是还落在那张残留验证页上，
     * 用户看到的仍然是"我明明过了验证，它一动不动"。</p>
     *
     * <p>旧页故意不关：那是猎聘的验证/安全中心页，关掉可能让站点重新判定为异常请求。</p>
     *
     * @return true 表示页面确实被换掉了（调用方据此知道下标/局部 Locator 已失效）
     */
    private boolean adoptVerifiedPage(Page verifiedPage) {
        if (verifiedPage == null) {
            return false;
        }
        try {
            if (verifiedPage.isClosed() || verifiedPage == page) {
                return false;
            }
        } catch (Exception ignored) {
            return false;
        }
        String url = "?";
        try {
            String u = verifiedPage.url();
            if (u != null) {
                url = u;
            }
        } catch (Exception ignored) {
        }
        this.page = verifiedPage;
        // 标记换页：当前这页的卡片和 lastApiEntities 下标已经失配，不能再顺着往下投
        this.pageSwitchedDuringVerify = true;
        if (playwrightManager != null) {
            // 同步给 manager：否则后台登录监控还会去读那张残留的验证页，
            // 一是白花时间，二是可能把"验证页"误当成"登录失效"
            playwrightManager.adoptPage("liepin", verifiedPage);
        }
        log.info("验证已通过，业务页切换到新标签：{}", url);
        info("验证已通过，已切到新打开的猎聘页面继续投递");
        return true;
    }

    // ========== 解析接口JSON并保存到数据库 ==========
    private void parseAndPersistLiepinData(String json) {
        try {
            ObjectMapper mapper = new ObjectMapper();
            JsonNode root = mapper.readTree(json);
            // 兼容两种结构：data.data.jobCardList 或 data.jobCardList
            JsonNode cardList = root.path("data").path("data").path("jobCardList");
            if (!cardList.isArray()) {
                cardList = root.path("data").path("jobCardList");
            }
            if (!cardList.isArray()) {
                return;
            }
            List<LiepinEntity> parsed = new ArrayList<>();
            for (JsonNode item : cardList) {
                JsonNode job = item.path("job");
                JsonNode comp = item.path("comp");
                JsonNode recruiter = item.path("recruiter");

                Long jobId = readLong(job.path("jobId"));
                if (jobId == null) {
                    continue;
                }

                LiepinEntity entity = new LiepinEntity();
                entity.setJobId(jobId);
                entity.setJobTitle(readText(job.path("title")));
                entity.setJobLink(readText(job.path("link")));
                entity.setJobSalaryText(readText(job.path("salary")));
                entity.setJobArea(readText(job.path("dq")));
                entity.setJobEduReq(readText(job.path("requireEduLevel")));
                entity.setJobExpReq(readText(job.path("requireWorkYears")));
                entity.setJobPublishTime(readText(job.path("refreshTime")));

                entity.setCompId(readLong(comp.path("compId")));
                entity.setCompName(readText(comp.path("compName")));
                entity.setCompIndustry(readText(comp.path("compIndustry")));
                entity.setCompScale(readText(comp.path("compScale")));

                entity.setHrId(readText(recruiter.path("recruiterId")));
                entity.setHrName(readText(recruiter.path("recruiterName")));
                entity.setHrTitle(readText(recruiter.path("recruiterTitle")));
                entity.setHrImId(readText(recruiter.path("imId")));
                // 活跃度：接口只有 inDay（今天是否活跃），用于本地"一天以内"判定
                entity.setHrActive(recruiter.path("inDay").asBoolean(false) ? "今日活跃" : "");

                // 站点提示文案会被接口当成岗位返回（实测 job_title='您已突破每'，
                // 是"您已突破每日投递上限"被截断）。这类记录没有真实岗位，
                // 入库只会污染数据表、并在投递流程里白占一次判定和一条日志。
                if (isDirtyTitle(entity.getJobTitle())) {
                    log.debug("跳过站点提示类脏数据：jobId={} title={}", jobId, entity.getJobTitle());
                    continue;
                }

                // 缓存到内存供页面投递显示使用（避免从页面读取文本）
                parsed.add(entity);
            }
            // 空结果也要落库+推进版本号：这是"服务器明确返回 0 个岗位"，
            // 和"没拿到接口数据"是两件事，前者不该触发"跳过整页"的告警。
            try {
                if (!parsed.isEmpty()) {
                    liepinService.insertSnapshotsIfNotExistsBatch(parsed);
                }
            } catch (Exception e) {
                log.warn("批量保存猎聘岗位数据失败: {}", e.getMessage());
            }
            lastApiEntities = parsed;
        } catch (Exception e) {
            log.warn("解析猎聘JSON失败: {}", e.getMessage());
        }
    }

    private String readText(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) return null;
        String v = node.asText();
        return (v == null || v.isEmpty()) ? null : v;
    }

    private Long readLong(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) return null;
        try {
            if (node.isNumber()) {
                long v = node.asLong();
                return v == 0 ? null : v;
            }
            if (node.isTextual()) {
                String t = node.asText();
                if (t == null || t.isEmpty()) return null;
                long v = Long.parseLong(t.trim());
                return v == 0 ? null : v;
            }
        } catch (Exception e) { log.debug("忽略异常（已降级）: {}", e.getMessage()); }
        return null;
    }

    private String safeText(String s) {
        if (s == null) return null;
        return s.replaceAll("\n", " ").replaceAll("【 ", "[").replaceAll(" 】", "]");
    }

    private boolean shouldStop() {
        return shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get());
    }

    private void info(String msg) {
        if (progressCallback != null) {
            progressCallback.onProgress(msg, null, null);
        } else {
            log.info(msg);
        }
    }

    /** 猎聘改版后的右侧详情面板（卡片本身不再包含操作按钮） */
    private static final String DETAIL_CARD = ".search-job-detail-card";

    /**
     * 详情面板里的「聊一聊」按钮。
     * <p>优先用埋点 id（最稳定），再退化到文本匹配，避免整类 class 名带随机串时失效。</p>
     */
    private static final String CHAT_BTN_IN_DETAIL =
            "[data-tlg-elem-id='c_pc_search_job_detail_card_chat_btn'], button:has-text('聊一聊')";

    /**
     * 点开卡片，在右侧详情面板里找「聊一聊」按钮。
     *
     * <p><b>2026-12-10 实测根因：</b>猎聘把搜索结果改成「左侧卡片列表 + 右侧详情面板」。
     * 运行时 DOM 日志显示卡片 {@code job-card-pc-container search-job-card} 内部
     * <b>只有</b>标题/薪资/标签/公司名，8 个按钮选择器全部命中 0 个（连裸 {@code button} 都是 0）；
     * 「聊一聊」按钮实际渲染在 {@code .search-job-detail-card} 详情面板中，
     * 必须先点开卡片才会出现。旧实现只在卡片内部找按钮，所以整轮扫描几百个岗位、
     * 发起 0 个聊天。</p>
     *
     * <p>这里用 {@code waitFor} 等按钮可见（Playwright 自身的事件驱动等待），
     * 不靠固定 sleep——详情面板是异步渲染的，固定等待既慢又不稳。</p>
     *
     * @param card    岗位卡片
     * @param jobName 岗位标题，用于确认详情面板已切到这张卡片
     * @return 详情面板里的「聊一聊」按钮；找不到返回 null
     */
    private Locator openDetailAndFindChatButton(Locator card, String jobName) {
        try {
            Locator nameEl = card.locator(".search-job-card-name-text");
            Locator clickTarget = nameEl.count() > 0 ? nameEl.first() : card;
            clickTarget.click(new Locator.ClickOptions().setTimeout(8000));

            Locator panel = page.locator(DETAIL_CARD).first();
            panel.waitFor(new Locator.WaitForOptions()
                    .setState(WaitForSelectorState.VISIBLE).setTimeout(8000));

            // 详情面板是复用的：确认它已经切到当前这张卡片，避免点到上一个岗位的按钮
            if (jobName != null && !jobName.isBlank()) {
                String panelText = String.valueOf(panel.innerText());
                String probe = jobName.length() > 12 ? jobName.substring(0, 12) : jobName;
                if (!panelText.contains(probe)) {
                    log.debug("[猎聘] 详情面板尚未切到当前岗位（面板文本不含【{}】），跳过本卡片", probe);
                    return null;
                }
            }

            Locator btn = panel.locator(CHAT_BTN_IN_DETAIL);
            btn.first().waitFor(new Locator.WaitForOptions()
                    .setState(WaitForSelectorState.VISIBLE).setTimeout(8000));
            return btn.first();
        } catch (Exception e) {
            log.debug("[猎聘] 点开卡片后详情面板里未找到「聊一聊」按钮：{}", e.getMessage());
            return null;
        }
    }

    private void submit(com.offerpilot.worker.utils.SearchCombos.Combo combo) {
        String keyword = combo == null ? "" : combo.keyword;
        String cityCode = combo == null ? "" : combo.city;
        // 清洗关键词：去掉前后引号与多余空白
        String cleanKeyword = keyword == null ? "" : keyword.replace("\"", "").trim();
        // 导航 + 同线程抓取本次搜索结果（避免回调线程死锁，也避免异步读 body 的竞态）
        // 2026-12-14：组合里的年限/学历/活跃度/薪资单值一并带到站点，让站点侧也按这一档检索
        String targetUrl = getSearchUrl(cityCode,
                combo == null ? null : combo.experience,
                combo == null ? null : combo.degree,
                combo == null ? null : combo.activity,
                combo == null ? null : combo.salary) + "&key=" + cleanKeyword;
        lastApiEntities = new ArrayList<>();
        parseSearchResponse(navigateAndCapture(targetUrl));

        // 账号级封禁必须先于验证页判断：403 没有「完成验证」这条路，
        // 用验证页逻辑去等会一直空转，而每次重试都在给风控加证据（2026-12-03）。
        checkAccountBlocked("搜索结果页");

        // 日上限检测（2026-12-09）：撞上限时站点弹「您已突破每日…」提示框，
        // 卡片解析会把提示文字当岗位标题读进来，之后每个组合都在空转，必须提前收手。
        if (detectDailyLimit()) {
            return;
        }

        // 已经重新导航到本关键词的搜索页并重抓了接口数据 → 卡片和 lastApiEntities 又对上了。
        // 这里清掉上一轮"中途换页"的标记，否则下一个关键词会一进来就跳过不投。
        pageSwitchedDuringVerify = false;

        // 打开搜索页后先看一眼是不是被弹到验证页：命中就等人工过验证。
        // waitForVerifyAndResolve 不会超时自行结束，只有用户点停止才返回 null；
        // 返回的页面可能**不是**入参那张：猎聘验证通过后会把正常页新开在一个新标签里，
        // 原来那张 safe.liepin.com 的验证页标签还留着（2026-11-28 实测）。
        if (riskGuard.isVerifyPage(page)) {
            Page verifiedPage = riskGuard.waitForVerifyAndResolve(page, this::shouldStop, this::info, null);
            if (verifiedPage == null) {
                return;
            }
            adoptVerifiedPage(verifiedPage);
            // 验证通过后重新加载搜索页再抓一次数据
            lastApiEntities = new ArrayList<>();
            parseSearchResponse(navigateAndCapture(targetUrl));
            // 过完验证的这次重载也可能直接落到拦截页（验证通过≠账号恢复），必须复核
            checkAccountBlocked("验证后重载");
            // 已经在新页上重新导航到目标搜索页并重新抓了接口数据，
            // 卡片和 lastApiEntities 又对得上了 → 清掉"不要再投本页"的标记，
            // 否则这个关键词会一个都不投（标记本来是为"投递中途被换页"准备的）。
            pageSwitchedDuringVerify = false;
        }

        // 等待结果列表就绪：有分页按分页翻，只有一页也照投，确实没结果就跳过本关键词
        Locator paginationBox = waitForResultList(cleanKeyword);
        if (paginationBox == null) {
            info(String.format("【%s】搜索结果为空，跳过该关键词", cleanKeyword));
            return;
        }
        // 默认按单页处理：结果不足一页时 Ant Design 不渲染分页容器，
        // 而 maxPage 是对象字段，不重置会沿用上一个关键词的页数
        maxPage = 1;
        if (paginationBox.count() > 0) {
            setMaxPage(paginationBox.locator("li"));
        }
        
        for (int i = 0; i < maxPage; i++) {
            if (shouldStop()) {
                info("收到停止指令，结束分页循环");
                return;
            }
            // 投满一批会自动休整后继续，不再结束关键词分页
            riskGuard.canDeliver();
            try {
                // 尝试关闭订阅弹窗
                Locator closeBtn = page.locator(SUBSCRIBE_CLOSE_BTN);
                if (closeBtn.count() > 0) {
                    closeBtn.click();
                }
            } catch (Exception ignored) {
            }
            
        // 等待岗位卡片挂载（不要求可见，避免因遮挡造成超时）
        page.waitForSelector(
            JOB_CARDS,
            new Page.WaitForSelectorOptions()
                .setState(WaitForSelectorState.ATTACHED)
                .setTimeout(15000)
        );
            if (lastApiEntities.isEmpty()) {
                // 没有接口数据就无法判断岗位是否对口，此时继续投等于瞎投，直接跳过本页
                log.warn("第【{}】页没有可用的岗位数据，跳过本页以免误投（{}）", i + 1, cleanKeyword);
            } else {
                info(String.format("正在投递【%s】第【%d】页...", cleanKeyword, i + 1));
                submitJob(cityCode);
                info(String.format("已投递第【%d】页所有的岗位...", i + 1));
            }
            
            // 已到本关键词的页数上限：直接收尾，不要再点"下一页"。
            // 只取 1 页（MAX_PAGES_PER_KEYWORD = 1）时这一步是净浪费 ——
            // 点下去会真实发出一次翻页请求，拿到的那一页却永远不会被处理，
            // 纯粹给站点多加一次爬虫特征（猎聘那次被弹验证页就是这么攒出来的）。
            if (i + 1 >= maxPage) {
                break;
            }

            // 查找下一页按钮（AntD v5 结构）
            paginationBox = page.locator(PAGINATION_BOX);
            Locator nextLi = paginationBox.locator(NEXT_PAGE);
            if (nextLi.count() > 0) {
                String cls = nextLi.first().getAttribute("class");
                boolean disabled = cls != null && cls.contains("ant-pagination-disabled");
                if (!disabled) {
                    // 翻页是最容易被判定为机器人的动作之一：先随机停一下再点
                    riskGuard.pauseBetweenPages(this::shouldStop);
                    // 翻页并同线程抓取下一页的搜索结果
                    lastApiEntities = new ArrayList<>();
                    Locator btn = nextLi.first().locator("button.ant-pagination-item-link");
                    Response pageResponse = btn.count() > 0
                            ? clickAndCapture(() -> btn.first().click())
                            : clickAndCapture(() -> nextLi.first().click());
                    parseSearchResponse(pageResponse);
                    // 翻页同样可能翻到拦截页：先分封禁（硬停），再分验证页（等人工）
                    checkAccountBlocked("翻页");
                    // 翻完页复核验证页：命中就等人工（不超时、不结束任务），过了继续翻
                    if (riskGuard.isVerifyPage(page)) {
                        Page verifiedPage = riskGuard.waitForVerifyAndResolve(
                                page, this::shouldStop, this::info, null);
                        if (verifiedPage == null) {
                            return;
                        }
                        if (adoptVerifiedPage(verifiedPage)) {
                            // 页面被整体换掉了：局部变量 paginationBox / maxPage 都是旧页的，
                            // 接着往下点"下一页"只会点在另一张页上。收尾本关键词，
                            // 让外层下一个关键词从导航开始重走完整流程。
                            info(String.format("【%s】验证后页面已切换，本关键词提前收尾", cleanKeyword));
                            return;
                        }
                    }
                } else {
                    break;
                }
            } else {
                break;
            }
        }
        info(String.format("【%s】关键词投递完成！", cleanKeyword));
    }

    /** 工作年限 → 猎聘 workYearCode（实测：格式为"起始$结束"） */
    private static final java.util.Map<String, String> WORK_YEAR_CODES = java.util.Map.of(
            "应届生", "1", "1年以内", "0$1", "1-3年", "1$3", "3-5年", "3$5",
            "5-10年", "5$10", "10年以上", "10$999");

    /** 招聘者活跃 → 猎聘 pubTime（单位：天）。「今日活跃」是智联那边的说法，语义等同"一天以内" */
    private static final java.util.Map<String, String> PUB_TIME_CODES = java.util.Map.of(
            "今日活跃", "1", "一天以内", "1", "三天以内", "3", "一周以内", "7", "一个月以内", "30");

    /** 学历 → 猎聘 eduLevel（实测） */
    private static final java.util.Map<String, String> EDU_LEVEL_CODES = java.util.Map.of(
            "博士", "020", "硕士", "030", "本科", "040", "大专", "050",
            "中专/中技", "060", "高中", "080", "初中及以下", "090");


    /**
     * 构造搜索 URL：城市 + 关键词 + 单值筛选条件（2026-12-14）。
     *
     * <p>站点筛选只下发<b>单值</b>（组合展开后每个维度只有一个值），负责把结果集收窄：
     * 薪资 {@code salaryCode}、年限 {@code workYearCode}、学历 {@code eduLevel}、
     * 活跃度 {@code pubTime}。多值参数会被站点整段丢弃，所以不拼多值。</p>
     *
     * <p>站点筛选不保证语义精确（档位可能把「下限在区间内、上限更高」的岗位切掉），
     * 因此是否投递仍由 {@link #multiFilterSkipReason} 读取统一本地判定配置逐条兜底：
     * 平台页的薪资负责前置检索，本地判定的薪资负责最后是否投递。</p>
     */
    private String getSearchUrl(String cityCode, String experience, String degree,
                                String activity, String salary) {
        String baseUrl = "https://www.liepin.com/zhaopin/?";
        StringBuilder sb = new StringBuilder(baseUrl);
        if (cityCode != null && !cityCode.isEmpty()) {
            sb.append("city=").append(cityCode).append("&");
            sb.append("dq=").append(cityCode).append("&");
        }
        // 薪资前置检索（2026-12-14）：当前组合的单个薪资档位，只负责收窄站点结果集，
        // 是否投递仍由本地判定的期望薪资（k/月）做最终交集判定。
        appendSalary(sb, salary);
        // 组合里的单值条件带到站点：站点只认单值，多值会被整段丢弃（2026-12-09 实测）
        appendSingleCode(sb, "workYearCode", WORK_YEAR_CODES, experience, "工作年限");
        appendSingleCode(sb, "eduLevel", EDU_LEVEL_CODES, degree, "学历");
        appendPubTime(sb, activity);
        // scene=condition 必须带：没有它站点会把上述参数当成"初始态"清空
        sb.append("scene=condition&");
        sb.append("currentPage=0");
        return sb.toString();
    }

    /**
     * 薪资前置检索（2026-12-14）。
     * <p>猎聘搜索页的薪资参数是 {@code salaryCode}，取值与页面下拉一致：
     * 固定档位 {@code 1..7}（10万以下 / 10-15万 / 16-20万 / 21-30万 / 31-50万 /
     * 51-100万 / 100万以上），自定义档位是 {@code 下限$上限}（单位万/年），如 {@code 10$25}。</p>
     * <p>配置里允许写固定档位码、{@code 10$25} 以及 {@code 10-25} / {@code 10,25}；
     * 空、「不限」或无法解析时不带该参数，交给本地判定。</p>
     * <p><b>只负责搜索收窄，不决定投递</b>：站点档位可能把「下限在区间内、上限更高」
     * 的岗位切掉，最终能不能投仍由 {@link #multiFilterSkipReason} 的薪资交集判定。</p>
     */
    private void appendSalary(StringBuilder sb, String raw) {
        if (raw == null) {
            return;
        }
        String v = raw.trim().replace("，", ",");
        if (v.isEmpty() || "不限".equals(v)) {
            return;
        }
        // 平台固定档位：1..7 直接作为 salaryCode
        if (v.matches("[1-7]")) {
            sb.append("salaryCode=").append(v).append("&");
            return;
        }
        // 平台自定义档位：下限$上限（万/年）
        if (v.contains("$")) {
            String[] pair = v.split("\\$");
            if (pair.length == 2
                    && pair[0].matches("\\d+(?:\\.\\d+)?")
                    && pair[1].matches("\\d+(?:\\.\\d+)?")) {
                sb.append("salaryCode=").append(pair[0]).append("$").append(pair[1]).append("&");
            }
            return;
        }
        // 兼容 10-25 / 10,25 这类写法，统一成平台的自定义格式 10$25
        String[] parts = v.split("[,~\\-]");
        if (parts.length >= 2) {
            String lo = parts[0].replaceAll("[^0-9.]", "");
            String hi = parts[1].replaceAll("[^0-9.]", "");
            if (!lo.isEmpty() && !hi.isEmpty()) {
                sb.append("salaryCode=").append(lo).append("$").append(hi).append("&");
            }
        }
    }

    /** 单值编码下发（组合展开后每个维度只有一个值，不会再出现逗号多值） */
    private void appendSingleCode(StringBuilder sb, String param,
                                  java.util.Map<String, String> codes, String value, String label) {
        if (value == null || value.trim().isEmpty() || "不限".equals(value.trim())) {
            return;
        }
        String code = codes.get(value.trim());
        if (code == null) {
            log.warn("猎聘筛选项【{}】的取值【{}】不在已知编码里，本次不带该条件（本地仍会判）", label, value);
            return;
        }
        sb.append(param).append("=").append(code.replace("$", "%24")).append("&");
    }


    /**
     * 配置里的取值可能来自别的平台（例如智联的「今日活跃」「100-299人」），猎聘没有这些档位。
     * 原实现只打一条 info 就跳过，用户以为筛过了其实没筛，所以这里升级成 warn，
     * 并在整项都无效时明确告知"该条件等于不限"。
     */
    private void warnInvalidFilter(String label, java.util.List<String> invalid, boolean allInvalid) {
        if (invalid.isEmpty()) {
            return;
        }
        log.warn("猎聘筛选项【{}】中这些取值猎聘不支持，已忽略: {}", label, invalid);
        info("猎聘筛选项【" + String.join("、", invalid) + "】不是猎聘支持的取值，已忽略");
        if (allInvalid) {
            log.warn("猎聘筛选项【{}】全部取值无效，本次该条件不生效（等于不限）", label);
            info("猎聘筛选项【" + label + "】全部取值无效，本次该条件不生效（等于不限）");
        }
    }

    /**
     * 招聘者活跃度（pubTime，单位天）多选 → 只下发一个值。
     * 因为"≤1天"与"≤7天"取并集就等于"≤7天"，所以多选时取最大天数，站点也能正确识别。
     */
    private void appendPubTime(StringBuilder sb, String value) {
        if (value == null || value.trim().isEmpty()) {
            return;
        }
        // 「不限」优先：勾选后等于不按活跃度筛，URL 不带 pubTime，也不对共存的具体档位告警。
        for (String part : value.split(",")) {
            if ("不限".equals(part.trim())) {
                return;
            }
        }
        int maxDays = -1;
        java.util.List<String> invalid = new java.util.ArrayList<>();
        for (String part : value.split(",")) {
            String v = part.trim();
            if (v.isEmpty()) continue;
            String code = PUB_TIME_CODES.get(v);
            if (code == null) {
                invalid.add(v);
                continue;
            }
            try {
                maxDays = Math.max(maxDays, Integer.parseInt(code));
            } catch (NumberFormatException ignored) {
                // 编码不是数字则忽略
            }
        }
        warnInvalidFilter("招聘者活跃度", invalid, maxDays <= 0);
        if (maxDays > 0) {
            sb.append("pubTime=").append(maxDays).append("&");
        }
    }

    /**
     * 配置里的多选串（逗号分隔）→ 列表。
     *
     * <p>2026-12-09：<b>「不限」不再剔除</b>。它代表"岗位标注了不限"这个具体取值：
     * 勾了「经验不限」就只投写着"经验不限"的岗位；想要全部请把各档位全选。
     * 配置整项留空（返回空列表）才是"这一项不筛"。</p>
     */
    private java.util.List<String> splitCfg(String v) {
        // 统一委托给 LocalFilterService：「不限」保留、规模历史值归一化（5000-10000人 → 5000-9999人）
        // 等规则只在这里维护一份，三平台行为一致
        return com.offerpilot.application.service.LocalFilterService.split(v);
    }

    /**
     * 多选筛选的本地校验（URL 参数下发不保证站点支持多值，这里用接口数据再兜底筛一遍）。
     * @return null 表示通过；否则返回不通过原因
     */
    private String multiFilterSkipReason(LiepinEntity e, String cityCode) {
        if (e == null) {
            return null;
        }
        // 地域过滤（"只投容城县"这类区县级约束）。
        // 猎聘没有容城的城市页（city-rongcheng 404），只能按保定 140030 搜，
        // 结果里混着保定全市的岗位，所以必须用接口的 dq 字段（实测写作
        // "雄安新区-容城县"）在投递前再判一次。放在最前面是有意的：
        // 地域是最硬的约束，命中不了就没必要再花时间判学历/薪资/方向。
        //
        // areaFilterScope 限定"搜的是哪个城市才启用"：用户是「北京+深圳+…
        // +容城县」多选，全局白名单会顺手把北京等城市的结果全部判掉。
        if (areaFilterActive(cityCode) && !matchArea(e.getJobArea(), config.getAreaFilter())) {
            return "地域【" + (e.getJobArea() == null ? "" : e.getJobArea())
                    + "】不在指定范围" + config.getAreaFilter();
        }
        // 黑名单（2026-12-09 修）：按类型分开匹配 —— 公司类只比公司名，岗位类只比岗位名。
        // 之前把三类合并成一个列表同时比标题和公司名，导致岗位泛词（产品/运营/专员/助理…）
        // 把所有带这些字的技术岗全拦了（实测"产品"一项命中 139 次，包括「AI产品经理」）。
        String jobTitleForBlack = e.getJobTitle() == null ? "" : e.getJobTitle();
        String compForBlack = e.getCompName() == null ? "" : e.getCompName();
        for (String kw : blackByType(BlacklistService.TYPE_COMPANY)) {
            if (!compForBlack.isEmpty() && compForBlack.contains(kw)) {
                return "公司黑名单命中【" + kw + "】";
            }
        }
        for (String kw : blackByType(BlacklistService.TYPE_JOB)) {
            if (!jobTitleForBlack.isEmpty() && jobTitleForBlack.contains(kw)) {
                return "岗位黑名单命中【" + kw + "】";
            }
        }
        // HR 黑名单：猎聘接口有 recruiterName / recruiterTitle，两个都比
        for (String kw : blackByType(BlacklistService.TYPE_RECRUITER)) {
            String hrName = e.getHrName() == null ? "" : e.getHrName();
            String hrTitle = e.getHrTitle() == null ? "" : e.getHrTitle();
            if ((!hrName.isEmpty() && hrName.contains(kw))
                    || (!hrTitle.isEmpty() && hrTitle.contains(kw))) {
                return "HR黑名单命中【" + kw + "】";
            }
        }
        // 2026-12-09：筛选条件统一从「本地判定」配置读（三平台共用一套），
        // 不再读平台自己的 degree/experience/company_size——那些字段已不参与判定。
        com.offerpilot.application.entity.LocalFilterConfigEntity lf = localFilter();
        // 2026-12-09：统一走 LocalFilterMatcher —— 学历按等级、年限/规模/薪资按区间交集，
        // 不再用字符串 contains / equals（旧实现里「5000-9999人」vs「5000-10000人」会被误杀）。
        if (!com.offerpilot.worker.utils.LocalFilterMatcher.matchDegree(
                splitCfg(lf.getDegree()), e.getJobEduReq())) {
            return "学历要求【" + e.getJobEduReq() + "】不在所选范围";
        }
        if (!com.offerpilot.worker.utils.LocalFilterMatcher.matchExperience(
                splitCfg(lf.getExperience()), e.getJobExpReq())) {
            return "工作年限【" + e.getJobExpReq() + "】不在所选范围";
        }
        if (!com.offerpilot.worker.utils.LocalFilterMatcher.matchCompanySize(
                splitCfg(lf.getCompanySize()), e.getCompScale())) {
            return "公司人数【" + e.getCompScale() + "】不在所选范围";
        }
        String salarySkip = com.offerpilot.worker.utils.LocalFilterMatcher.salarySkipReason(
                lf.getSalaryMin(), lf.getSalaryMax(), e.getJobSalaryText());
        if (salarySkip != null) {
            return salarySkip;
        }
        // 活跃度：猎聘接口只给 recruiter.inDay（今天是否活跃）。
        // 配置要求「一天以内」时严格按 inDay 判；要求更宽（三天/一周/一月）时接口无法区分，
        // 按放行处理——宁可多投，也不因为读不到活跃信息把对口岗位误杀。
        String activitySkip = checkHrActivity(lf.getActivity(), e.getHrActive());
        if (activitySkip != null) {
            return activitySkip;
        }
        // 方向闸门（2026-12-09 语义调整）：从"排除"改为"投递方向白名单"。
        // 岗位标题必须命中配置里的方向词之一才对口；不投的（外包、销售、某公司）
        // 交给黑名单，不再依赖内置 EXCLUDE 词表——按"像什么"猜误杀太多。
        if (lf.getRelevance() == null || lf.getRelevance() == 1) {
            String relevanceSkip = JobRelevance.directionSkipReason(
                    e.getJobTitle(),
                    com.offerpilot.application.service.LocalFilterService.split(lf.getRelevanceInclude()));
            if (relevanceSkip != null) {
                return relevanceSkip;
            }
        }
        return null;
    }

    /**
     * 当前搜索城市是否要启用 {@code areaFilter} 地域白名单。
     *
     * <p>用户实际是「北京 + 深圳 + 成都 + 杭州 + 容城县」这类多选。若只看
     * {@code areaFilter} 非空就过滤，容城的白名单会把北京等城市的结果全部判掉，
     * 表现为"加了个城市，其它城市全不投了"。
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
     * 地域匹配。
     *
     * <p>猎聘的地域文案是 {@code 省-市-区} 的短横线结构，实测保定结果里容城的岗位写作
     * {@code 雄安新区-容城县}，直接用 {@code contains("容城县")} 就能判。
     * 但"容城县"也可能带在更长的串里（如 {@code 雄安新区-容城县-其他}），
     * 所以用包含匹配而不是等值匹配。</p>
     *
     * <p>地域缺失时的取舍：<b>判为不通过</b>。理由是这个过滤存在的唯一目的就是
     * "只投容城县"，地域字段为空意味着无法确认它在容城，投出去多半是保定其他区县；
     * 漏投一个容城岗位的代价，远小于把整轮投递撒到保定全市。</p>
     */
    private boolean matchArea(String actual, java.util.List<String> selected) {
        if (selected == null || selected.isEmpty()) {
            return true;
        }
        if (actual == null || actual.isBlank()) {
            return false;
        }
        for (String s : selected) {
            if (s != null && !s.isEmpty() && actual.contains(s)) {
                return true;
            }
        }
        return false;
    }




    /**
     * 招聘者活跃度本地判定（2026-12-09）。
     *
     * <p>猎聘接口只提供 {@code recruiter.inDay}（布尔：今天是否活跃），
     * 没有更细的"三天内/一周内"时间戳。所以：
     * <ul>
     *   <li>配置只要「一天以内」→ 严格按 inDay 判，非今日活跃直接跳过；</li>
     *   <li>配置含更宽的档位（三天/一周/一月）或「不限」→ 接口无法区分，放行。</li>
     * </ul>
     * 取舍理由：读不到活跃信息时误杀对口岗位的代价，远大于多投一个不活跃的 HR。</p>
     *
     * @param activity 配置串（逗号分隔）
     * @param hrActive 岗位的活跃标记，目前取值 "今日活跃" / "" / null
     */
    private String checkHrActivity(String activity, String hrActive) {
        java.util.List<String> selected = splitCfg(activity);
        if (selected.isEmpty()) {
            return null; // 整项留空 = 不筛
        }
        // 活跃度是"人选属性"，不存在"岗位标注活跃不限"这种文案，
        // 所以勾「不限」等价于不限制活跃度（与经验/学历的语义不同）。
        if (selected.contains("不限")) {
            return null;
        }
        boolean onlyToday = selected.size() == 1 && "一天以内".equals(selected.get(0));
        if (!onlyToday) {
            return null; // 含更宽档位，接口判不了，放行
        }
        if (hrActive == null || hrActive.isEmpty()) {
            return null; // 读不到活跃信息，放行
        }
        if (hrActive.contains("今日") || hrActive.contains("一天")) {
            return null;
        }
        return "招聘者活跃度【" + hrActive + "】不满足一天以内";
    }

    /** 解析配置里的期望薪资：支持 "13$20" / "13-20" / "13,20"，返回 k/月。无法识别返回 null */
    private int[] parseSalaryRange(String cfg) {
        if (cfg == null) {
            return null;
        }
        String t = cfg.trim();
        if (t.isEmpty() || "不限".equals(t)) {
            return null;
        }
        String[] parts = t.split("[$,，]");
        if (parts.length < 2) {
            parts = t.split("-");
        }
        if (parts.length < 2) {
            return null;
        }
        try {
            int lo = (int) Math.round(Float.parseFloat(parts[0].replaceAll("[^0-9.]", "")));
            int hi = (int) Math.round(Float.parseFloat(parts[1].replaceAll("[^0-9.]", "")));
            if (lo <= 0 && hi <= 0) {
                return null;
            }
            return new int[]{Math.min(lo, hi), Math.max(lo, hi)};
        } catch (Exception e) {
            return null;
        }
    }





    /**
     * 等搜索结果就绪，返回分页容器 Locator；页面确实没有职位列表时返回 null。
     *
     * <p>原先这里是裸的 {@code waitForSelector(PAGINATION_BOX, 10s)}，踩过两次坑：
     * <ul>
     *   <li>刚启动服务、浏览器首屏还冷的时候，搜索页 10 秒渲染不完 → TimeoutError，
     *       而异常会一路抛到 execute()，整个平台任务直接结束；</li>
     *   <li>结果不足一页或关键词搜不到东西时，分页容器压根不存在，同样报错。</li>
     * </ul>
     * 现在的顺序：等分页 → 没有分页但已有卡片（说明就一页）→ 都没有则 reload 再来一轮 →
     * 仍然没有就认定该关键词无结果，由调用方跳过。
     *
     * <p>返回非 null 时，分页容器可能存在但 count()==0，调用方按单页处理。
     */
    private Locator waitForResultList(String keyword) {
        Locator paginationBox = page.locator(PAGINATION_BOX);
        if (tryWaitFor(PAGINATION_BOX, 10000)) {
            return paginationBox;
        }

        // 分页没渲染出来，但列表已经有卡片：只有一页，继续投
        if (tryWaitFor(JOB_CARDS, 2000)) {
            log.info("猎聘关键词【{}】未出现分页容器，按单页处理", keyword);
            return paginationBox;
        }

        // 首屏可能还在加载（服务刚启动后第一次搜索尤其慢），重新加载再给一次机会
        log.warn("等待猎聘搜索结果超时，重新加载搜索页后重试一次: {}", keyword);
        try {
            page.reload(new Page.ReloadOptions().setTimeout(20000));
        } catch (Exception e) {
            log.warn("重新加载猎聘搜索页失败: {}", e.getMessage());
        }
        if (tryWaitFor(PAGINATION_BOX, 10000) || tryWaitFor(JOB_CARDS, 3000)) {
            return paginationBox;
        }
        return null;
    }

    /** 等待某个选择器出现，超时返回 false 而不是抛异常 */
    private boolean tryWaitFor(String selector, int timeoutMs) {
        try {
            page.waitForSelector(selector, new Page.WaitForSelectorOptions().setTimeout(timeoutMs));
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** 浏览器页面是否已经不可用（手动关窗口 / 崩溃） */
    private boolean isPageDead() {
        try {
            return page == null || page.isClosed();
        } catch (Exception e) {
            return true;
        }
    }

    /** 等待点「聊一聊」后弹出的聊天窗口（新版聊天弹窗优先，兼容旧版头部长条） */
    private void waitForChatWindow(Page page) {
        try {
            page.waitForSelector(IM_CHAT_MODAL, new Page.WaitForSelectorOptions().setTimeout(5000));
        } catch (Exception e) {
            log.warn("等待聊天窗口超时，继续尝试后续步骤：{}", e.getMessage());
        }
    }

    /** 关闭聊天窗口（新版抽屉 / 旧版标题栏，都找不到就留着，不影响后续点击） */
    private void closeChatWindow(Page page) {
        try {
            Locator close = page.locator(IM_CHAT_CLOSE);
            if (close.count() > 0) {
                PlaywrightUtil.sleep(1);
                close.first().click();
            }
        } catch (Exception e) {
            log.debug("关闭聊天窗口失败：{}", e.getMessage());
        }
    }

    private void setMaxPage(Locator lis) {
        try {
            int count = lis.count();
            if (count >= 2) {
                String pageText = lis.nth(count - 2).textContent();
                int page = Integer.parseInt(pageText);
                // 页数封顶在 MAX_PAGES_PER_KEYWORD：分页条报 20 页也只取第 1 页。
                // 取最小值而不是直接赋值，是为了自增上限时仍然按实际页数走。
                if (page > 1) {
                    maxPage = Math.min(page, MAX_PAGES_PER_KEYWORD);
                }
            }
        } catch (Exception e) {
            // 页数解析失败沿用默认值（1 页）：日志要能对上「为什么只翻了首页」。
            log.debug("[猎聘] 解析翻页页数失败，沿用默认值: {}", e.getMessage());
        }
    }

    private void submitJob(String cityCode) {
        // 获取hr数量
        Locator jobCards = page.locator(JOB_CARDS);
        int count = jobCards.count();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < count; i++) {
            // 每张卡片打一次进度心跳：卡死看门狗靠它区分"页面慢"和"线程卡死"
            if (playwrightManager != null) {
                playwrightManager.heartbeat("liepin");
            }
            if (shouldStop()) {
                info("收到停止指令，结束卡片遍历");
                return;
            }
            // 前面已经判定封禁 → 剩下的卡片一张都不点，直接抛给 execute 收尾。
            // 这里用标志短路（不读页面），所以逐卡判断不会带来额外开销。
            if (accountBlocked) {
                throw new AccountBlockedException("liepin", accountBlockedUrl);
            }
            // 本轮中途被弹去验证页、用户在新标签里过了验证 → 页面已经换成另一张了。
            // 此时继续按原来的 i 往下遍历会出两种错：新页的卡片数跟当前页的接口数据
            // （lastApiEntities）根本对不上，过滤判定会拿错岗位；而且新页是刚打开的
            // 搜索页，卡片一张都没投过，接着投就是重复打招呼。
            // 直接结束本页，交给外层下一个关键词重新走一遍完整流程。
            if (pageSwitchedDuringVerify) {
                return;
            }
            // 获取当前岗位卡片（用于后续操作与缺省展示）
            Locator currentJobCard = page.locator(JOB_CARDS).nth(i);
            // 从接口数据获取展示所需字段，若接口数据缺失则使用缺省占位，仍尝试打招呼
            String jobName = null;
            String companyName = null;
            String salary = null;
            String recruiterName = null;
            if (i < lastApiEntities.size()) {
                LiepinEntity apiEntity = lastApiEntities.get(i);

                // 已判定去重（2026-12-01）：这是整条链上最快的出口，放在所有判定之前。
                // 一次 HashSet.contains 就结束，比走完地域/黑名单/学历/薪资/方向便宜得多。
                // 实测 11-30 当天同 654 个岗位被判了 12648 次，跳过它们才能把时间留给新岗位。
                // 日志用 debug：命中量极大，用 info 会把日志刷满。
                //
                // 注意计数口径：这里在 scannedCount++ **之前**返回，
                // 因为"判过的岗位"本轮并没有真正做筛选判定。若把它算进扫描数，
                // 收尾文案会显示"扫了 656 个只投 5 个"，看起来像筛选太严，
                // 实际是其中绝大部分早就判过了。省下的量单独用 alreadyJudgedSkips 统计。
                if (isAlreadyJudged(apiEntity)) {
                    alreadyJudgedSkips++;
                    log.debug("岗位【{}·{}】已判定过，跳过", safeText(apiEntity.getCompName()),
                            safeText(apiEntity.getJobTitle()));
                    continue;
                }

                // 每张进到这里的就是"扫到并做了判定"的岗位，先计数再判过滤，
                // 否则"0 投递"时算不出分母，没法告诉用户"是扫了 656 个都不合适"
                scannedCount++;

                // 多选筛选本地兜底：站点 URL 参数不保证支持多值，按接口数据再筛一遍
                String skipReason = multiFilterSkipReason(apiEntity, cityCode);
                if (skipReason != null) {
                    // 判过就记下：下一轮/下个关键词再遇到它，直接走上面的快速出口。
                    // 这里记的是"被过滤"的岗位，正是重复判定的绝对主力（95%）。
                    rememberJudged(apiEntity);
                    log.info("岗位【{}·{}】{}，跳过", safeText(apiEntity.getCompName()),
                            safeText(apiEntity.getJobTitle()), skipReason);
                    continue;
                }
                jobName = safeText(apiEntity.getJobTitle());
                companyName = safeText(apiEntity.getCompName());
                salary = safeText(apiEntity.getJobSalaryText());
                recruiterName = safeText(apiEntity.getHrName());
            }
            if (recruiterName == null) recruiterName = "HR";
            if (jobName == null) jobName = "岗位";
            if (companyName == null) companyName = "公司";
            if (salary == null) salary = "";
            
            try {
                // 使用JavaScript滚动到卡片位置，更稳定
                try {
                    // 先滚动到卡片位置
                    page.evaluate("(element) => element.scrollIntoView({behavior: 'instant', block: 'center'})", currentJobCard.elementHandle());
                    // PlaywrightUtil.sleep(1); // 等待滚动完成
                    
                    // 再次确保元素在视窗中
                    page.evaluate("(element) => { const rect = element.getBoundingClientRect(); if (rect.top < 0 || rect.bottom > window.innerHeight) { element.scrollIntoView({behavior: 'instant', block: 'center'}); } }", currentJobCard.elementHandle());
                    // PlaywrightUtil.sleep(1);
                } catch (Exception scrollError) {
                    log.warn("JavaScript滚动失败，尝试页面滚动: {}", scrollError.getMessage());
                    // 备用方案：滚动页面到大概位置
                    page.evaluate("window.scrollBy(0, " + (i * 200) + ")");
                    // PlaywrightUtil.sleep(1);
                }
                
                // 查找HR区域 - 尝试多种可能的HR标签选择器
                Locator hrArea = null;
                String[] hrSelectors = {
                    ".recruiter-info-box",  // 根据页面源码，这是主要的HR区域类名
                    ".recruiter-info, .hr-info, .contact-info",
                    "[class*='recruiter'], [class*='hr-'], [class*='contact']",
                    ".job-card-footer, .card-footer",
                    ".job-bottom, .bottom-info"
                };
                
                for (String selector : hrSelectors) {
                    Locator tempHrArea = currentJobCard.locator(selector);
                    if (tempHrArea.count() > 0) {
                        hrArea = tempHrArea.first();
                        log.debug("找到HR区域，使用选择器: {}", selector);
                        break;
                    }
                }
                
                // 如果找不到特定的HR区域，使用整个卡片
                if (hrArea == null) {
                    log.debug("未找到特定HR区域，使用整个岗位卡片");
                    hrArea = currentJobCard;
                }
                
                // 鼠标悬停到HR区域，触发按钮显示 - 简化悬停逻辑
                boolean hoverSuccess = false;
                int hoverRetries = 3;
                for (int retry = 0; retry < hoverRetries; retry++) {
                    try {
                        // 检查HR区域是否可见，如果不可见则跳过悬停
                        if (!hrArea.isVisible()) {
                            log.debug("HR区域不可见，跳过悬停操作");
                            hoverSuccess = true; // 设为成功，继续后续流程
                            break;
                        }
                        
                        // 直接悬停，不再进行复杂的微调
                        hrArea.hover(new Locator.HoverOptions().setTimeout(5000));
                        hoverSuccess = true;
                        break;
                    } catch (Exception hoverError) {
                        log.warn("第{}次悬停失败: {}", retry + 1, hoverError.getMessage());
                        if (retry < hoverRetries - 1) {
                            // 重试前重新滚动确保元素可见
                            try {
                                page.evaluate("(element) => element.scrollIntoView({behavior: 'instant', block: 'center'})", currentJobCard.elementHandle());
                                Thread.sleep(500); // 等待滚动完成
                            } catch (Exception e) {
                                log.warn("重试前滚动失败: {}", e.getMessage());
                            }
                        }
                    }
                }
                
                if (!hoverSuccess) {
                    log.warn("悬停操作失败，但继续查找按钮");
                    // 不再跳过，而是继续查找按钮，因为有些按钮可能不需要悬停就能显示
                }
                
                // PlaywrightUtil.sleep(1); // 等待按钮显示
                
                // 获取hr名字
                // 已从接口获取 HR 名字，无需再从页面读
                
            } catch (Exception e) {
                log.error("处理岗位卡片失败: {}", e.getMessage());
                continue;
            }
            
            // 查找聊一聊按钮
            Locator button = null;
            String buttonText = "";
            try {
                // 2026-12-10 实测：猎聘改成「左卡片 + 右详情面板」，按钮不在卡片里。
                // 先点开卡片、到详情面板里找；找到就直接用，省掉卡片内的无效遍历。
                Locator detailButton = openDetailAndFindChatButton(currentJobCard, jobName);
                if (detailButton != null) {
                    button = detailButton;
                    buttonText = String.valueOf(detailButton.textContent()).trim();
                }
            } catch (Exception e) {
                log.error("详情面板查找按钮失败: {}", e.getMessage());
            }

            // 详情面板没找到时，再退回卡片内查找（兼容页面回落到旧版布局的情况）
            try {
                if (button == null) {
                    // 在当前岗位卡片中查找按钮，尝试多种选择器
                    String[] buttonSelectors = {
                        "button.ant-btn.ant-btn-primary.ant-btn-round",
                        "button.ant-btn.ant-btn-round.ant-btn-primary",
                        "button[class*='ant-btn'][class*='primary']",
                        "button[class*='ant-btn'][class*='round']",
                        "button[class*='chat'], button[class*='talk']",
                        ".chat-btn, .talk-btn, .contact-btn",
                        "button:has-text('聊一聊')",
                        "button" // 最后尝试所有按钮
                    };

                    for (String selector : buttonSelectors) {
                        try {
                            Locator tempButtons = currentJobCard.locator(selector);
                            int buttonCount = tempButtons.count();
                            log.debug("选择器 '{}' 找到 {} 个按钮", selector, buttonCount);

                            for (int j = 0; j < buttonCount; j++) {
                                Locator tempButton = tempButtons.nth(j);
                                try {
                                    if (tempButton.isVisible()) {
                                        String text = tempButton.textContent();
                                        log.debug("按钮文本: '{}'", text);
                                        if (text != null && !text.trim().isEmpty()) {
                                            button = tempButton;
                                            buttonText = text.trim();
                                            // 只关注"聊一聊"按钮
                                            if (text.contains("聊一聊")) {
                                                log.debug("找到目标按钮: '{}'", text);
                                                break;
                                            }
                                        }
                                    }
                                } catch (Exception ignore) {
                                    log.debug("获取按钮文本失败: {}", ignore.getMessage());
                                }
                            }

                            if (button != null && buttonText.contains("聊一聊")) {
                                break;
                            }
                        } catch (Exception e) {
                            log.debug("选择器 '{}' 查找失败: {}", selector, e.getMessage());
                        }
                    }
                }
            } catch (Exception e) {
                log.error("查找按钮失败: {}", e.getMessage());
                // 不再保存页面源码
                continue;
            }
            
            // 提取 jobId（用于更新投递状态）
            Long jobIdForUpdate = null;
            if (i < lastApiEntities.size()) {
                jobIdForUpdate = lastApiEntities.get(i).getJobId();
            }
            if (jobIdForUpdate == null) {
                jobIdForUpdate = extractJobIdFromCard(currentJobCard);
            }

            // 检查按钮文本并点击
            if (button != null && buttonText.contains("聊一聊")) {
                // 投满一批会自动休整后继续，任务不结束
                riskGuard.canDeliver();
                riskGuard.pauseBetweenJobs(this::shouldStop);
                try {
                    // 在点击按钮前进行鼠标微调，先向右移动2像素，再向左移动2像素
                    try {
                        var boundingBox = button.boundingBox();
                        if (boundingBox != null) {
                            double centerX = boundingBox.x + boundingBox.width / 2;
                            double centerY = boundingBox.y + boundingBox.height / 2;
                            
                            // 先移动到按钮中心
                            page.mouse().move(centerX, centerY);
                            Thread.sleep(50);
                            
                            // 向右移动2像素
                            page.mouse().move(centerX + 2, centerY);
                            Thread.sleep(50);
                            
                            // 向左移动2像素（回到中心再向左2像素）
                            page.mouse().move(centerX - 2, centerY);
                            Thread.sleep(50);
                            
                            // 回到中心位置
                            page.mouse().move(centerX, centerY);
                            Thread.sleep(50);
                            
                            log.debug("完成鼠标微调，准备点击按钮");
                        }
                    } catch (Exception moveError) {
                        log.warn("鼠标微调失败，直接点击按钮: {}", moveError.getMessage());
                    }
                    
                    // 点击上限 6 秒。默认 30 秒的后果是：只要有一个卡片的按钮点不到，
                    // 整页就静默半分钟，日志一片空白，看着就像"任务卡死"。
                    String jobLabel = ((companyName == null ? "" : companyName) + " "
                            + (jobName == null ? "" : jobName)).trim();
                    log.info("点击聊一聊：{}", jobLabel);
                    try {
                        button.click(new Locator.ClickOptions().setTimeout(6000));
                    } catch (Exception clickError) {
                        log.warn("点击聊一聊失败（{}），跳过该岗位：{}", clickError.getMessage(), jobLabel);
                        // 连续失败达到阈值会退避：连着点不动通常说明已经被限流
                        riskGuard.onFailure(this::shouldStop);
                        continue;
                    }
                    riskGuard.onDelivered();
                    
                    // 猎聘点「聊一聊」会自动发送打招呼语；简历发送功能已移除，只打招呼
                    try {
                        // 等待聊天界面加载
                        waitForChatWindow(page);
                        closeChatWindow(page);
                        
                        resultList.add(sb.append("【").append(companyName).append(" ").append(jobName).append(" ").append(salary).append(" ").append(recruiterName).append(" ").append("】").toString());
                        sb.setLength(0);
                        // 点击成功后标记为已投递
                        if (jobIdForUpdate != null) {
                            markDeliveredAndRemember(jobIdForUpdate);
                        }
                        
                    } catch (Exception e) {
                        log.warn("关闭聊天窗口失败，但投递可能已成功: {}", e.getMessage());
                        // 即使关闭失败，也认为投递成功
                        resultList.add(sb.append("【").append(companyName).append(" ").append(jobName).append(" ").append(salary).append(" ").append(recruiterName).append(" ").append("】").toString());
                        sb.setLength(0);
                        if (jobIdForUpdate != null) {
                            markDeliveredAndRemember(jobIdForUpdate);
                        }
                    }
                    
                } catch (Exception e) {
                    log.error("点击按钮失败: {}", e.getMessage());
                }
            } else {
                // 如果按钮是“继续聊”，视为已投递
                if (button != null && buttonText.contains("继续聊") && jobIdForUpdate != null) {
                    markDeliveredAndRemember(jobIdForUpdate);
                }
                if (button != null) {
                    log.debug("跳过岗位（按钮文本不匹配）: 【{}】的【{}·{}】岗位，按钮文本: '{}'", companyName, jobName, salary, buttonText);
                } else {
                    // 不再保存页面源码
                }
            }

            // 每处理几个岗位复核一次验证页（读正文有 1.5 秒开销，不逐岗做）
            if (++verifyProbeCounter >= VERIFY_PROBE_INTERVAL) {
                verifyProbeCounter = 0;
                // 顺序不能反：403 是「账号被拒」，没有可完成的动作；
                // 用验证页去等它只会一直空转（2026-12-03）
                checkAccountBlocked("岗位列表");
                if (riskGuard.isVerifyPage(page)) {
                    Page verifiedPage = riskGuard.waitForVerifyAndResolve(
                            page, this::shouldStop, this::info, null);
                    if (verifiedPage == null) {
                        return;
                    }
                    // 换了页就直接结束本页：下标和卡片已经错位（详见 pageSwitchedDuringVerify）
                    if (adoptVerifiedPage(verifiedPage)) {
                        return;
                    }
                }
            }
        }
    }

    // 从岗位卡片的 data 属性中提取 jobId（兼容 lastApiEntities 缺失场景）
    private Long extractJobIdFromCard(Locator card) {
        try {
            // 新版页面：jobId 在"聊一聊"容器的 data-tlg-ext 里（%7B%22jobId%22%3A%22...）
            Locator chatBox = card.locator("[data-tlg-elem-id='c_pc_search_job_listcard_chat_btn']");
            if (chatBox.count() > 0) {
                String chatExt = chatBox.first().getAttribute("data-tlg-ext");
                if (chatExt != null && !chatExt.isEmpty()) {
                    String decoded = java.net.URLDecoder.decode(chatExt, java.nio.charset.StandardCharsets.UTF_8);
                    String id = new com.fasterxml.jackson.databind.ObjectMapper().readTree(decoded).path("jobId").asText(null);
                    if (id != null && !id.isEmpty()) {
                        return Long.parseLong(id);
                    }
                }
            }
        } catch (Exception ignore) {}
        try {
            String ext = card.getAttribute("data-tlg-ext");
            if (ext != null && !ext.isEmpty()) {
                try {
                    String decoded = java.net.URLDecoder.decode(ext, java.nio.charset.StandardCharsets.UTF_8);
                    com.fasterxml.jackson.databind.JsonNode node = new com.fasterxml.jackson.databind.ObjectMapper().readTree(decoded);
                    String jobIdStr = node.path("jobId").asText(null);
                    if (jobIdStr != null && !jobIdStr.isEmpty()) {
                        return Long.parseLong(jobIdStr);
                    }
                } catch (Exception ignore) {
                    java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\\\\"jobId\\\\\":\\\\\"(\\d+)\\\\\"").matcher(ext);
                    if (m.find()) {
                        return Long.parseLong(m.group(1));
                    }
                }
            }
            String scm = card.getAttribute("data-tlg-scm");
            if (scm != null) {
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("jobId=(\\d+)").matcher(scm);
                if (m.find()) {
                    return Long.parseLong(m.group(1));
                }
            }
        } catch (Exception ignore) {}
        return null;
    }
}
