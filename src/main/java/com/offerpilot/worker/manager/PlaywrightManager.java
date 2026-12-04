package com.offerpilot.worker.manager;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.offerpilot.application.entity.AccountEntity;
import com.offerpilot.application.entity.CookieEntity;
import com.offerpilot.application.service.AccountService;
import com.offerpilot.application.service.CookieService;
import com.microsoft.playwright.*;
import com.microsoft.playwright.options.Cookie;
import com.microsoft.playwright.options.LoadState;
import com.microsoft.playwright.options.ScreenshotScale;
import com.microsoft.playwright.options.ScreenshotType;
import com.microsoft.playwright.options.WaitForSelectorState;
import com.microsoft.playwright.options.WaitUntilState;
import com.offerpilot.worker.browser.ElectronCdpConnection;
import com.offerpilot.worker.panel.PanelDrainer;
import com.offerpilot.worker.panel.PanelQueue;
import com.offerpilot.worker.system.WindowsTaskbarHider;
import com.google.gson.JsonObject;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;
import org.springframework.scheduling.annotation.Scheduled;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Playwright管理器
 * Spring管理的单例Bean，在应用启动时自动初始化Playwright实例
 * 每个平台一个独立的浏览器实例（独立 Playwright 连接 + 独立持久化 profile + 专用线程），
 * 平台之间完全隔离：可以同时投递、互不打断，一个浏览器关掉不影响其他平台。
 */
@Slf4j
@Getter
@Component
@Lazy
public class PlaywrightManager {

    // ------------------------------------------------------------------
    // 每平台独立浏览器会话
    //
    // 历史架构是"一个浏览器 + 4 个标签页 + 一条串行任务队列"：平台间完全串行，
    // 一个平台投递时其他平台只能排队；任何一个平台关掉浏览器（或崩溃）会连带
    // 拖死所有平台。现在每个平台独立一套：
    //   - 独立的 Playwright 实例（独立 driver 连接，互不抢事件）
    //   - 独立的持久化浏览器（browser-data-<platform>，登录态各自落盘）
    //   - 专属单线程 executor（Playwright Java 非线程安全，会话内仍串行）
    // ------------------------------------------------------------------
    private final Map<String, PlatformSession> sessions = new ConcurrentHashMap<>();

    // 兼容视图字段：由对应 PlatformSession 持有，session 重建时同步刷新。
    // 业务代码继续通过这些字段访问页面，改动面最小。
    private volatile Page bossPage;
    private volatile Page liepinPage;
    private volatile Page zhilianPage;

    // 登录状态追踪（平台 -> 是否已登录）
    private final Map<String, Boolean> loginStatus = new ConcurrentHashMap<>();

    // 登录状态监听器
    private final List<Consumer<LoginStatusChange>> loginStatusListeners = new CopyOnWriteArrayList<>();

    // 控制是否暂停对bossPage的后台监控，避免与任务执行并发访问同一页面
    private volatile boolean bossMonitoringPaused = false;
    // 控制是否暂停对liepinPage的后台监控
    private volatile boolean liepinMonitoringPaused = false;

    // 控制是否暂停对zhilianPage的后台监控
    private volatile boolean zhilianMonitoringPaused = false;

    // 各平台上一轮登录探测的时间戳，用于节流（platform -> epochMillis）
    private final Map<String, Long> lastLoginProbeAt = new ConcurrentHashMap<>();

    // 用户最后一次点「登录」的时间戳。窗口期内才做高频探测。
    private final Map<String, Long> loginRequestedAt = new ConcurrentHashMap<>();

    // 默认超时时间（毫秒）
  private static final int DEFAULT_TIMEOUT = 30000;

    /**
     * 任务在多长时间内没有任何进度打点，就判定该平台的 Playwright 线程已卡死（毫秒）。
     * <p>
     * 实测事故：浏览器被关/崩溃后，page.navigate 之类的调用会停在 CDP 连接层不返回，
     * 既不抛异常也不超时；callOnPlaywright 用的是无上限的 Future.get()，
     * 于是投递线程永久挂起、isRunning 一直是 true，界面上就是"任务在跑但一动不动"。
     * 正常的岗位循环里每个岗位都会打一次心跳，3 分钟没有任何心跳只可能是卡住。
     */
    private static final long STALL_TIMEOUT_MS = 240_000L;

    /** 卡死看门狗的扫描周期（毫秒） */
    private static final long WATCHDOG_INTERVAL_MS = 15_000L;

    /** 短任务的等待上限（毫秒）：初始化/登录探测这类操作不该无限等 */
    private static final long SHORT_TASK_TIMEOUT_MS = 120_000L;

    // Playwright调试端口
    private static final int CDP_PORT = 7866;

    // 登录状态探针的超时（毫秒）。探针失败只代表"没看到"，绝不能拖住主流程
    private static final double LOCATOR_PROBE_TIMEOUT = 5000;

    // 登录检测的节流参数。
    // 早期版本是"每 3 秒无条件探测三平台"，而一次探测里可能包含多个 5 秒超时的 locator 探针
    // （猎聘 4 个、智联还有 10 秒的 waitForSelector），单轮最坏耗时远超调度周期 →
    // 探测任务在专属线程上无限堆积，用户点「登录」时的导航/点击排在它们后面，
    // 表现就是页面不停闪、点按钮没反应、"登录很卡"。
    // 现在按平台状态分级：已登录的变化很慢、未登录且没人操作时更慢；
    // 只有用户刚点过「登录」的窗口期才高频探测（为了尽快捕获扫码成功）。
    private static final long LOGIN_PROBE_INTERVAL_LOGGED_IN = 5_000L;
    private static final long LOGIN_PROBE_INTERVAL_IDLE = 20_000L;
    private static final long LOGIN_PROBE_INTERVAL_ACTIVE = 2_000L;
    // 用户点过「登录」后，这段时间内视为"正在扫码"
    private static final long LOGIN_REQUEST_WINDOW = 180_000L;

    // 智联页头探针的超时：等不到就沿用上次结果，不能拖满 10 秒阻塞专属线程
    private static final double ZHILIAN_HEADER_PROBE_TIMEOUT = 2_000;

    // waitForLoadState 的超时（毫秒）。
    // Boss / 智联都是 SPA + WebSocket 长连接（cookie 里就有 ws.zhipin.com），
    // NETWORKIDLE 可能永远等不到。不给超时会直接把线程挂死 —— 而且"卡住"不是异常，
    // 外面包多少层 try/catch 都没用，实测把初始化卡了两分钟以上还在等。
    private static final double LOAD_STATE_TIMEOUT = 10_000;

    // Boss 登录态 Cookie：出现任意一个即视为已登录
    private static final Set<String> BOSS_LOGIN_COOKIES = Set.of("bst", "wt2", "zp_at", "geek_zp_token");

    // 持久化上下文的用户数据目录基目录，每个平台一份：browser-data-<platform>
    private static final Path BROWSER_DATA_BASE = Paths.get(System.getProperty("user.dir"));

    /**
     * 启动用的浏览器通道。
     * <p><b>2026-11-26 改为 Microsoft Edge。</b>原来是硬编码的 {@code "chrome"}，
     * 打开的是本机 Google Chrome。改成 {@code "msedge"} 后走本机 Edge。</p>
     * <p>可用值见 Playwright 的 {@code BrowserType.LaunchPersistentContextOptions#setChannel}：
     * {@code chrome} / {@code msedge} / {@code chrome-beta} / {@code msedge-beta} 等。
     * 传 {@code null} 则退化成 Playwright 自带的 Chromium（无品牌特征，最容易被识别为自动化）。</p>
     */
    private static final String BROWSER_CHANNEL =
            System.getProperty("offerpilot.browser.channel", "msedge");

    /**
     * true = 三个平台页面跑在 Electron 的 WebContentsView 里，Java 经 CDP 接管（默认）；
     * false = 退回老方案：每个平台启动一个屏幕外的独立 Edge 进程。
     *
     * <p>留这个开关是因为重构幅度大：万一某个平台在 Electron 里被风控，改系统属性
     * {@code -Dofferpilot.embedded.pages=false} 就能立刻回退，不用回滚代码。</p>
     */
    private static final boolean USE_EMBEDDED_PAGES =
            Boolean.parseBoolean(System.getProperty("offerpilot.embedded.pages", "true"));


    /**
     * profile 目录名后缀：不同浏览器的 Cookie 加密密钥不同，profile 不能混用，
     * 否则会读到解不开的 Cookie、登录态直接失效，还可能污染原有数据。
     * <p>沿用 {@code browser-data-<platform>} 命名（不带后缀）给 Chrome，保持旧数据原位不动；
     * Edge 用 {@code browser-data-<platform>-edge}，两套互不干扰。</p>
     */
    private static final String PROFILE_DIR_SUFFIX =
            "msedge".equals(BROWSER_CHANNEL) ? "-edge" : "";

    // 旧版共享 profile（browser-data），首次升级时复制出各平台独立 profile 以保留登录态
    private static final Path LEGACY_SHARED_PROFILE = Paths.get(System.getProperty("user.dir"), "browser-data");

    // 平台URL常量
    private static final String BOSS_URL = "https://www.zhipin.com";
    // 初始化时打开的落地页。
    // 不要用首页：实测 navigate("https://www.zhipin.com") 要 60 秒才回来，页面标签一直转圈，
    // 期间任何 evaluate / locator 调用都会无限期阻塞（这两个 API 都没有默认超时），
    // 表现就是启动奇慢、投递卡死、管理页面点按钮没反应。
    // 岗位列表页在同一个浏览器里秒开，用它作为落地页。
    private static final String BOSS_ENTRY_URL = "https://www.zhipin.com/web/geek/jobs";
    private static final String LIEPIN_URL = "https://www.liepin.com";
    private static final String ZHILIAN_URL = "https://www.zhaopin.com";
    private static final String BOSS_DOMAIN = "zhipin.com";
    private static final String LIEPIN_DOMAIN = "liepin.com";
    private static final String ZHILIAN_DOMAIN = "zhaopin.com";

    @Autowired
    private CookieService cookieService;

    @Autowired
    private AccountService accountService;

    // ------------------------------------------------------------------
    // Playwright 按平台调度
    //
    // Playwright Java 不是线程安全的：同一个 Playwright 实例及其创建的所有对象，
    // 都必须在创建它的那个线程上调用。因此每个平台一个专属单线程 executor，
    // 该平台的所有 Playwright 调用收敛到自己的线程上串行执行。
    // 不同平台的 executor 相互独立 —— 这就是"多平台可以同时投递"的基础。
    // ------------------------------------------------------------------
    private static final String PW_THREAD_PREFIX = "playwright-thread-";

    /** 按平台取会话（不存在则创建壳，start 时填充） */
    private PlatformSession session(String platform) {
        return sessions.computeIfAbsent(platform.toLowerCase(), p -> {
            PlatformSession s = new PlatformSession(p);
            syncActiveAccount(s);
            return s;
        });
    }

    /** 让会话的 profile 指向该平台当前激活账号（启动时也要用，避免旧 profile 配新账号 Cookie） */
    private void syncActiveAccount(PlatformSession s) {
        if (accountService == null) {
            return;
        }
        try {
            AccountEntity active = accountService.getActive(s.platform);
            if (active != null) {
                s.accountId = active.getId();
                s.accountProfileDir = active.getProfileDir();
            }
        } catch (Exception e) {
            log.debug("[{}] 读取激活账号失败，沿用默认 profile: {}", s.platform, e.getMessage());
        }
    }

    /**
     * 切换某平台的激活账号：关掉旧浏览器 → 换账号专属 profile → 重启会话 → 注入新账号 Cookie。
     *
     * <p>必须在平台空闲时调用（投递任务、冷却等待期间都不允许切），否则会换掉任务正在用的 Page。
     * 调用方负责这道检查；这里再做一次同步锁保护。</p>
     */
    public void switchAccount(String platform, long accountId) {
        AccountEntity account = accountService.get(accountId);
        if (account == null) {
            throw new IllegalArgumentException("账号不存在: " + accountId);
        }
        if (!account.getPlatform().equalsIgnoreCase(platform)) {
            throw new IllegalArgumentException("账号 " + accountId + " 不属于平台 " + platform);
        }
        PlatformSession s = session(platform);
        synchronized (s) {
            callOnPlaywright(platform, () -> {
                s.disposeQuietly();
                s.accountId = account.getId();
                s.accountProfileDir = account.getProfileDir();
                // 清掉上一个账号的探测节流与登录态，让新账号重新探测一次。
                // 否则旧号的 true 会残留：新号扫码成功时状态没跳变，通知和自动保存都不触发。
                lastLoginProbeAt.remove(platform);
                loginRequestedAt.remove(platform);
                loginStatus.remove(platform);
                s.start();
                refreshPageFields();
                return null;
            }, SHORT_TASK_TIMEOUT_MS);
            runOnPlaywright(platform, () -> setupPlatform(platform));
            accountService.touch(account.getId());
            log.info("[{}] 已切换到账号「{}」(id={}, profile 后缀={})", platform, account.getName(),
                    account.getId(), s.accountProfileDir);
        }
    }

    /** 当前线程是否是某平台的 Playwright 专用线程（嵌套调用就地执行，避免自己等自己死锁） */
    private boolean onPlaywrightThread(String platform) {
        return (PW_THREAD_PREFIX + platform).equals(Thread.currentThread().getName());
    }

    /**
     * 在指定平台的 Playwright 专用线程上执行并等待结果。已经在该线程上时就地执行。
     */
    public <T> T callOnPlaywright(String platform, Callable<T> task) {
        return callOnPlaywright(platform, task, 0L);
    }

    /**
     * 带等待上限的版本。{@code timeoutMs <= 0} 表示不限制（投递长任务用），
     * 由心跳看门狗负责发现"任务卡住"；初始化、登录探测这类短任务应显式给上限。
     */
    public <T> T callOnPlaywright(String platform, Callable<T> task, long timeoutMs) {
        PlatformSession s = session(platform);
        if (onPlaywrightThread(platform)) {
            try {
                return task.call();
            } catch (Exception e) {
                throw toRuntime(e);
            }
        }
        s.queueDepth.incrementAndGet();
        s.lastHeartbeat = System.currentTimeMillis();
        try {
            java.util.concurrent.Future<T> future = s.executor.submit(() -> {
                try {
                    s.lastHeartbeat = System.currentTimeMillis();
                    return task.call();
                } finally {
                    s.queueDepth.decrementAndGet();
                }
            });
            s.currentFuture = future;
            return timeoutMs > 0 ? future.get(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
                    : future.get();
        } catch (java.util.concurrent.CancellationException e) {
            // 看门狗判定卡死并取消了本任务
            throw new RuntimeException("Playwright任务因长时间无进度被中止[" + platform + "]", e);
        } catch (java.util.concurrent.TimeoutException e) {
            s.currentFuture.cancel(true);
            throw new RuntimeException("Playwright任务等待超时[" + platform + "]", e);
        } catch (ExecutionException e) {
            throw toRuntime(e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("等待Playwright任务被中断", e);
        }
    }

    /**
     * 在指定平台的 Playwright 专用线程上执行并等待完成。
     */
    public void runOnPlaywright(String platform, Runnable task) {
        callOnPlaywright(platform, () -> {
            task.run();
            return null;
        });
    }

    /**
     * 给定时监控用：该平台的 Playwright 线程正忙（比如正在投递）时直接跳过这一轮，
     * 不排队、不阻塞调度线程。
     *
     * @return 是否真的提交了任务
     */
    public boolean tryRunOnPlaywright(String platform, Runnable task) {
        PlatformSession s = session(platform);
        if (s.queueDepth.get() > 0) {
            return false;
        }
        s.queueDepth.incrementAndGet();
        s.lastHeartbeat = System.currentTimeMillis();
        s.executor.execute(() -> {
            try {
                s.lastHeartbeat = System.currentTimeMillis();
                task.run();
            } catch (Exception e) {
                log.debug("Playwright后台任务异常[{}]: {}", platform, e.getMessage());
            } finally {
                s.queueDepth.decrementAndGet();
            }
        });
        return true;
    }

    /**
     * 打一次进度心跳。
     * <p>各平台的岗位循环每处理完一个岗位调用一次；看门狗靠它区分"页面慢"和"线程卡死"。
     * 没有心跳就不会有主动恢复 —— 卡死时唯一的出路是重启整个应用。
     */
    public void heartbeat(String platform) {
        PlatformSession s = sessions.get(platform);
        if (s != null) {
            s.lastHeartbeat = System.currentTimeMillis();
        }
    }

    /** 给所有平台打心跳（平台无关的循环里用） */
    public void heartbeat() {
        long now = System.currentTimeMillis();
        for (PlatformSession s : sessions.values()) {
            s.lastHeartbeat = now;
        }
    }

    /**
     * 卡死看门狗：周期性检查"有任务在飞、但很久没有进度打点"的平台。
     * <p>
     * 卡死的典型形态是 Playwright 调用停在 CDP 连接上不返回：既不抛异常也不超时，
     * 业务线程被 Future.get() 永久挂住，界面上任务一直显示"运行中"却没有任何动作。
     * 这里把它识别出来、中止任务，并在后台重建该平台浏览器，让用户不必重启应用。
     */
    @Scheduled(fixedDelay = WATCHDOG_INTERVAL_MS)
    public void stallWatchdog() {
        if (sessions.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        for (PlatformSession s : sessions.values()) {
            try {
                if (s.queueDepth.get() <= 0) {
                    continue;
                }
                long idle = now - s.lastHeartbeat;
                if (idle >= STALL_TIMEOUT_MS) {
                    recoverStalled(s, idle);
                }
            } catch (Exception e) {
                log.debug("[{}] 卡死检查异常: {}", s.platform, e.getMessage());
            }
        }
    }

    /**
     * 中止卡死任务并重建该平台会话。
     * <p>
     * 必须换掉 executor：旧线程停在 CDP 上，提交给它的任何新任务（包括 ensureReady 的重建）
     * 都会永远排队，等于把恢复入口也堵死。旧线程是守护线程，只能遗弃。
     */
    private void recoverStalled(PlatformSession s, long idleMs) {
        synchronized (s) {
            // 双重检查：synchronized 期间可能已被另一轮恢复过
            if (s.queueDepth.get() <= 0) {
                return;
            }
            if (System.currentTimeMillis() - s.lastHeartbeat < STALL_TIMEOUT_MS) {
                return;
            }
            log.error("[{}] Playwright 任务已 {} 秒没有任何进度，判定线程卡死；中止任务并重建该平台浏览器",
                    s.platform, idleMs / 1000);

            java.util.concurrent.Future<?> inFlight = s.currentFuture;
            if (inFlight != null) {
                inFlight.cancel(true);
            }
            ExecutorService stuck = s.executor;
            s.executor = newExecutor(s.platform);
            // 旧任务卡住时 finally 不会执行，queueDepth 会一直停在 >0，必须手动复位
            s.queueDepth.set(0);
            s.lastHeartbeat = System.currentTimeMillis();
            // 标记不可用，业务侧下一次 ensureReady 就不会误判为"还好着"
            s.started = false;
            s.closed = true;
            stuck.shutdownNow();

            // 先把旧对象从会话上摘下来再异步关闭：旧连接的 close() 可能很慢，
            // 若让它和"新会话建立"同时写这几个字段，旧线程收尾时会把新 page 置空。
            Playwright oldPlaywright = s.playwright;
            BrowserContext oldContext = s.context;
            Page oldPage = s.page;
            s.playwright = null;
            s.context = null;
            s.page = null;

            Thread rebuild = new Thread(() -> rebuildAfterStall(s, oldPage, oldContext, oldPlaywright),
                    "playwright-recover-" + s.platform);
            rebuild.setDaemon(true);
            rebuild.start();
        }
    }

    /** 卡死后的重建：关闭旧连接（限时）+ 启动新浏览器 + 重新注入 Cookie/导航 */
    private void rebuildAfterStall(PlatformSession s, Page oldPage, BrowserContext oldContext, Playwright oldPlaywright) {
        try {
            // 卡死状态下 close() 本身也可能不返回，丢到独立线程里限时等；等不到就放弃，别拖住重建
            closeOldQuietly(s.platform, oldPage, oldContext, oldPlaywright);

            callOnPlaywright(s.platform, () -> {
                s.start();
                refreshPageFields();
                return null;
            }, SHORT_TASK_TIMEOUT_MS);

            runOnPlaywright(s.platform, () -> {
                try {
                    setupPlatform(s.platform);
                } catch (Exception e) {
                    log.warn("[{}] 重建后初始化页面失败（不影响后续手动发起任务）: {}", s.platform, e.getMessage());
                }
            });
            log.info("✓ [{}] 卡死后浏览器会话已重建", s.platform);
        } catch (Exception e) {
            log.error("[{}] 卡死后重建浏览器失败：{}。请手动关闭该平台残留的浏览器后重试", s.platform, e.getMessage());
        }
    }

    /** 关闭一组可能已经卡死的 Playwright 对象，最多等 5 秒 */
    private void closeOldQuietly(String platform, Page page, BrowserContext context, Playwright playwright) {
        Thread closer = new Thread(() -> {
            try {
                if (page != null) page.close();
            } catch (Exception ignored) {
            }
            try {
                if (context != null) context.close();
            } catch (Exception ignored) {
            }
            try {
                if (playwright != null) playwright.close();
            } catch (Exception ignored) {
            }
        }, "playwright-dispose-" + platform);
        closer.setDaemon(true);
        closer.start();
        try {
            closer.join(5_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        if (closer.isAlive()) {
            log.warn("[{}] 旧浏览器在 5 秒内未关闭，继续重建（旧进程可能残留；若新浏览器起不来请手动结束残留 Chrome）",
                    platform);
        }
    }

    /**
     * 把持久化 profile 里的"上次崩溃退出"标记改回正常。
     * <p>
     * 应用被强制停止（IDEA 的停止按钮、kill、崩溃）后，Chrome 下次启动会弹
     * "要恢复页面吗？"模态框。这个框会挂起所有 CDP 页面操作 —— 表现为 navigate
     * 永远不返回而且连超时都不触发，整个初始化线程焊死。
     * 除了命令行标志，这里再把 Preferences 里的退出状态直接改掉。
     */
    private void sanitizeProfileExitState(Path userDataDir) {
        Path preferences = userDataDir.resolve("Default").resolve("Preferences");
        if (!Files.isRegularFile(preferences)) {
            return;
        }
        try {
            ObjectMapper mapper = new ObjectMapper();
            JsonNode root = mapper.readTree(preferences.toFile());
            if (!(root instanceof ObjectNode rootNode)) {
                return;
            }
            JsonNode profile = rootNode.get("profile");
            if (!(profile instanceof ObjectNode profileNode)) {
                return;
            }
            String exitType = profileNode.path("exit_type").asText("");
            boolean exitedCleanly = profileNode.path("exited_cleanly").asBoolean(true);
            if ("Normal".equals(exitType) && exitedCleanly) {
                return;
            }
            profileNode.put("exit_type", "Normal");
            profileNode.put("exited_cleanly", true);
            mapper.writeValue(preferences.toFile(), rootNode);
            log.info("已清除浏览器 profile 的崩溃退出标记（原 exit_type={}），避免弹出\"要恢复页面吗？\"", exitType);
        } catch (Exception e) {
            log.warn("清理 profile 退出状态失败（不影响启动）: {}", e.getMessage());
        }
    }

    /** 任意平台会话是否有前台任务在跑（投递、初始化等） */
    public boolean isPlaywrightBusy() {
        return sessions.values().stream().anyMatch(s -> s.queueDepth.get() > 0);
    }

    /** 指定平台的 Playwright 线程是否正忙 */
    public boolean isPlatformBusy(String platform) {
        PlatformSession s = sessions.get(platform);
        return s != null && s.queueDepth.get() > 0;
    }

    private static RuntimeException toRuntime(Throwable throwable) {
        if (throwable instanceof RuntimeException runtimeException) {
            return runtimeException;
        }
        return new RuntimeException(throwable);
    }

    /**
     * 初始化所有平台的独立浏览器会话。各平台在自己的专用线程上并行启动，
     * 互不阻塞；任何一个平台启动失败不影响其他平台。
     */
    public void init() {
        log.info("========================================");
        log.info("  初始化浏览器自动化引擎（每平台独立浏览器）");
        log.info("========================================");
        // 各平台独立启动，互不阻塞
        List<String> platforms = List.of("boss", "liepin", "zhilian");
        List<CompletableFuture<Void>> futures = new ArrayList<>();
        for (String platform : platforms) {
            PlatformSession s = session(platform);
            futures.add(CompletableFuture.runAsync(() -> {
                try {
                    startSession(s);
                } catch (Exception e) {
                    log.error("[{}] 平台初始化失败（不影响其他平台）: {}", platform, e.getMessage());
                }
            }));
        }
        CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
        log.info("✓ 浏览器自动化引擎初始化完成（各平台独立启动）");
        log.info("========================================");
    }

    /**
     * 在平台自己的线程上启动会话并执行该平台的初始化（Cookie 注入、导航、登录检测）。
     */
    private void startSession(PlatformSession s) {
        // 显式上限：浏览器启动属于短任务，等超过 2 分钟说明连接或启动已经卡住，
        // 不能让它把调用方（初始化线程 / 前端请求）一起拖死
        callOnPlaywright(s.platform, () -> {
            if (s.started && !s.closed) {
                return null;
            }
            // 关闭失效的旧对象，重新拉起
            s.disposeQuietly();
            s.start();
            // 更新兼容视图字段（业务代码仍直接引用 bossPage 等）
            refreshPageFields();
            return null;
        }, SHORT_TASK_TIMEOUT_MS);
        // 平台 setup（Cookie/导航/监控）跑在平台线程上
        runOnPlaywright(s.platform, () -> setupPlatform(s.platform));
    }

    private void refreshPageFields() {
        PlatformSession boss = sessions.get("boss");
        PlatformSession liepin = sessions.get("liepin");
        PlatformSession zhilian = sessions.get("zhilian");
        if (boss != null) bossPage = boss.page;
        if (liepin != null) liepinPage = liepin.page;
        if (zhilian != null) zhilianPage = zhilian.page;
    }

    private void setupPlatform(String platform) {
        switch (platform) {
            case "boss" -> setupBossPlatform();
            case "liepin" -> setupLiepinPlatform();
            case "zhilian" -> setupZhilianPlatform();
            default -> log.warn("未知平台: {}", platform);
        }
    }

    /** 每平台一个专属单线程执行器（卡死恢复时会整体替换） */
    private static ExecutorService newExecutor(String platform) {
        return Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, PW_THREAD_PREFIX + platform);
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * 每平台独立浏览器会话：Playwright + 持久化 context + 唯一业务 Page + 专属线程。
     */
    private class PlatformSession {
        final String platform;
        /** 当前会话绑定的账号；null 表示尚未解析（启动时 syncActiveAccount 会填） */
        volatile Long accountId;
        /** 账号专属 profile 目录后缀；空串表示沿用旧的平台级 profile */
        volatile String accountProfileDir = "";
        Playwright playwright;
        BrowserContext context;
        Page page;
        volatile boolean started = false;
        volatile boolean closed = false;
        final AtomicInteger queueDepth = new AtomicInteger();
        /**
         * 专属单线程执行器。卡死恢复时需要整体换掉：
         * 旧线程已经停在 CDP 连接上，任何提交给它的新任务都永远排不上队，
         * 连 ensureReady 的重建都会一起挂住，所以只能换一个新的线程。
         */
        volatile ExecutorService executor;
        /** 当前在飞的任务（看门狗取消用） */
        volatile java.util.concurrent.Future<?> currentFuture;
        /** 最后一次进度打点时间：看门狗据此判断任务是否已经卡住 */
        volatile long lastHeartbeat = System.currentTimeMillis();

        PlatformSession(String platform) {
            this.platform = platform;
            this.executor = newExecutor(platform);
        }

        Path userDataDir() {
            String accountSuffix = accountProfileDir == null ? "" : accountProfileDir;
            return BROWSER_DATA_BASE.resolve("browser-data-" + platform + accountSuffix + PROFILE_DIR_SUFFIX);
        }

        /**
         * 从 Electron 进程认领平台页面。
         *
         * <p>页面由 Electron 创建并渲染，Java 只通过 CDP 拿到 Page 句柄。
         * 关键区别：不能 close 任何 page（那是用户正在看的窗口），也不能 newPage
         * （会多出一个无人显示的标签页）；只是在已存在的页面里按域名找到自己的那一个。</p>
         */
        private void startFromElectron() {
            log.info("[{}] 从 Electron 内嵌页面认领（CDP: {}）...", platform,
                    ElectronCdpConnection.CDP_ENDPOINT);
            // 驱动必须先初始化，否则 connectOverCDP 会退回官方 driver，反检测失效
            if (System.getProperty("playwright.cli.dir") == null) {
                Path driverDir = locatePatchrightDriver();
                if (driverDir != null) {
                    System.setProperty("playwright.cli.dir", driverDir.toString());
                } else {
                    log.warn("未找到 patchright driver，Electron 内嵌页的反检测能力会下降");
                }
            }
            Map<String, String> driverEnv = new HashMap<>();
            if (System.getProperty("playwright.cli.dir") != null && System.getenv("PLAYWRIGHT_NODEJS_PATH") == null) {
                String nodePath = locateNodeExecutable();
                if (nodePath != null) {
                    // patchright driver 目录里没有 node，必须显式告诉 Playwright 用哪个
                    driverEnv.put("PLAYWRIGHT_NODEJS_PATH", nodePath);
                }
            }

            Browser browser = ElectronCdpConnection.connect(driverEnv);
            context = browser.contexts().isEmpty() ? null : browser.contexts().get(0);
            if (context == null) {
                throw new IllegalStateException("Electron CDP 没有可用 context（窗口还没创建？）");
            }

            // 页面此时停在带标记的空白页，Java 注入 Cookie 后由 setupPlatform 导航到目标站
            page = ElectronCdpConnection.findPage(platform);
            page.setDefaultTimeout(DEFAULT_TIMEOUT);
            started = true;
            closed = false;

            log.info("✓ [{}] 已认领 Electron 内嵌页面: {}", platform, probeUrl(page));
        }

        void start() {
            if (USE_EMBEDDED_PAGES) {
                startFromElectron();
                return;
            }
            log.info("[{}] 正在启动独立浏览器（通道: {}）...", platform, BROWSER_CHANNEL);
            playwright = createPlaywright();
            sanitizeProfileExitState(userDataDir());
            Path dir = userDataDir();
            // 首次升级迁移：旧版是 4 平台共享 browser-data，拆分后每个平台复制一份，
            // 登录态全部保留（缓存目录大小无价值，不复制）。
            // 账号专属 profile 绝不能复制旧共享 profile —— 那会把别的账号 Cookie 带进来。
            if (accountProfileDir == null || accountProfileDir.isBlank()) {
                migrateLegacyProfileIfNeeded(dir);
            }
            try {
                context = launchWithChannel(dir);
            } catch (Exception e) {
                // 配置的通道在本机没装（比如设了 msedge 但只有 Chrome）：
                // 直接崩掉会让三个平台全部起不来，这里退到本机真实 Chrome，最后再退到自带 Chromium。
                log.warn("[{}] 用通道 {} 启动失败（{}），尝试回退到 chrome", platform, BROWSER_CHANNEL, firstLine(e));
                try {
                    context = launchWithChannel(dir, "chrome");
                    log.info("[{}] 已回退到本机 Chrome 启动", platform);
                } catch (Exception e2) {
                    log.warn("[{}] Chrome 也启动失败（{}），回退到 Playwright 自带 Chromium",
                            platform, firstLine(e2));
                    context = launchWithChannel(dir, null);
                }
            }
            started = true;
            closed = false;
            context.onClose(closedArg -> {
                closed = true;
                log.warn("[{}] 检测到浏览器已关闭，该平台下次操作会自动重新初始化", platform);
            });

            // 持久化上下文自带的启动标签页不能复用（会无限转圈挂死），新建业务页后关掉
            List<Page> startupPages = new ArrayList<>(context.pages());
            page = context.newPage();
            page.setDefaultTimeout(DEFAULT_TIMEOUT);
            for (Page startup : startupPages) {
                try {
                    startup.close();
                } catch (Exception e) {
                    log.debug("[{}] 关闭启动空白页失败（忽略）: {}", platform, e.getMessage());
                }
            }
            log.info("✓ [{}] 浏览器已启动（独立 profile: {}）", platform, dir);

            // 屏幕外归屏幕外，Windows 还是会画任务栏图标；这里先抹一次，
            // 后面的定时巡检负责兜住"窗口稍后才创建"和崩溃重建的新进程
            int hidden = WindowsTaskbarHider.hide();
            if (hidden > 0) {
                log.info("[{}] 启动后已隐藏 {} 个浏览器窗口的任务栏图标", platform, hidden);
            }
        }

        /** 用默认通道启动 */
        private BrowserContext launchWithChannel(Path dir) {
            return launchWithChannel(dir, BROWSER_CHANNEL);
        }

        /**
         * 以指定通道启动持久化上下文。
         *
         * <p><b>窗口默认落在屏幕外。</b>三个平台各开一个浏览器窗口，平铺在桌面上会挡住用户
         * 正在做的事；客户端内嵌了画面（截图 + 输入转发），所以真实窗口不需要出现在眼前。
         * 用负坐标而不是 headless：headless 的渲染特征、UA、窗口属性都和真实浏览器不同，
         * Patchright 好不容易抹平的反检测痕迹会被抹掉，账号更容易被判成机器。</p>
         *
         * <p>这两个开关是画面能用的前提：Chromium 会把"不可见窗口"降频甚至停止渲染，
         * 屏幕外的窗口会被当成 occluded，截图就会一直是旧帧。
         * {@code CalculateNativeWinOcclusion} 必须显式关掉。</p>
         *
         * @param channel 浏览器通道；{@code null} 表示用 Playwright 自带 Chromium
         */
        private BrowserContext launchWithChannel(Path dir, String channel) {
            BrowserType.LaunchPersistentContextOptions options =
                    new BrowserType.LaunchPersistentContextOptions()
                            .setHeadless(false)
                            .setSlowMo(50)
                            .setViewportSize(null)
                            .setChromiumSandbox(true)
                            .setArgs(List.of(
                                    // 屏幕外定位 + 固定尺寸（不再 --start-maximized：最大化会覆盖位置）
                                    "--window-position=" + PANEL_OFFSCREEN_X + "," + PANEL_OFFSCREEN_Y,
                                    "--window-size=" + PANEL_WINDOW_WIDTH + "," + PANEL_WINDOW_HEIGHT,
                                    // 屏幕外窗口别被判定为"不可见"而停止渲染，否则内嵌画面是静止的
                                    "--disable-backgrounding-occluded-windows",
                                    "--disable-renderer-backgrounding",
                                    "--disable-features=CalculateNativeWinOcclusion",
                                    "--test-type",
                                    "--disable-session-crashed-bubble",
                                    "--hide-crash-restore-bubble",
                                    "--no-first-run",
                                    "--no-default-browser-check",
                                    // TUN 模式下这两项对流量走向无效（规则见 Clash 侧），
                                    // 但能保证浏览器自身不读系统代理，避免和用户的代理软件打架
                                    "--no-proxy-server",
                                    "--proxy-bypass-list=*",
                                    "--disable-blink-features=AutomationControlled"
                            ));
            if (channel != null && !channel.isBlank()) {
                options.setChannel(channel);
            }
            BrowserContext context = playwright.chromium().launchPersistentContext(dir, options);
            logWindowBounds(context);
            return context;
        }

        /**
         * 启动后打一行窗口坐标。
         *
         * <p>为什么要专门探一次：{@code --window-position} 是"请求"，Windows 在某些情况下会
         * 把窗口拉回可见区域（多显示器、DPI 缩放、显卡驱动重排）。这一行日志是唯一能证明
         * 窗口确实待在屏幕外的证据——否则用户看到三个浏览器弹出来才发现参数没生效。</p>
         */
        private void logWindowBounds(BrowserContext context) {
            Page any = context.pages().isEmpty() ? null : context.pages().get(0);
            if (any == null) {
                return;
            }
            CDPSession cdp = null;
            try {
                cdp = context.newCDPSession(any);
                JsonObject info = cdp.send("Browser.getWindowForTarget");
                if (info.has("bounds")) {
                    JsonObject b = info.getAsJsonObject("bounds");
                    log.info("[{}] 浏览器窗口位置 left={} top={} {}x{}", platform,
                            b.has("left") ? b.get("left").getAsInt() : 0,
                            b.has("top") ? b.get("top").getAsInt() : 0,
                            b.has("width") ? b.get("width").getAsInt() : 0,
                            b.has("height") ? b.get("height").getAsInt() : 0);
                }
            } catch (Exception e) {
                log.debug("[{}] 读取窗口坐标失败（忽略）: {}", platform, e.getMessage());
            } finally {
                if (cdp != null) {
                    try {
                        cdp.detach();
                    } catch (Exception ignore) {
                        // 已断开
                    }
                }
            }
        }

        void disposeQuietly() {
            try {
                if (page != null) page.close();
            } catch (Exception ignored) {
            }
            try {
                if (context != null) context.close();
            } catch (Exception ignored) {
            }
            try {
                if (playwright != null) playwright.close();
            } catch (Exception ignored) {
            }
            page = null;
            context = null;
            playwright = null;
            started = false;
            closed = true;
        }
    }

    /** 异常信息取第一行（Playwright 的多行 stack 塞进日志会很难读） */
    private static String firstLine(Throwable e) {
        if (e == null) {
            return "null";
        }
        String msg = e.getMessage();
        if (msg == null || msg.isBlank()) {
            return e.getClass().getSimpleName();
        }
        int idx = msg.indexOf('\n');
        return idx > 0 ? msg.substring(0, idx).trim() : msg.trim();
    }

    /**
     * 首次拆分多浏览器时，把旧共享 profile 复制一份给该平台，保留登录态。
     * 目标目录已存在（说明之前已迁移过或已独立使用）则跳过。
     */
    private void migrateLegacyProfileIfNeeded(Path targetDir) {
        if (Files.exists(targetDir) || !Files.isDirectory(LEGACY_SHARED_PROFILE)) {
            return;
        }
        log.info("[{}] 首次多浏览器拆分：从旧共享 profile 复制登录态到 {}", targetDir.getFileName(), targetDir);
        try {
            copyTree(LEGACY_SHARED_PROFILE, targetDir, 0);
            log.info("✓ [{}] profile 迁移完成", targetDir.getFileName());
        } catch (Exception e) {
            log.warn("[{}] profile 迁移失败（将以全新 profile 启动，需重新登录）: {}", targetDir.getFileName(), e.getMessage());
        }
    }

    /** 递归复制目录，跳过缓存类目录（Cache/Code Cache/GPUCache 等，体积大且无登录态价值）。深度防爆。 */
    private void copyTree(Path source, Path target, int depth) throws Exception {
        if (depth > 8) return;
        Files.createDirectories(target);
        try (var stream = Files.newDirectoryStream(source)) {
            for (Path entry : stream) {
                String name = entry.getFileName().toString();
                if (name.contains("Cache") || name.equals("Blob Storage") || name.startsWith(".")) {
                    continue;
                }
                Path dest = target.resolve(name);
                if (Files.isDirectory(entry)) {
                    copyTree(entry, dest, depth + 1);
                } else {
                    Files.copy(entry, dest);
                }
            }
        }
    }

    /**
     * 创建 Playwright 实例，并把 driver 指向 patchright。
     * <p>
     * 不能只靠 gradle bootRun 传 -Dplaywright.cli.dir —— 从 IDEA 直接跑 main() 时不走那套配置，
     * 会静默退回官方 driver-bundle，反检测全部失效。所以这里自己找一遍，
     * 保证不管用什么方式启动，跑的都是 patchright。
     */
    private Playwright createPlaywright() {
        if (System.getProperty("playwright.cli.dir") == null) {
            Path driverDir = locatePatchrightDriver();
            if (driverDir != null) {
                System.setProperty("playwright.cli.dir", driverDir.toString());
            } else {
                log.warn("未找到 patchright driver，将退回官方 driver-bundle（反检测能力大幅下降）。"
                        + "请先执行: gradlew installPatchrightDriver");
            }
        }

        Map<String, String> env = new HashMap<>();
        // patchright driver 目录里没有 node，得用本机的
        if (System.getProperty("playwright.cli.dir") != null && System.getenv("PLAYWRIGHT_NODEJS_PATH") == null) {
            String nodePath = locateNodeExecutable();
            if (nodePath != null) {
                env.put("PLAYWRIGHT_NODEJS_PATH", nodePath);
                log.info("使用本机 node: {}", nodePath);
            } else {
                log.warn("PATH 里没找到 node，patchright driver 可能起不来，请先安装 Node.js");
            }
        }

        return env.isEmpty()
                ? Playwright.create()
                : Playwright.create(new Playwright.CreateOptions().setEnv(env));
    }

    /**
     * 找 patchright driver 目录，判定标准是里面有 package/cli.js。
     */
    private Path locatePatchrightDriver() {
        Path projectDir = Paths.get(System.getProperty("user.dir"));
        List<Path> candidates = List.of(
                projectDir.resolve("build").resolve("patchright-driver"),
                projectDir.resolve("patchright-driver"),
                // 从子目录启动时往上找一级
                projectDir.getParent() == null ? projectDir
                        : projectDir.getParent().resolve("build").resolve("patchright-driver"));
        for (Path candidate : candidates) {
            if (Files.isRegularFile(candidate.resolve("package").resolve("cli.js"))) {
                return candidate.toAbsolutePath();
            }
        }
        return null;
    }

    /**
     * 从 PATH 里找 node 可执行文件。
     */
    private String locateNodeExecutable() {
        boolean windows = System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("windows");
        String exe = windows ? "node.exe" : "node";
        String path = System.getenv("PATH");
        if (path == null) {
            return null;
        }
        for (String entry : path.split(java.io.File.pathSeparator)) {
            if (entry == null || entry.isBlank()) {
                continue;
            }
            try {
                Path candidate = Paths.get(entry.trim()).resolve(exe);
                if (Files.isRegularFile(candidate)) {
                    return candidate.toAbsolutePath().toString();
                }
            } catch (Exception ignore) {
                // PATH 里可能有非法路径，跳过
            }
        }
        return null;
    }

    /**
     * driver 来源说明，仅用于启动日志，方便确认到底跑的是不是 patchright。
     */
    private String describeDriver() {
        String cliDir = System.getProperty("playwright.cli.dir");
        if (cliDir == null || cliDir.isBlank()) {
            return "官方 driver-bundle（没找到 patchright，反检测能力下降）";
        }
        return "patchright @ " + cliDir;
    }

    /**
     * 设置Boss直聘平台（加载Cookie、导航、监控）
     */
    private void setupBossPlatform() {
        log.info("开始初始化Boss直聘平台...");
        // 尝试从数据库加载Boss平台Cookie到上下文
        try {
            CookieEntity cookieEntity = cookieService.getCookieByPlatform("boss");
            if (cookieEntity != null && cookieEntity.getCookieValue() != null && !cookieEntity.getCookieValue().isBlank()) {
                String cookieStr = cookieEntity.getCookieValue();
                List<Cookie> cookies = filterCookiesByDomain(parseCookiesFromString(cookieStr), BOSS_DOMAIN);

                if (!cookies.isEmpty()) {
                    session("boss").context.addCookies(cookies);
                    log.info("已从数据库加载Boss Cookie并注入浏览器上下文，共 {} 条", cookies.size());
                } else {
                    log.warn("解析Cookie失败，未能加载任何Cookie");
                }
            } else {
                log.info("数据库未找到Boss Cookie或值为空，跳过Cookie注入");
            }
        } catch (Exception e) {
            log.warn("从数据库加载Boss Cookie失败: {}", e.getMessage());
        }

        // 导航到Boss直聘首页（带重试机制）
        int maxRetries = 3;
        boolean navigateSuccess = false;
        for (int attempt = 1; attempt <= maxRetries; attempt++) {
            try {
                bossPage.navigate(BOSS_ENTRY_URL, new Page.NavigateOptions()
                        .setTimeout(60000)
                        .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
                navigateSuccess = true;
                break;
            } catch (Exception e) {
                // Playwright在并发导航时可能抛出 "Object doesn't exist" 异常，但页面实际已加载
                boolean pageAccessible = false;
                try {
                    String url = bossPage.url();
                    pageAccessible = url != null && url.contains("zhipin.com");
                } catch (Exception ignored) {
                }

                if (pageAccessible) {
                    navigateSuccess = true;
                    break;
                }

                if (attempt < maxRetries) {
                    try {
                        Thread.sleep(2000);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        }

        if (!navigateSuccess) {
            log.warn("Boss直聘页面导航失败");
        }

        try {
            // 等待页面网络空闲，确保头部导航渲染完成
            try {
                bossPage.waitForLoadState(LoadState.NETWORKIDLE, new Page.WaitForLoadStateOptions().setTimeout(LOAD_STATE_TIMEOUT));
            } catch (Exception e) {
                log.debug("等待Boss页面网络空闲失败: {}", e.getMessage());
            }

            // 初始化阶段不主动跳转登录页，仅在导航后设置状态
            // 参考猎聘实现：加载Cookie并导航后，由业务侧决定是否触发后续登录流程
        } catch (Exception e) {
            log.warn("Boss直聘页面导航失败: {}", e.getMessage());
        }
        // 初始化登录状态并通知（如果有SSE连接会立即推送）
        setLoginStatus("boss", checkIfLoggedIn());
        // 设置登录状态监控
        setupLoginMonitoring(bossPage);
    }

    /**
     * 检查Boss是否已登录
     */
    private boolean checkIfLoggedIn() {
        // 最可靠的信号是登录态 Cookie：不受页面渲染、跳转、加载速度影响。
        // DOM 探测（头像、登录入口）只作兜底 —— 页面一慢就会误判成未登录，
        // 而 /api/boss/start 是拿这个结果做准入的，误判会直接导致"请先登录"。
        try {
            for (Cookie cookie : session("boss").context.cookies(BOSS_URL)) {
                if (BOSS_LOGIN_COOKIES.contains(cookie.name)
                        && cookie.value != null && !cookie.value.isBlank()) {
                    return true;
                }
            }
        } catch (Exception ignored) {}

        // 更稳健的登录判断：优先检测用户头像/昵称是否可见；备用检测登录入口是否可见且包含“登录”文本
        try {
            Locator userLabel = bossPage.locator("li.nav-figure span.label-text").first();
            if (isVisibleQuick(userLabel)) {
                return true;
            }
        } catch (Exception ignored) {}

        try {
            // 有些版本仅展示头像入口，无 label-text
            Locator navFigure = bossPage.locator("li.nav-figure").first();
            if (isVisibleQuick(navFigure)) {
                return true;
            }
        } catch (Exception ignored) {}

        try {
            // 未登录时通常有“登录/注册”入口或按钮容器
            Locator loginAnchor = bossPage.locator("li.nav-sign a, .btns").first();
            if (isVisibleQuick(loginAnchor)) {
                String text = loginAnchor.textContent(new Locator.TextContentOptions().setTimeout(LOCATOR_PROBE_TIMEOUT));
                if (text != null && text.contains("登录")) {
                    return false;
                }
            }
        } catch (Exception ignored) {}

        // 无法明确检测到登录特征时，保守返回未登录
        return false;
    }

    /**
     * 带超时的可见性探测。
     * <p>
     * 不能直接用 Locator.isVisible()：Boss 首页会连续做客户端跳转，
     * 期间 frame 反复重建，这个调用会一直等下去（实测把初始化线程焊死了 2 分钟以上都不返回）。
     * 登录检测只是个探针，等不到就当作"没看到"，绝不能阻塞主流程。
     */
    private boolean isVisibleQuick(Locator locator) {
        try {
            return locator.isVisible(new Locator.IsVisibleOptions().setTimeout(LOCATOR_PROBE_TIMEOUT));
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 立即判断元素是否可见（不带等待超时）。
     * <p>
     * {@link #isVisibleQuick(Locator)} 走的是 5 秒超时的探针，几个串联起来会明显拖慢
     * 被 2 秒周期调度的登录探测；这里只读当前状态，问一次就返回，用于"页头挂着哪个入口"这类即时快照。
     */
    private boolean isVisibleNow(Locator locator) {
        try {
            Locator first = locator.first();
            return first.count() > 0 && first.isVisible();
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 设置登录状态监控
     *
     * @param page 页面实例
     */
    private void setupLoginMonitoring(Page page) {
        // 监听页面导航事件，检测URL变化
        page.onFrameNavigated(frame -> {
            if (frame == page.mainFrame()) {
                // 事件回调是在别的调用"进行中"被派发的，此时再去调 Playwright 属于重入，
                // 会打断正在进行的导航。所以除了暂停标志，还要避开前台任务运行期。
                if (!bossMonitoringPaused && !isPlatformBusy("boss")) {
                    // 服从节流，避免站内软跳转把探测次数放大
                    if (shouldProbeLogin("boss")) {
                        checkLoginStatus(page, "boss");
                    }
                }
            }
        });

        log.info("{}平台登录状态监控已启用", "boss");
    }

    /**
     * 设置猎聘平台（加载Cookie、导航、监控）
     */
    private void setupLiepinPlatform() {
        log.info("开始初始化猎聘平台...");

        // 尝试从数据库加载猎聘平台Cookie到上下文
        try {
            CookieEntity cookieEntity = cookieService.getCookieByPlatform("liepin");
            if (cookieEntity != null && cookieEntity.getCookieValue() != null && !cookieEntity.getCookieValue().isBlank()) {
                String cookieStr = cookieEntity.getCookieValue();
                List<Cookie> cookies = filterCookiesByDomain(parseCookiesFromString(cookieStr), LIEPIN_DOMAIN);

                if (!cookies.isEmpty()) {
                    session("liepin").context.addCookies(cookies);
                    log.info("已从数据库加载猎聘 Cookie并注入浏览器上下文，共 {} 条", cookies.size());
                } else {
                    log.warn("解析猎聘Cookie失败，未能加载任何Cookie");
                }
            } else {
                log.info("数据库未找到猎聘Cookie或值为空，跳过Cookie注入");
            }
        } catch (Exception e) {
            log.warn("从数据库加载猎聘Cookie失败: {}", e.getMessage());
        }

        // 导航到猎聘首页（带重试机制）
        int maxRetries = 3;
        boolean navigateSuccess = false;
        for (int attempt = 1; attempt <= maxRetries; attempt++) {
            try {
                liepinPage.navigate(LIEPIN_URL, new Page.NavigateOptions()
                        .setTimeout(60000)
                        .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
                navigateSuccess = true;
                break;
            } catch (Exception e) {
                // Playwright在并发导航时可能抛出 "Object doesn't exist" 异常，但页面实际已加载
                boolean pageAccessible = false;
                try {
                    String url = liepinPage.url();
                    pageAccessible = url != null && url.contains("liepin.com");
                } catch (Exception ignored) {
                }

                if (pageAccessible) {
                    navigateSuccess = true;
                    break;
                }

                if (attempt < maxRetries) {
                    try {
                        Thread.sleep(2000);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        }

        if (!navigateSuccess) {
            log.warn("猎聘页面导航失败");
        }

        // 等待页面网络空闲，确保头部导航渲染完成
        try {
            liepinPage.waitForLoadState(LoadState.NETWORKIDLE, new Page.WaitForLoadStateOptions().setTimeout(LOAD_STATE_TIMEOUT));
        } catch (Exception e) {
            log.debug("等待猎聘页面网络空闲失败: {}", e.getMessage());
        }

        // 初始化登录状态并通知（如果有SSE连接会立即推送）
        setLoginStatus("liepin", checkIfLiepinLoggedIn());
        // 设置登录状态监控
        setupLiepinLoginMonitoring(liepinPage);
    }

    /**
     * 检查猎聘是否已登录
     * 已登录：能找到用户头像 <img class="header-quick-menu-user-photo" ...>
     * 未登录：能找到 <span id="header-quick-menu-login">登录/注册</span>
     * <p>
     * 注意：本方法必须是**纯只读探测**，不允许 navigate / click。
     * 它被 {@code @Scheduled} 的登录监控高频调用（早期是每 3 秒一次），
     * 一旦在这里做导航，页面就会被反复刷新 —— 用户看到的现象就是"登录很卡、页面一直闪"。
     * 登录引导只在用户显式点「登录」时由 {@link #triggerLiepinLogin()} 执行一次。
     */
    private boolean checkIfLiepinLoggedIn() {
        try {
            // 先检查“登录/注册”入口是否可见，若可见则明确未登录
            try {
                Locator loginEntry = liepinPage.locator(
                    "#header-quick-menu-login, a[href*='login'], a[data-key='login'], button[data-key='login'], text=/登录|注册/").first();
                if (isVisibleQuick(loginEntry)) {
                    log.debug("猎聘登录检测：登录入口可见，判定未登录");
                    return false;
                }
            } catch (Exception ignored) {}

            // 再检查已登录特征：用户信息容器或用户头像是否存在（无需强制可见）
            try {
                if (liepinPage.locator("#header-quick-menu-user-info").count() > 0) {
                    log.debug("猎聘登录检测：存在用户信息容器，判定已登录");
                    return true;
                }
            } catch (Exception ignored) {}

            try {
                if (liepinPage.locator("img.header-quick-menu-user-photo, .header-quick-menu-user-photo").count() > 0) {
                    log.debug("猎聘登录检测：存在用户头像元素，判定已登录");
                    return true;
                }
            } catch (Exception ignored) {}

            // 登录弹窗打开时页头的"登录/注册"入口会被遮挡，此时必须判未登录，
            // 否则会走下面的兜底逻辑误判成已登录（用户点了登录还是显示已登录）。
            try {
                Locator scanLogin = liepinPage.locator("text=扫码登录").first();
                if (isVisibleQuick(scanLogin)) {
                    log.debug("猎聘登录检测：检测到登录弹窗，判定为未登录");
                    return false;
                }
            } catch (Exception ignored) {}
            try {
                Locator smsLogin = liepinPage.locator("text=验证码登录").first();
                if (isVisibleQuick(smsLogin)) {
                    log.debug("猎聘登录检测：检测到验证码登录弹窗，判定为未登录");
                    return false;
                }
            } catch (Exception ignored) {}

            // 兜底：若不存在登录入口且也未找到明确已登录特征，按已登录处理。
            // 但必须有前置条件：页面确实渲染出来了。否则"空白页 / 加载中 / 报错页"
            // 同样找不到登录入口 → 被误判成已登录，状态在两次探测之间来回跳，
            // 前端就看到登录态闪烁。用页头容器是否渲染作为"页面有效"的判据。
            try {
                boolean loginEntryExists = liepinPage.locator("#header-quick-menu-login, a[href*='login']").count() > 0;
                boolean headerRendered = liepinPage.locator(
                        "#header-quick-menu-user-info, .header-quick-menu, header, .header").count() > 0;
                if (!loginEntryExists) {
                    if (headerRendered) {
                        log.debug("猎聘登录检测：页头已渲染且无登录入口，兜底判定为已登录");
                        return true;
                    }
                    // 页面还没渲染好：既不能说已登录，也不该翻转已有状态
                    Boolean prev = loginStatus.get("liepin");
                    log.debug("猎聘登录检测：页头未渲染，沿用上次判定({})", prev);
                    return Boolean.TRUE.equals(prev);
                }
            } catch (Exception ignored) {}

            // 默认未登录
            log.debug("猎聘登录检测：未匹配到明确特征，判定未登录");
            return false;
        } catch (Exception e) {
            log.debug("猎聘登录检测异常: {}", e.getMessage());
            return false;
        }
    }

    /**
     * 设置猎聘登录状态监控
     *
     * @param page 页面实例
     */
    private void setupLiepinLoginMonitoring(Page page) {
        // 监听页面导航事件，检测URL变化
        page.onFrameNavigated(frame -> {
            if (frame == page.mainFrame()) {
                // 事件回调里再调 Playwright 属于重入，会打断前台任务正在进行的导航
                if (!liepinMonitoringPaused && !isPlatformBusy("liepin")) {
                    // 必须服从节流：猎聘首页会持续做站内软跳转，一次加载能触发多次 frameNavigated，
                    // 不加限制就等于"每跳转一次就全量探测一次"，把专属线程占满。
                    if (shouldProbeLogin("liepin")) {
                        checkLiepinLoginStatus(page);
                    }
                }
            }
        });

        log.info("猎聘平台登录状态监控已启用");
    }

    /**
     * 设置智联招聘平台（加载Cookie、导航、监控）
     */
    private void setupZhilianPlatform() {
        log.info("开始初始化智联招聘平台...");

        // 尝试从数据库加载智联招聘平台Cookie到上下文
        try {
            CookieEntity cookieEntity = cookieService.getCookieByPlatform("zhilian");
            if (cookieEntity != null && cookieEntity.getCookieValue() != null && !cookieEntity.getCookieValue().isBlank()) {
                String cookieStr = cookieEntity.getCookieValue();
                List<Cookie> cookies = filterCookiesByDomain(parseCookiesFromString(cookieStr), ZHILIAN_DOMAIN);

                if (!cookies.isEmpty()) {
                    session("zhilian").context.addCookies(cookies);
                    log.info("已从数据库加载智联招聘 Cookie并注入浏览器上下文，共 {} 条", cookies.size());
                } else {
                    log.warn("解析智联招聘Cookie失败，未能加载任何Cookie");
                }
            } else {
                log.info("数据库未找到智联招聘Cookie或值为空，跳过Cookie注入");
            }
        } catch (Exception e) {
            log.warn("从数据库加载智联招聘Cookie失败: {}", e.getMessage());
        }

        // 导航到智联招聘首页（带重试机制）
        int maxRetries = 3;
        boolean navigateSuccess = false;
        for (int attempt = 1; attempt <= maxRetries; attempt++) {
            try {
                zhilianPage.navigate(ZHILIAN_URL, new Page.NavigateOptions()
                        .setTimeout(60000)
                        .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
                navigateSuccess = true;
                break;
            } catch (Exception e) {
                // Playwright在并发导航时可能抛出 "Object doesn't exist" 异常，但页面实际已加载
                boolean pageAccessible = false;
                try {
                    String url = zhilianPage.url();
                    pageAccessible = url != null && url.contains("zhaopin.com");
                } catch (Exception ignored) {
                }

                if (pageAccessible) {
                    navigateSuccess = true;
                    break;
                }

                if (attempt < maxRetries) {
                    try {
                        Thread.sleep(2000);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        }

        if (!navigateSuccess) {
            log.warn("智联招聘页面导航失败");
        }

        // 等待页面加载完成
        try {
            zhilianPage.waitForLoadState(LoadState.NETWORKIDLE, new Page.WaitForLoadStateOptions().setTimeout(LOAD_STATE_TIMEOUT));
        } catch (Exception e) {
            log.debug("等待智联页面网络空闲失败: {}", e.getMessage());
        }

        // 初始化登录状态并通知（如果有SSE连接会立即推送）
        setLoginStatus("zhilian", checkIfZhilianLoggedIn());
        // 设置登录状态监控
        setupZhilianLoginMonitoring(zhilianPage);
    }

    /**
     * 检查智联招聘是否已登录
     * 未登录时只在首次检测时引导用户到登录页
     */
    private boolean checkIfZhilianLoggedIn() {
        try {
            if (zhilianPage == null) {
                return false;
            }

            // 前置守卫：页面必须确实停在智联站点、且不在登录页。
            // 原逻辑是"页面上找不到登录按钮就算已登录"，一旦页面是空白页、加载失败或停在
            // passport 登录页，同样找不到按钮 → 被判成已登录，退出登录后状态又立刻翻回去。
            // 这里先把这些情况直接判为未登录，避免误报。
            String pageUrl = null;
            try {
                pageUrl = zhilianPage.url();
            } catch (Exception ignore) {
            }
            if (pageUrl == null
                    || !pageUrl.contains("zhaopin.com")
                    || pageUrl.contains("passport.zhaopin.com")) {
                log.debug("智联招聘：页面不在站点首页(当前URL={})，判定为未登录", pageUrl);
                return false;
            }

            // 刚导航完时 header 还没渲染，这时查不到登录按钮会被误判成"已登录"。
            // 原实现是 waitForSelector 等 10 秒；本方法被后台监控高频调用，未登录时每轮跑满 10 秒
            // → 专属线程被占死，用户点「登录」的导航只能排队，表现为"登录很卡"。
            // 这里缩短到 2 秒：足够覆盖 header 正常渲染，等不到再走下面的判断。
            //
            // 【关键】探针必须等"页头骨架"，绝不能等"未登录入口"。
            // 旧版等的是 a.home-header__c-no-login / text=登录/注册 —— 这两个元素只在**未登录**时存在，
            // 扫码一旦成功它们必然消失，探针必然超时 → headerReady=false → 直接沿用上一次判定(false)，
            // 于是"已登录"永远判不出来：页面明明登上去了，界面还是未登录，Cookie 也从不落库。
            // 这就是"智联登录无效"的根因。骨架元素与登录态无关，登录与否都在。
            boolean headerReady = false;
            try {
                zhilianPage.waitForSelector(".home-header__right, header.home-header",
                        new Page.WaitForSelectorOptions()
                                .setState(WaitForSelectorState.VISIBLE)
                                .setTimeout(ZHILIAN_HEADER_PROBE_TIMEOUT));
                headerReady = true;
            } catch (Exception ignore) {
            }
            if (!headerReady) {
                // 登录成功后站点有时会把页面停在个人中心子站（i.zhaopin.com / c.zhaopin.com），
                // 子站页头结构跟首页不同，骨架探针会等不到 —— 这种情况直接按已登录处理，
                // 否则扫码成功后状态永远翻不上去。
                if (pageUrl.contains("i.zhaopin.com") || pageUrl.contains("c.zhaopin.com")) {
                    log.debug("智联招聘：当前在个人中心子站({})，判定为已登录", pageUrl);
                    return true;
                }
                // 页头确实没渲染出来：既不能据此说已登录（会误报），也不能据此说未登录（会闪状态）。
                // 维持上一次的判定结果，避免状态抖动。
                Boolean prev = loginStatus.get("zhilian");
                log.debug("智联招聘：页头未在超时内渲染，沿用上次判定({})", prev);
                return Boolean.TRUE.equals(prev);
            }

            // 未登录只有一个可靠标志：页头仍然挂着"登录/注册"入口（必须可见，隐藏的不算）。
            // 注意不能用 count()>0 判：该节点在 DOM 里可能被 v-show 隐藏。
            boolean loginButtonExists = isVisibleNow(zhilianPage.locator("a.home-header__c-no-login"))
                    || isVisibleNow(zhilianPage.locator(".home-header__right >> text=登录/注册"));

            // 如果存在登录按钮，说明未登录。
            // 这里必须保持**纯只读**：早期版本会在这里 navigate 到 passport 登录页并点击二维码，
            // 而本方法被后台监控高频调用 → 页面被反复重定向刷新，表现为"登录很卡"。
            // 登录引导已移到 {@link #triggerZhilianLogin()}，只在用户点「登录」时执行一次。
            if (loginButtonExists) {
                return false;
            }

            // 走到这里说明页头已经渲染、且没有可见的「登录/注册」入口 → 已登录。
            // （登录后页头右侧会换成用户名/头像，未登录入口节点被移除或隐藏）
            log.debug("智联招聘：页头未见『登录/注册』入口，判定为已登录");
            return true;
        } catch (Exception e) {
            log.warn("智联招聘：检查登录状态异常: {}", e.getMessage());
            return false;
        }
    }

    /**
     * 设置智联招聘登录状态监控
     *
     * @param page 页面实例
     */
    private void setupZhilianLoginMonitoring(Page page) {
        // 监听页面导航事件，检测URL变化
        page.onFrameNavigated(frame -> {
            if (frame == page.mainFrame()) {
                if (!zhilianMonitoringPaused && !isPlatformBusy("zhilian")) {
                    // 服从节流：智联每次探测最坏要占专属线程 2 秒，站内软跳转不可不加限制
                    if (shouldProbeLogin("zhilian")) {
                        checkZhilianLoginStatus(page);
                    }
                }
            }
        });

        log.info("智联招聘平台登录状态监控已启用");
    }

    /**
     * 检查智联招聘登录状态
     *
     * @param page 页面实例
     */
    private void checkZhilianLoginStatus(Page page) {
        try {
            boolean isLoggedIn = checkIfZhilianLoggedIn();
            Boolean previousStatus = loginStatus.get("zhilian");
            if (isLoggedIn) {
                if (previousStatus == null || !previousStatus) {
                    onZhilianLoginSuccess();
                }
                // 已登录就自动落库：覆盖扫码登录、Cookie 续期、切号后状态未跳变等场景
                autoSaveCookiesIfChanged("zhilian");
            }
        } catch (Exception e) {
            // 忽略检查过程中的异常，避免影响正常流程
            log.debug("检查智联招聘平台登录状态时发生异常: {}", e.getMessage());
        }
    }

    /**
     * 主动触发智联招聘登录：点击二维码入口并等待登录成功跳转
     */
    public void triggerZhilianLogin() {
        try {
            // 浏览器被手动关掉后 ensureReady 会重新拉起；不做这一步，后面 navigate 会直接 TargetClosedError，
            // 表现为"点了登录按钮没有任何反应"。
            ensureReady("zhilian");
            if (zhilianPage == null) {
                throw new IllegalStateException("智联招聘页面未初始化");
            }
            // 打标：接下来一段时间内允许高频探测，尽快捕获扫码成功
            markLoginRequested("zhilian");

            // 导航到智联首页，确保DOM就绪
            zhilianPage.navigate(ZHILIAN_URL, new Page.NavigateOptions()
                    .setTimeout(60000)
                    .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));

            // 如果看到未登录入口，尝试打开二维码登录面板
            Locator noLoginAnchor = zhilianPage.locator("a.home-header__c-no-login").first();
            if (isVisibleQuick(noLoginAnchor)) {
                // 点页头「登录/注册」，让站点自己弹出登录面板
                try {
                    noLoginAnchor.click(new Locator.ClickOptions().setTimeout(10_000));
                    log.info("已点击智联「登录/注册」入口");
                } catch (Exception e) {
                    log.debug("点击智联登录入口失败: {}", e.getMessage());
                }
                // 等登录面板渲染，给站点一点时间
                try {
                    zhilianPage.waitForSelector(
                            "div.passport-login, #J_loginWrap, div[class*='qrcode'], img[src*='qrcode'], div.zppp-panel-normal-bar__img",
                            new Page.WaitForSelectorOptions().setTimeout(15_000));
                } catch (Exception ignored) {
                }
                // 默认可能是短信/密码登录，尽量切到二维码
                Locator qrToggle = zhilianPage.locator("div.zppp-panel-normal-bar__img").first();
                if (isVisibleQuick(qrToggle)) {
                    try {
                        qrToggle.click(new Locator.ClickOptions().setTimeout(5_000));
                        log.info("已切换到智联二维码登录，等待用户扫码...");
                    } catch (Exception e) {
                        log.debug("切换智联二维码登录失败（不影响手动扫码）: {}", e.getMessage());
                    }
                } else {
                    log.info("智联登录面板已打开（未找到二维码切换按钮），请在浏览器窗口里扫码");
                }
            } else {
                log.info("未检测到未登录入口，可能已登录或在其他页面");
            }

            // 登录成功后由后台监控（发现 i.zhaopin.com 或页头变化）自动保存 Cookie 并推送状态，
            // 这里不再长阻塞等待，避免占住 Playwright 线程与其他任务并发冲突。
        } catch (Exception e) {
            log.error("触发智联登录流程失败: {}", e.getMessage(), e);
            throw new RuntimeException("触发智联登录流程失败", e);
        }
    }

    /**
     * 触发猎聘登录：打开猎聘首页并点击"登录/注册"入口，剩下的交给用户扫码。
     * 猎聘的登录是弹窗式的，没有独立的登录 URL，所以只能点入口。
     */
    public void triggerLiepinLogin() {
        try {
            // 同上：浏览器被关闭后先重建，避免点登录没反应
            ensureReady("liepin");
            if (liepinPage == null) {
                throw new IllegalStateException("猎聘页面未初始化");
            }
            // 打标：接下来一段时间内允许高频探测，尽快捕获扫码成功
            markLoginRequested("liepin");
            liepinPage.navigate("https://www.liepin.com/", new Page.NavigateOptions()
                    .setTimeout(60000)
                    .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
            try {
                Thread.sleep(2500);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }

            Locator entry = liepinPage.locator("text=登录/注册").first();
            if (entry.count() > 0 && isVisibleQuick(entry)) {
                entry.click(new Locator.ClickOptions().setTimeout(10000));
                log.info("已点击猎聘「登录/注册」入口，请在浏览器弹窗里扫码");
            } else {
                log.warn("未找到猎聘「登录/注册」入口，请在浏览器窗口里手动点右上角登录");
            }

            // 弹窗默认可能是验证码登录，尽量切到二维码。
            // 这段原先写在 checkIfLiepinLoggedIn() 里，导致后台监控每 3 秒点一次页面；
            // 现在只在用户显式点「登录」时执行一次。
            try {
                Thread.sleep(800);
                Locator qrSwitch = liepinPage.locator(".switch-type-mask-img-box").first();
                if (isVisibleQuick(qrSwitch)) {
                    qrSwitch.click(new Locator.ClickOptions().setTimeout(5000));
                    log.info("已切换到猎聘二维码登录，等待用户扫码...");
                } else {
                    // 兼容新版页面：图片资源名包含 qrcode-btn，需要点其父级按钮
                    Locator qrImg = liepinPage.locator("img[src*='qrcode-btn']").first();
                    if (qrImg.count() > 0 && isVisibleQuick(qrImg)) {
                        try {
                            qrImg.click(new Locator.ClickOptions().setTimeout(5000));
                        } catch (Exception ignored) {
                            Locator parentBtn = qrImg.locator("xpath=ancestor::button[1]").first();
                            if (parentBtn.count() > 0 && isVisibleQuick(parentBtn)) {
                                parentBtn.click(new Locator.ClickOptions().setTimeout(5000));
                            }
                        }
                        log.info("已通过二维码按钮切换到猎聘扫码登录");
                    }
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                log.debug("猎聘二维码切换失败（不影响扫码）: {}", e.getMessage());
            }
        } catch (Exception e) {
            log.error("触发猎聘登录失败: {}", e.getMessage(), e);
            throw new RuntimeException("触发猎聘登录失败", e);
        }
    }

    /**
     * 标记"用户刚点过登录"，让后台监控进入高频探测窗口
     */
    private void markLoginRequested(String platform) {
        loginRequestedAt.put(platform, System.currentTimeMillis());
        // 同时告诉客户端"这个平台需要人扫码了"：浏览器在屏幕外，不弹画面窗口用户就无从下手
        panelAttentionAt.put(platform, System.currentTimeMillis());
    }

    /**
     * 判断该平台是否处于"用户刚点过登录"的高频探测窗口内
     */
    private boolean inLoginRequestWindow(String platform) {
        Long at = loginRequestedAt.get(platform);
        if (at == null) {
            return false;
        }
        return System.currentTimeMillis() - at < LOGIN_REQUEST_WINDOW;
    }

    /**
     * 登录探测节流：按平台当前状态决定本轮是否真的去探测。
     * <p>
     * 分级策略：
     * <ul>
     *   <li>用户刚点过「登录」→ 2 秒一次（尽快捕获扫码成功）</li>
     *   <li>已登录 → 5 秒一次（变化很慢，且主要靠导航事件触发）</li>
     *   <li>未登录且没人操作 → 20 秒一次（此时探测没有信息量，只会白占线程）</li>
     * </ul>
     */
    private boolean shouldProbeLogin(String platform) {
        long now = System.currentTimeMillis();
        Boolean loggedIn = loginStatus.get(platform);
        long interval;
        if (inLoginRequestWindow(platform)) {
            interval = LOGIN_PROBE_INTERVAL_ACTIVE;
        } else if (Boolean.TRUE.equals(loggedIn)) {
            interval = LOGIN_PROBE_INTERVAL_LOGGED_IN;
        } else {
            interval = LOGIN_PROBE_INTERVAL_IDLE;
        }
        Long last = lastLoginProbeAt.get(platform);
        if (last != null && now - last < interval) {
            return false;
        }
        lastLoginProbeAt.put(platform, now);
        return true;
    }

    /**
     * 触发Boss直聘登录：打开Boss登录页并尽量切换到二维码扫码，剩下的交给用户扫码。
     * Boss 登录页是独立 URL（/web/user/?ka=header-login），默认可能是短信登录，需要点"APP扫码登录"切换。
     */
    public void triggerBossLogin() {
        try {
            // 同上：浏览器被关闭后先重建，避免点登录没反应
            ensureReady("boss");
            if (bossPage == null) {
                throw new IllegalStateException("Boss页面未初始化");
            }
            // 打标：接下来一段时间内允许高频探测，尽快捕获扫码成功
            markLoginRequested("boss");

            bossPage.navigate(BOSS_URL + "/web/user/?ka=header-login", new Page.NavigateOptions()
                    .setTimeout(60000)
                    .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
            try {
                Thread.sleep(1500);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }

            // 尝试切换到二维码登录（默认可能是短信/密码登录），多级选择器兜底
            boolean switched = false;
            try {
                Locator qrSwitch = bossPage.locator(".btn-sign-switch.ewm-switch").first();
                if (isVisibleQuick(qrSwitch)) {
                    qrSwitch.click();
                    switched = true;
                }
            } catch (Exception ignored) {}
            if (!switched) {
                try {
                    Locator tip = bossPage.getByText("APP扫码登录").first();
                    if (isVisibleQuick(tip)) {
                        tip.click();
                        switched = true;
                    }
                } catch (Exception ignored) {}
            }
            if (!switched) {
                try {
                    Locator legacy = bossPage.locator("li.sign-switch-tip").first();
                    if (isVisibleQuick(legacy)) {
                        legacy.click();
                        switched = true;
                    }
                } catch (Exception ignored) {}
            }
            log.info(switched
                    ? "已点击 Boss 登录入口并切换到扫码登录，请在浏览器窗口扫码"
                    : "已打开 Boss 登录页（未找到二维码切换按钮，请在浏览器手动切换），请扫码登录");

            // 注意：这里不能阻塞等待扫码结果（如 waitForSelector 头像 120s）。
            // 长阻塞会在外部线程占用 Playwright 连接，与其他线程的投递任务 navigate 并发冲突，
            // 曾导致猎聘投递任务第一次 page.navigate 就抛 "Object doesn't exist: request@..." 直接失败。
            // 登录成功的检测交给后台登录监控：它发现头像出现后会自动 setLoginStatus + 保存 Cookie + SSE 通知前端。
        } catch (Exception e) {
            log.error("触发Boss登录失败: {}", e.getMessage(), e);
            throw new RuntimeException("触发Boss登录失败", e);
        }
    }

    /**
     * 智联招聘登录成功回调
     */
    private void onZhilianLoginSuccess() {
        log.info("智联招聘平台登录成功");

        // 更新登录状态并通知
        setLoginStatus("zhilian", true);

        // 登录成功时保存 Cookie 到数据库
        saveZhilianCookiesToDatabase("自动保存");
    }

    /**
     * 保存智联招聘Cookie到数据库
     *
     * @param remark 备注信息
     */
    private void saveZhilianCookiesToDatabase(String remark) {
        try {
            List<com.microsoft.playwright.options.Cookie> cookies = filterCookiesByDomain(session("zhilian").context.cookies(), ZHILIAN_DOMAIN);
            // 使用ObjectMapper序列化为JSON字符串
            String cookieJson = new ObjectMapper().writeValueAsString(cookies);
            boolean result = cookieService.saveOrUpdateCookie("zhilian", cookieJson, remark);
            if (result) {
                log.info("保存智联招聘Cookie成功，共 {} 条，remark={}", cookies.size(), remark);
            }
        } catch (Exception e) {
            log.warn("保存智联招聘Cookie失败: {}", e.getMessage());
        }
    }

    /**
     * 主动保存智联招聘Cookie到数据库（用于调试/验证）
     */
    public void saveZhilianCookiesToDb(String remark) {
        saveZhilianCookiesToDatabase(remark);
    }

    /**
     * 登录态自动落库：每次登录探测确认已登录时调用。
     *
     * <p>为什么不再只在「未登录→已登录」跳变时保存：切账号后内存里的 loginStatus 可能还是
     * 上一个账号的 true，新号扫码成功时状态没变化，旧逻辑就跳过保存了；另外 Cookie 续期
     * （站点刷新 token）也会让库里的登录态过期，而状态一直是 true。改为每次确认已登录都
     * 比对一次，内容变了才写库，既覆盖上述场景，又不会每轮探测都写 SQLite。</p>
     *
     * <p>本方法在平台专用线程上调用（登录探测回调里），可以直接读 context 的 Cookie。</p>
     */
    private void autoSaveCookiesIfChanged(String platform) {
        try {
            String domain = switch (platform) {
                case "boss" -> BOSS_DOMAIN;
                case "liepin" -> LIEPIN_DOMAIN;
                case "zhilian" -> ZHILIAN_DOMAIN;
                default -> null;
            };
            if (domain == null) {
                return;
            }
            PlatformSession s = sessions.get(platform);
            if (s == null || s.context == null) {
                return;
            }
            String cookieJson = new ObjectMapper().writeValueAsString(
                    filterCookiesByDomain(s.context.cookies(), domain));
            AccountEntity active = accountService.getActive(platform);
            if (active == null || cookieJson.equals(active.getCookieValue())) {
                return;
            }
            if (accountService.saveCookie(platform, cookieJson, "自动保存")) {
                log.info("[{}] 登录态已自动保存（账号：{}）", platform, active.getName());
            }
        } catch (Exception e) {
            log.debug("[{}] 自动保存登录态失败（不影响投递）: {}", platform, e.getMessage());
        }
    }

    /**
     * 统一按平台保存 Cookie 到数据库
     *
     * @param platform 平台标识（boss/liepin/zhilian）
     * @param remark   备注
     */
    public void saveCookiesToDb(String platform, String remark) {
        switch (platform) {
            case "boss" -> saveBossCookiesToDatabase(remark);
            case "liepin" -> saveLiepinCookiesToDatabase(remark);
            case "zhilian" -> saveZhilianCookiesToDatabase(remark);
            default -> throw new IllegalArgumentException("Unsupported platform: " + platform);
        }
    }

    /**
     * 清理智联招聘上下文中的Cookie
     */
    public void clearZhilianCookies() {
        // 必须在平台专用线程上操作 Playwright（同 clearBossCookies 的说明）
        callOnPlaywright("zhilian", () -> {
            PlatformSession s = sessions.get("zhilian");
            if (s == null || !s.started || s.closed || s.context == null) {
                // 浏览器未运行：清 profile 持久化 Cookie，否则下次启动自动恢复登录态
                deleteProfileCookieFiles("zhilian");
                return null;
            }
            // 独立浏览器直接全清，不会影响其他平台
            try {
                s.context.clearCookies();
                log.info("已清理智联招聘浏览器上下文Cookie");
            } catch (Exception e) {
                log.warn("[zhilian] 清理上下文Cookie失败（浏览器可能已关闭）: {}", e.getMessage());
                return null;
            }

            // 清完 cookie 把页面拉回首页：否则页面仍停在登录后的个人中心，
            // 登录监控会立刻把状态判回"已登录"。
            if (zhilianPage != null) {
                try {
                    zhilianPage.navigate("https://www.zhaopin.com",
                            new Page.NavigateOptions()
                                    .setTimeout(30000)
                                    .setWaitUntil(WaitUntilState.NETWORKIDLE));
                    // 等登录入口渲染出来，避免监控线程在页面空白期又判成"已登录"
                    try {
                        zhilianPage.waitForSelector("a.home-header__c-no-login",
                                new Page.WaitForSelectorOptions().setTimeout(10000));
                    } catch (Exception ignore) {
                    }
                    log.info("已退出登录并把智联页面刷新回首页");
                } catch (Exception ne) {
                    log.warn("退出登录后刷新智联首页失败: {}", ne.getMessage());
                }
            }
            return null;
        });
    }

    /**
     * 暂停智联招聘页面的后台登录监控（避免与业务流程并发操作页面）
     */
    public void pauseZhilianMonitoring() {
        zhilianMonitoringPaused = true;
        log.debug("智联招聘登录监控已暂停");
    }

    /**
     * 恢复智联招聘页面的后台登录监控
     */
    public void resumeZhilianMonitoring() {
        zhilianMonitoringPaused = false;
        log.debug("智联招聘登录监控已恢复");
    }

    /**
     * 检查猎聘登录状态
     *
     * @param page 页面实例
     */
    private void checkLiepinLoginStatus(Page page) {
        try {
            boolean isLoggedIn = checkIfLiepinLoggedIn();
            Boolean previousStatus = loginStatus.get("liepin");
            if (isLoggedIn) {
                if (previousStatus == null || !previousStatus) {
                    onLiepinLoginSuccess();
                }
                // 已登录就自动落库：覆盖扫码登录、Cookie 续期、切号后状态未跳变等场景
                autoSaveCookiesIfChanged("liepin");
            }
        } catch (Exception e) {
            // 忽略检查过程中的异常，避免影响正常流程
            log.debug("检查猎聘平台登录状态时发生异常: {}", e.getMessage());
        }
    }

    /**
     * 猎聘登录成功回调
     */
    private void onLiepinLoginSuccess() {
        log.info("猎聘平台登录成功");

        // 更新登录状态并通知
        setLoginStatus("liepin", true);

        // 登录成功时保存 Cookie 到数据库
        saveLiepinCookiesToDatabase("自动保存");
    }

    /**
     * 保存猎聘Cookie到数据库
     *
     * @param remark 备注信息
     */
    private void saveLiepinCookiesToDatabase(String remark) {
        try {
            List<com.microsoft.playwright.options.Cookie> cookies = filterCookiesByDomain(session("liepin").context.cookies(), LIEPIN_DOMAIN);
            // 使用ObjectMapper序列化为JSON字符串
            String cookieJson = new ObjectMapper().writeValueAsString(cookies);
            boolean result = cookieService.saveOrUpdateCookie("liepin", cookieJson, remark);
            if (result) {
                log.info("保存猎聘Cookie成功，共 {} 条，remark={}", cookies.size(), remark);
            }
        } catch (Exception e) {
            log.warn("保存猎聘Cookie失败: {}", e.getMessage());
        }
    }

    /**
     * 主动保存猎聘Cookie到数据库（用于调试/验证）
     */
    public void saveLiepinCookiesToDb(String remark) {
        saveLiepinCookiesToDatabase(remark);
    }

    /**
     * 清理猎聘上下文中的Cookie
     */
    public void clearLiepinCookies() {
        // 必须在平台专用线程上操作 Playwright（同 clearBossCookies 的说明）
        callOnPlaywright("liepin", () -> {
            PlatformSession s = sessions.get("liepin");
            if (s != null && s.started && !s.closed && s.context != null) {
                try {
                    s.context.clearCookies();
                    log.info("已清理猎聘浏览器上下文中的所有Cookie");
                } catch (Exception e) {
                    log.warn("[liepin] 清理上下文Cookie失败（浏览器可能已关闭）: {}", e.getMessage());
                    return null;
                }
                // 清完 cookie 把页面拉回首页：否则页面 DOM 仍停留在登录后状态（用户头像还在），
                // 3 秒内的登录监控会立刻把状态判回"已登录"，表现为"退出没反应"
                if (liepinPage != null) {
                    try {
                        liepinPage.navigate(LIEPIN_URL, new Page.NavigateOptions()
                                .setTimeout(30000)
                                .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
                        log.info("已退出登录并把猎聘页面刷新回首页");
                    } catch (Exception ne) {
                        log.warn("退出登录后刷新猎聘首页失败: {}", ne.getMessage());
                    }
                }
            } else {
                deleteProfileCookieFiles("liepin");
            }
            return null;
        });
    }

    /**
     * 暂停猎聘页面的后台登录监控（避免与业务流程并发操作页面）
     */
    public void pauseLiepinMonitoring() {
        liepinMonitoringPaused = true;
        log.debug("猎聘登录监控已暂停");
    }

    /**
     * 恢复猎聘页面的后台登录监控
     */
    public void resumeLiepinMonitoring() {
        liepinMonitoringPaused = false;
        log.debug("猎聘登录监控已恢复");
    }

    /**
     * 检查登录状态
     *
     * @param page     页面实例
     * @param platform 平台名称
     */
    private void checkLoginStatus(Page page, String platform) {
        try {
            boolean isLoggedIn = false;
            if (platform.equals("boss")) {
                // 统一复用更稳健的Boss登录判断逻辑
                isLoggedIn = checkIfLoggedIn();
            }
            Boolean previousStatus = loginStatus.get(platform);
            if (isLoggedIn) {
                if (previousStatus == null || !previousStatus) {
                    onLoginSuccess(platform);
                }
                // 已登录就自动落库：覆盖扫码登录、Cookie 续期、切号后状态未跳变等场景
                autoSaveCookiesIfChanged(platform);
            }
        } catch (Exception e) {
            // 忽略检查过程中的异常，避免影响正常流程
            log.debug("检查{}平台登录状态时发生异常: {}", platform, e.getMessage());
        }
    }

    /**
     * 登录成功回调
     *
     * @param platform 平台名称
     */
    private void onLoginSuccess(String platform) {
        log.info("{}平台登录成功", platform);

        // 更新登录状态并通知（统一使用setLoginStatus方法）
        setLoginStatus(platform, true);

        // 登录成功时保存 Cookie 到数据库（仅 boss 平台）
        if ("boss".equals(platform)) {
            saveBossCookiesToDatabase("自动保存");
        }
    }

    /**
     * 统一的Boss Cookie保存方法（使用JSON序列化）
     *
     * @param remark 备注信息
     */
    private void saveBossCookiesToDatabase(String remark) {
        try {
            List<com.microsoft.playwright.options.Cookie> cookies = filterCookiesByDomain(session("boss").context.cookies(), BOSS_DOMAIN);
            // 使用ObjectMapper序列化为JSON字符串
            String cookieJson = new ObjectMapper().writeValueAsString(cookies);
            boolean result = cookieService.saveOrUpdateCookie("boss", cookieJson, remark);
            if (result) {
                log.info("保存Boss Cookie成功，共 {} 条，remark={}", cookies.size(), remark);
            }
        } catch (Exception e) {
            log.warn("保存Boss Cookie失败: {}", e.getMessage());
        }
    }

    /**
     * 主动保存 Boss Cookie 到数据库（用于调试/验证）
     */
    public void saveBossCookiesToDb(String remark) {
        saveBossCookiesToDatabase(remark);
    }

    /**
     * 清理Boss上下文中的Cookie
     * 用于退出登录时清除浏览器上下文中的所有Cookie
     */
    public void clearBossCookies() {
        // 必须在平台专用线程上操作 Playwright（http-nio 线程直接调会和投递任务竞争连接，
        // 表现为退出登录接口挂死、前端点了没反应）
        callOnPlaywright("boss", () -> {
            PlatformSession s = sessions.get("boss");
            if (s != null && s.started && !s.closed && s.context != null) {
                try {
                    s.context.clearCookies();
                    log.info("已清理Boss浏览器上下文中的所有Cookie");
                } catch (Exception e) {
                    log.warn("[boss] 清理上下文Cookie失败（浏览器可能已关闭）: {}", e.getMessage());
                    return null;
                }
                // 同猎聘：拉回登录页，避免登录监控按残留 DOM 立刻判回"已登录"
                if (bossPage != null) {
                    try {
                        bossPage.navigate(BOSS_URL + "/web/user/?ka=header-login", new Page.NavigateOptions()
                                .setTimeout(30000)
                                .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
                        log.info("已退出登录并把Boss页面切回登录页");
                    } catch (Exception ne) {
                        log.warn("退出登录后刷新Boss登录页失败: {}", ne.getMessage());
                    }
                }
            } else {
                // 浏览器未运行：清 profile 持久化 Cookie，否则下次启动自动恢复登录态
                deleteProfileCookieFiles("boss");
            }
            return null;
        });
    }

    /**
     * 定时检查登录状态
     * <p>
     * 调度周期从这里统一触发，但**是否真正探测**由 {@link #shouldProbeLogin(String)} 按平台分级决定：
     * 用户刚点过「登录」→ 2 秒一次；已登录 → 5 秒一次；未登录且空闲 → 20 秒一次。
     * <p>
     * 早期实现是三平台每 3 秒无条件全量探测，而单轮探测最坏耗时（多个 5 秒超时的 locator 探针 +
     * 智联 10 秒的 waitForSelector）远超 3 秒，任务在专属线程上不断堆积，
     * 用户点「登录」触发的导航只能排在队尾 → 表现为"登录很卡、页面一直刷新"。
     */
    /**
     * 定时补一次任务栏样式。
     *
     * <p>启动那一下未必能抓到窗口：Chromium 有时在 launchPersistentContext 返回之后才把
     * 顶层窗口挂出来；登录时新开标签页、浏览器崩溃重建进程也会带来新窗口。10 秒巡检一次，
     * 没变化就不写日志，不会刷屏。</p>
     */
    @Scheduled(fixedDelay = 10_000L)
    public void scheduledTaskbarHide() {
        if (!System.getProperty("os.name", "").toLowerCase().contains("win")) {
            return;
        }
        try {
            int hidden = WindowsTaskbarHider.hide();
            if (hidden > 0) {
                log.info("补齐 {} 个浏览器窗口的任务栏样式", hidden);
            }
        } catch (Exception e) {
            log.debug("隐藏任务栏图标失败（忽略）: {}", e.getMessage());
        }
    }

    @Scheduled(fixedDelay = 2000)
    public void scheduledLoginCheck() {
        if (sessions.isEmpty()) {
            return;
        }
        // 每个平台在各自专用线程上检测；该平台线程正忙（例如正在投递）就跳过这一轮，
        // 不会打断投递流程里正在进行的导航，也不会影响其他平台
        if (liepinPage != null && !liepinMonitoringPaused && shouldProbeLogin("liepin")) {
            tryRunOnPlaywright("liepin", () -> {
                try { checkLiepinLoginStatus(liepinPage); } catch (Exception e) { log.debug("猎聘登录检测异常: {}", e.getMessage()); }
            });
        }
        if (bossPage != null && !bossMonitoringPaused && shouldProbeLogin("boss")) {
            tryRunOnPlaywright("boss", () -> {
                try { checkLoginStatus(bossPage, "boss"); } catch (Exception e) { log.debug("Boss登录检测异常: {}", e.getMessage()); }
            });
        }
        if (zhilianPage != null && !zhilianMonitoringPaused && shouldProbeLogin("zhilian")) {
            tryRunOnPlaywright("zhilian", () -> {
                try { checkZhilianLoginStatus(zhilianPage); } catch (Exception e) { log.debug("智联登录检测异常: {}", e.getMessage()); }
            });
        }
    }

    /**
     * 暂停Boss页面的后台登录监控（避免与业务流程并发操作页面）
     */
    public void pauseBossMonitoring() {
        bossMonitoringPaused = true;
        log.debug("Boss登录监控已暂停");
    }

    /**
     * 恢复Boss页面的后台登录监控
     */
    public void resumeBossMonitoring() {
        bossMonitoringPaused = false;
        log.debug("Boss登录监控已恢复");
    }

    /**
     * 关闭所有平台的独立浏览器会话
     * 在Spring容器销毁前自动执行
     */
    @PreDestroy
    public void destroy() {
        log.info("开始关闭Playwright管理器（共 {} 个平台会话）...", sessions.size());
        for (PlatformSession s : sessions.values()) {
            try {
                s.disposeQuietly();
                s.executor.shutdownNow();
                log.info("[{}] 会话已关闭", s.platform);
            } catch (Exception e) {
                log.error("[{}] 关闭会话时发生错误: {}", s.platform, e.getMessage());
            }
        }
        sessions.clear();
        log.info("Playwright管理器关闭完成！");
    }

    /**
     * 检查任一平台会话是否已初始化（兼容旧调用语义：有可用浏览器即视为已初始化）
     */
    public boolean isInitialized() {
        // 与 isInitialized(platform) 保持一致：必须真的有一页活着，
        // 不能只看对象引用非空（详见带参版本的注释）
        return sessions.values().stream().anyMatch(s -> {
            if (!s.started || s.closed || s.page == null) {
                return false;
            }
            try {
                return !s.page.isClosed();
            } catch (Exception e) {
                return false;
            }
        });
    }

    /**
     * 删除浏览器 profile 里持久化的 Cookie 数据库文件（浏览器未运行时才能删）。
     * <p>
     * 每平台是独立持久化浏览器，Cookie 落盘在 profile 里：如果浏览器关闭状态下点退出登录，
     * 只清数据库 Cookie 记录是不够的 —— 下次启动浏览器 profile 会自动恢复登录态，
     * 登录监控立刻判回"已登录"，退出等于白退。必须把文件也删掉。
     */
    private void deleteProfileCookieFiles(String platform) {
        PlatformSession s = sessions.get(platform);
        if (s == null) {
            return;
        }
        Path dir = s.userDataDir();
        // 新版 Chrome 在 Default/Network/Cookies，旧版在 Default/Cookies
        for (Path cookieFile : List.of(dir.resolve("Default").resolve("Network").resolve("Cookies"),
                                       dir.resolve("Default").resolve("Cookies"))) {
            try {
                if (Files.isRegularFile(cookieFile)) {
                    Files.delete(cookieFile);
                    log.info("[{}] 已删除 profile 持久化Cookie文件: {}", platform, cookieFile);
                }
            } catch (Exception e) {
                log.warn("[{}] 删除 profile Cookie文件失败（可能浏览器仍在运行）: {}", platform, e.getMessage());
            }
        }
    }

    /** 在指定平台的浏览器里新开一个临时探测页（诊断用，调用方负责关闭） */
    public Page newProbePage(String platform) {
        PlatformSession s = sessions.get(platform);
        if (s == null || s.context == null) {
            throw new IllegalStateException("[" + platform + "] 浏览器上下文未初始化");
        }
        return s.context.newPage();
    }

    /**
     * 把某个已经存在的标签页"扶正"为该平台的业务页。
     *
     * <p><b>为什么需要它（2026-11-28）：</b>猎聘触发风控后，用户在验证页里做完短信验证，
     * 猎聘会<b>新开</b>一个 {@code liepin.com/zhaopin/} 标签，而原来那张
     * {@code safe.liepin.com} 的验证页标签<b>不会自动关闭</b>。业务代码手里的 {@code page}
     * 指向的是残留的验证页 —— 于是"验证已通过"永远检测不到，即便检测到了，
     * 后续的导航、翻页、点卡片也全部落在风控页上，等于继续停在原地。</p>
     *
     * <p>这里把 session 的业务页换成用户实际打开的那张正常页。注意三件事：</p>
     * <ul>
     *   <li>必须在 Playwright 专用线程上执行（Playwright Java 非线程安全）；</li>
     *   <li>要同时刷新 {@code liepinPage} 等兼容视图字段，否则后台登录监控看的还是旧页；</li>
     *   <li>不关闭旧页 —— 那是猎聘的验证页，用户可能还要在上面点"返回"，我们无权处置。</li>
     * </ul>
     *
     * @return true 表示已接管成功
     */
    public boolean adoptPage(String platform, Page page) {
        if (page == null) {
            return false;
        }
        PlatformSession s = session(platform);
        if (s == null || s.context == null) {
            return false;
        }
        try {
            return Boolean.TRUE.equals(callOnPlaywright(platform, () -> {
                try {
                    if (page.isClosed()) {
                        return false;
                    }
                    if (page.context() != s.context) {
                        // 不是同一个浏览器里的页，接管它会让线程归属变得混乱
                        log.warn("[{}] 待接管的页面不属于本平台浏览器上下文，放弃接管", platform);
                        return false;
                    }
                    Page old = s.page;
                    s.page = page;
                    refreshPageFields();
                    log.info("[{}] 已接管新标签页作为业务页：{}（旧页保留：{}）", platform,
                            probeUrl(page), old == null ? "-" : probeUrl(old));
                    return true;
                } catch (Exception e) {
                    log.warn("[{}] 接管新标签页失败：{}", platform, e.getMessage());
                    return false;
                }
            }, SHORT_TASK_TIMEOUT_MS));
        } catch (Exception e) {
            log.warn("[{}] 接管新标签页异常（忽略）：{}", platform, e.getMessage());
            return false;
        }
    }

    /** 读页面 URL 用于日志，绝不让它抛出去 */
    private static String probeUrl(Page p) {
        try {
            String u = p == null ? null : p.url();
            return u == null ? "?" : u;
        } catch (Exception e) {
            return "?";
        }
    }

    // ==================================================================
    // 远程画面面板（Electron 客户端内嵌的浏览器视图）
    //
    // 三个平台的浏览器默认启动在屏幕外（--window-position 负坐标），用户平时看不见；
    // 客户端通过下列方法拿截图、转发点击/拖拽，必要时再把真实窗口拉回屏幕。
    //
    // 所有 Playwright 调用都必须过 PanelQueue：Playwright 对象不能跨线程用，而投递任务
    // 会长时间占住平台线程，直接 callOnPlaywright 排队会把画面饿死（详见 PanelQueue 注释）。
    // ==================================================================

    /** 屏幕外坐标：比任何显示器都远，Windows 不会把它当成"可见窗口"绘制到桌面上 */
    private static final int PANEL_OFFSCREEN_X = -32000;
    private static final int PANEL_OFFSCREEN_Y = -32000;
    private static final int PANEL_ONSCREEN_X = 120;
    private static final int PANEL_ONSCREEN_Y = 80;
    private static final int PANEL_WINDOW_WIDTH = 1440;
    private static final int PANEL_WINDOW_HEIGHT = 900;

    /** 面板单次请求的等待上限；超过就返回"平台正忙"，别让前端干等 */
    private static final long PANEL_CALL_TIMEOUT_MS = 3_000L;

    /** 平台 -> 需要用户介入的时间戳（登录待扫码 / 验证页等待中） */
    private final Map<String, Long> panelAttentionAt = new ConcurrentHashMap<>();

    /** 平台 -> 最近一次截图时的页面地址，面板标题栏用（只读缓存，避免跨线程碰 Page） */
    private final Map<String, String> panelPageUrl = new ConcurrentHashMap<>();

    @PostConstruct
    private void installPanelHooks() {
        // 投递流程（RiskGuard 的等待切片）通过这个静态钩子反向刷新面板
        PanelDrainer.install(this::drainPanelTasks, (platform, on) -> {
            if (Boolean.TRUE.equals(on)) {
                panelAttentionAt.put(platform, System.currentTimeMillis());
            } else {
                panelAttentionAt.remove(platform);
            }
        });

        // 空闲时踢一脚执行器：线程没活干就立刻把队列消费掉，延迟≈一次线程切换
        for (String platform : List.of("boss", "liepin", "zhilian")) {
            PanelQueue.installKicker(platform, () -> {
                PlatformSession s = sessions.get(platform);
                if (s != null) {
                    try {
                        s.executor.submit(() -> drainPanelTasks(platform));
                    } catch (Exception ignore) {
                        // 执行器正在被看门狗替换，忽略
                    }
                }
            });
        }
    }

    /**
     * 在平台线程上消费面板队列。只允许在该平台的 Playwright 线程调用——
     * 线程不对就直接返回，绝不能让别的线程碰 Page。
     */
    public void drainPanelTasks(String platform) {
        if (!onPlaywrightThread(platform)) {
            return;
        }
        PlatformSession s = sessions.get(platform);
        Page page = s == null ? null : s.page;
        if (page == null) {
            PanelQueue.failPending(platform, "浏览器未启动");
            return;
        }
        try {
            if (page.isClosed()) {
                PanelQueue.failPending(platform, "浏览器页面已关闭");
                return;
            }
        } catch (Exception e) {
            PanelQueue.failPending(platform, "浏览器不可用");
            return;
        }
        PanelQueue.drain(platform, page);
    }

    /** 面板截图（JPEG）。投递进行中时可能超时，调用方按"平台正忙"处理即可。 */
    public byte[] panelScreenshot(String platform, int quality) throws Exception {
        ensureReady(platform);
        int q = Math.max(30, Math.min(90, quality));
        return PanelQueue.call(platform, page -> {
            byte[] jpeg = page.screenshot(new Page.ScreenshotOptions()
                    .setType(ScreenshotType.JPEG)
                    .setQuality(q)
                    // 按 CSS 像素出图：这样"图片上的一个像素"就是"页面里的一个 CSS 像素"，
                    // 客户端把点击坐标换算回去时不需要知道用户的 DPI 缩放比例（125% 缩放下
                    // device 模式会出 1.25 倍的图，点击就会整体偏到右下角）。
                    .setScale(ScreenshotScale.CSS)
                    .setTimeout(5_000));
            // 顺手记下当前地址：面板要显示"看的是哪个页面"，但 URL 不能跨线程读
            try {
                panelPageUrl.put(platform, page.url());
            } catch (Exception ignore) {
                // 页面正在导航，取不到就算了
            }
            return jpeg;
        }, PANEL_CALL_TIMEOUT_MS);
    }

    /** 把用户在内嵌画面里的点击转发到页面（坐标是 CSS 像素，与截图同尺度） */
    public void panelClick(String platform, double x, double y) throws Exception {
        PanelQueue.call(platform, page -> {
            page.mouse().click(x, y);
            return Boolean.TRUE;
        }, PANEL_CALL_TIMEOUT_MS);
    }

    /**
     * 转发一次拖拽（滑块验证用）。
     *
     * <p>这里只做"把人手的动作搬过去"：分步移动 + 缓入缓出，避免合成一条瞬移直线被
     * 滑块的风控识别成机器。不做任何自动破解——起点、终点、是否拖拽都由用户在画面上决定。</p>
     */
    public void panelDrag(String platform, double fromX, double fromY, double toX, double toY) throws Exception {
        PanelQueue.call(platform, page -> {
            Mouse mouse = page.mouse();
            mouse.move(fromX, fromY);
            mouse.down();
            int steps = 18;
            for (int i = 1; i <= steps; i++) {
                double t = (double) i / steps;
                double ease = t * t * (3 - 2 * t);
                double x = fromX + (toX - fromX) * ease;
                // 中间微微抬一下，直线轨迹太"完美"反而不像人手
                double y = fromY + (toY - fromY) * ease + Math.sin(t * Math.PI) * 1.5;
                mouse.move(x, y);
                Thread.sleep(12);
            }
            mouse.up();
            return Boolean.TRUE;
        }, PANEL_CALL_TIMEOUT_MS + 1_000L);
    }

    /** 同一平台同时只允许一条 CDP screencast 会话 */
    private final Map<String, CDPSession> screencastSessions = new ConcurrentHashMap<>();

    /**
     * 启动 CDP 实时帧流。
     *
     * <p>和截图轮询的区别：{@code Page.startScreencast} 让 Chromium 按帧推数据，
     * 不再由我们每隔 700ms 去要一张图。帧事件本身就落在 Playwright 线程上，
     * 回 ack 也是同一条 CDP 会话，不存在跨线程碰 Playwright 对象的问题。</p>
     *
     * <p>投递任务占着线程时帧会变少（事件要等线程空下来才处理），但连接不断，
     * 任务一停就恢复——这正是"验证页等待时能看到画面"需要的。</p>
     */
    public void startScreencast(String platform, Consumer<String> onFrame) throws Exception {
        ensureReady(platform);
        PanelQueue.call(platform, page -> {
            CDPSession previous = screencastSessions.remove(platform);
            if (previous != null) {
                try {
                    previous.detach();
                } catch (Exception ignore) {
                    // 已经断开
                }
            }

            CDPSession cdp = page.context().newCDPSession(page);
            java.util.concurrent.atomic.AtomicInteger frames = new java.util.concurrent.atomic.AtomicInteger();
            cdp.on("Page.screencastFrame", params -> {
                try {
                    if (frames.getAndIncrement() < 2) {
                        log.debug("[{}] 收到实时帧 #{} keys={}", platform, frames.get(), params.keySet());
                    }
                    JsonObject ack = new JsonObject();
                    if (params.has("sessionId")) {
                        // sessionId 在 CDP 里是数字，转字符串会被判 Invalid parameters
                        ack.add("sessionId", params.get("sessionId"));
                    }
                    // Chromium 不收到 ack 就不会推下一帧，这一步不能漏
                    cdp.send("Page.screencastFrameAck", ack);
                    if (params.has("data")) {
                        onFrame.accept(params.get("data").getAsString());
                    }
                } catch (Exception e) {
                    log.warn("[{}] 处理实时画面帧失败: {}", platform, e.getMessage());
                }
            });

            // 屏幕外的窗口可能被 Chromium 当成后台标签，screencast 会一帧都不推。
            // bringToFront 只切换标签的激活状态，窗口本身仍在屏幕外。
            try {
                page.bringToFront();
            } catch (Exception e) {
                log.debug("[{}] 激活标签页失败（忽略）: {}", platform, e.getMessage());
            }
            // 屏幕外的窗口即便关掉了遮挡判定，Chromium 仍可能把它当后台页，
            // screencast 一帧都不推。这两条 CDP 命令强制它按"前台活跃页"渲染。
            try {
                JsonObject focus = new JsonObject();
                focus.addProperty("enabled", true);
                cdp.send("Emulation.setFocusEmulationEnabled", focus);
                JsonObject lifecycle = new JsonObject();
                lifecycle.addProperty("state", "active");
                cdp.send("Page.setWebLifecycleState", lifecycle);
            } catch (Exception e) {
                log.debug("[{}] 强制页面活跃失败（忽略）: {}", platform, e.getMessage());
            }

            JsonObject options = new JsonObject();
            options.addProperty("format", "jpeg");
            options.addProperty("quality", 65);
            options.addProperty("maxWidth", 1440);
            options.addProperty("maxHeight", 900);
            options.addProperty("everyNthFrame", 1);
            cdp.send("Page.startScreencast", options);
            screencastSessions.put(platform, cdp);
            return Boolean.TRUE;
        }, 6_000L);
    }

    /** 停掉帧流并断开 CDP 会话；没有订阅者时调用 */
    public void stopScreencast(String platform) throws Exception {
        PanelQueue.call(platform, page -> {
            CDPSession cdp = screencastSessions.remove(platform);
            if (cdp == null) {
                return Boolean.FALSE;
            }
            try {
                cdp.send("Page.stopScreencast");
            } catch (Exception ignore) {
                // 页面可能已经关了
            }
            try {
                cdp.detach();
            } catch (Exception ignore) {
                // 同上
            }
            return Boolean.TRUE;
        }, 6_000L);
    }

    /**
     * 把真实浏览器窗口移回屏幕 / 移到屏幕外。
     *
     * <p>走 CDP 的 Browser.setWindowBounds：Playwright 没有窗口管理 API，而给浏览器进程发
     * Win32 消息又得引 JNA。CDP 这条路能拿到 windowId 并按像素定位。</p>
     */
    public boolean panelSetVisible(String platform, boolean visible) throws Exception {
        return PanelQueue.call(platform, page -> {
            CDPSession cdp = page.context().newCDPSession(page);
            try {
                // 不带 targetId 即"当前会话所属的窗口"
                JsonObject window = cdp.send("Browser.getWindowForTarget");
                int windowId = window.get("windowId").getAsInt();

                JsonObject bounds = new JsonObject();
                if (visible) {
                    bounds.addProperty("left", PANEL_ONSCREEN_X);
                    bounds.addProperty("top", PANEL_ONSCREEN_Y);
                    bounds.addProperty("width", PANEL_WINDOW_WIDTH);
                    bounds.addProperty("height", PANEL_WINDOW_HEIGHT);
                    bounds.addProperty("windowState", "normal");
                } else {
                    bounds.addProperty("left", PANEL_OFFSCREEN_X);
                    bounds.addProperty("top", PANEL_OFFSCREEN_Y);
                }

                JsonObject params = new JsonObject();
                params.addProperty("windowId", windowId);
                params.add("bounds", bounds);
                cdp.send("Browser.setWindowBounds", params);
                log.info("[{}] 浏览器窗口已{}", platform, visible ? "移回屏幕" : "移到屏幕外");
                return Boolean.TRUE;
            } finally {
                try {
                    cdp.detach();
                } catch (Exception ignore) {
                    // 会话已断开
                }
            }
        }, PANEL_CALL_TIMEOUT_MS + 2_000L);
    }

    /** 面板状态：是否运行、当前页面地址、是否需要用户介入 */
    public Map<String, Object> panelState(String platform) {
        Map<String, Object> state = new HashMap<>();
        state.put("platform", platform);
        state.put("running", isInitialized(platform));
        state.put("url", panelPageUrl.getOrDefault(platform, ""));
        Long attentionAt = panelAttentionAt.get(platform);
        // 5 分钟后自动失效：用户可能已经把窗口拉出来自己操作了，没必要一直弹
        boolean attention = attentionAt != null && (System.currentTimeMillis() - attentionAt) < 300_000L;
        state.put("attention", attention);
        state.put("attentionAt", attentionAt);
        state.put("taskbar", WindowsTaskbarHider.status());
        return state;
    }

    /** 用户已经看到画面了，取消"需要介入"标记 */
    public void clearPanelAttention(String platform) {
        panelAttentionAt.remove(platform);
    }

    /** 指定平台的会话是否可用 */
    public boolean isInitialized(String platform) {
        PlatformSession s = sessions.get(platform);
        if (s == null || !s.started || s.closed || s.page == null) {
            return false;
        }
        // 只判断 page != null 是不够的：浏览器窗口被用户关掉、进程崩溃、
        // 或三个平台同时启动时某个实例挂掉，page 这个 Java 对象仍然非空，
        // 但 isClosed() 已经是 true。
        //
        // 2026-12-01 的故障链就是这么来的：智联浏览器被关 → isInitialized 仍返回 true
        // → ensureReady() 第一行 `if (isInitialized) return;` 直接跳过重建
        // → getZhilianPage() 拿到一个已关闭的页面 → 抛"浏览器页面不可用且重建失败"，
        // 连报 4 轮，最后被"连续 3 轮 0 投递"判死收尾。
        // 重建逻辑本身没问题，是这道判活的门把它们挡在外面了。
        try {
            return !s.page.isClosed();
        } catch (Exception e) {
            // 页面对象背后连着的浏览器进程已经没了，访问属性可能直接抛错 —— 一律当不可用
            return false;
        }
    }

    /**
     * 确保指定平台的浏览器可用：已经关闭就只重建这一个平台，不影响其他平台。
     * <p>
     * 浏览器被手动关掉或崩溃之后，字段依然非空，界面上看什么都正常，
     * 但每个页面操作都会抛 TargetClosedError —— 投递任务卡死、按钮点了没反应。
     * 发起任务前先过一遍这里。
     */
    public synchronized void ensureReady(String platform) {
        if (isInitialized(platform)) {
            return;
        }
        log.warn("[{}] 浏览器不可用（已关闭或未初始化），正在重新初始化该平台...", platform);
        PlatformSession s = session(platform);
        callOnPlaywright(platform, () -> {
            s.disposeQuietly();
            s.start();
            refreshPageFields();
            return null;
        }, SHORT_TASK_TIMEOUT_MS);
        runOnPlaywright(platform, () -> setupPlatform(platform));
    }

    /** 兼容旧调用：确保所有平台可用 */
    public synchronized void ensureReady() {
        for (String platform : List.of("boss", "liepin", "zhilian")) {
            if (!isInitialized(platform)) {
                ensureReady(platform);
            }
        }
    }

    /**
     * 获取CDP端口号
     */
    public int getCdpPort() {
        return CDP_PORT;
    }

    /**
     * 注册登录状态监听器
     *
     * @param listener 监听器
     */
    public void addLoginStatusListener(Consumer<LoginStatusChange> listener) {
        loginStatusListeners.add(listener);
    }

    /**
     * 移除登录状态监听器
     *
     * @param listener 监听器
     */
    public void removeLoginStatusListener(Consumer<LoginStatusChange> listener) {
        loginStatusListeners.remove(listener);
    }

    /**
     * 获取平台登录状态
     *
     * @param platform 平台名称
     * @return 是否已登录
     */
    public boolean isLoggedIn(String platform) {
        return loginStatus.getOrDefault(platform, false);
    }

    /**
     * 手动设置平台登录状态（会触发SSE通知）
     *
     * @param platform   平台名称
     * @param isLoggedIn 是否已登录
     */
    public void setLoginStatus(String platform, boolean isLoggedIn) {
        Boolean previousStatus = loginStatus.get(platform);

        // 登录成功就撤掉"需要人扫码"的标记，客户端不会再把画面窗口顶到前面来
        if (isLoggedIn) {
            panelAttentionAt.remove(platform);
        }

        // 只有状态真正发生变化时才更新和通知
        if (previousStatus == null || previousStatus != isLoggedIn) {
            loginStatus.put(platform, isLoggedIn);
            // 账号管理页要显示每个账号的登录状态；DB 写入失败不能影响通知
            try {
                AccountEntity active = accountService.getActive(platform);
                if (active != null) {
                    accountService.markStatus(active.getId(), isLoggedIn ? "logged_in" : "logged_out");
                }
            } catch (Exception e) {
                log.debug("[{}] 更新账号登录状态失败: {}", platform, e.getMessage());
            }

            // 注意：这里**不做**任何页面引导。
            // 早期版本在 boss 未登录时异步调 guideBossToLoginPage()，与本类初始化处的
            // "初始化阶段不主动跳转登录页"自相矛盾；而且 setLoginStatus 会被登录监控高频调用，
            // 状态一旦抖动就会反复把页面跳到登录页，用户体验就是"页面自己乱跳、很卡"。
            // 登录引导统一由用户点「登录」触发（triggerXxxLogin）。

            // 通知所有监听器（触发SSE推送）
            LoginStatusChange change = new LoginStatusChange(platform, isLoggedIn, System.currentTimeMillis());
            loginStatusListeners.forEach(listener -> {
                try {
                    listener.accept(change);
                } catch (Exception e) {
                    log.error("通知登录状态监听器失败: platform={}, isLoggedIn={}", platform, isLoggedIn, e);
                }
            });

//            log.info("登录状态已更新: platform={}, isLoggedIn={}", platform, isLoggedIn);
        }
    }

    /**
     * 从JSON字符串解析Cookie列表
     *
     * @param cookieJson Cookie的JSON字符串
     * @return Cookie列表
     */
    private List<Cookie> parseCookiesFromString(String cookieJson) {
        List<Cookie> cookies = new ArrayList<>();

        try {
            ObjectMapper objectMapper = new ObjectMapper();
            com.fasterxml.jackson.databind.JsonNode jsonArray = objectMapper.readTree(cookieJson);

            for (com.fasterxml.jackson.databind.JsonNode node : jsonArray) {
                // 创建Cookie对象（name和value是必需的）
                Cookie cookie = new Cookie(
                        node.get("name").asText(),
                        node.get("value").asText()
                );

                // 设置可选字段
                if (node.has("domain") && !node.get("domain").isNull()) {
                    cookie.domain = node.get("domain").asText();
                }
                if (node.has("path") && !node.get("path").isNull()) {
                    cookie.path = node.get("path").asText();
                }
                if (node.has("expires") && !node.get("expires").isNull()) {
                    cookie.expires = node.get("expires").asDouble();
                }
                if (node.has("httpOnly") && !node.get("httpOnly").isNull()) {
                    cookie.httpOnly = node.get("httpOnly").asBoolean();
                }
                if (node.has("secure") && !node.get("secure").isNull()) {
                    cookie.secure = node.get("secure").asBoolean();
                }
                if (node.has("sameSite") && !node.get("sameSite").isNull()) {
                    String sameSite = node.get("sameSite").asText();
                    if (sameSite != null && !sameSite.isEmpty()) {
                        cookie.sameSite = com.microsoft.playwright.options.SameSiteAttribute.valueOf(
                                sameSite.toUpperCase()
                        );
                    }
                }

                cookies.add(cookie);
            }

            log.debug("成功解析Cookie，共 {} 条", cookies.size());
        } catch (Exception e) {
            log.error("解析Cookie JSON失败: {}", e.getMessage(), e);
        }

        return cookies;
    }

    private List<Cookie> filterCookiesByDomain(List<Cookie> cookies, String domainSuffix) {
        if (cookies == null || cookies.isEmpty()) {
            return new ArrayList<>();
        }

        String suffix = domainSuffix == null ? "" : domainSuffix.toLowerCase(Locale.ROOT);
        List<Cookie> filtered = new ArrayList<>();
        for (Cookie cookie : cookies) {
            if (cookie == null || cookie.domain == null || cookie.domain.isBlank()) {
                continue;
            }
            String domain = cookie.domain.toLowerCase(Locale.ROOT);
            if (domain.equals(suffix) || domain.endsWith("." + suffix)) {
                filtered.add(cookie);
            }
        }

        return filtered;
    }

    /**
     * LoginStatusChange - 登录状态变化DTO
     */
    public record LoginStatusChange(String platform, boolean isLoggedIn, long timestamp) {
    }
}
