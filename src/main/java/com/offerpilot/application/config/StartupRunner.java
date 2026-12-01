package com.offerpilot.application.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Autowired;
import com.offerpilot.worker.manager.PlaywrightManager;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;

/**
 * 应用启动后自动打开管理页面
 * 优先级：前端开发服务(6866) > 后端静态资源(server.port) > 不打开
 *
 * <p>注意：6866 只在「用户自己跑了 pnpm dev」时才可能存在。后端曾经通过
 * StaticServerConfiguration 在 6866 额外挂一个 Tomcat Connector 来兜底静态资源，
 * 结果这里把「自己挂的端口」误判成「前端 dev 服务在运行」，每次启动都打开
 * http://localhost:6866 —— 用户本来就开着的 9527 页面再加上这个，就是两个同名标签。
 * 该 Connector 已移除，静态资源统一由 server.port 提供。
 */
@Slf4j
@Component
public class StartupRunner implements ApplicationRunner {

    @Value("${server.port:9527}")
    private int backendPort;

    /** 关掉启动时自动开浏览器：--app.open-browser=false */
    @Value("${app.open-browser:true}")
    private boolean openBrowserEnabled;

    private static final int FRONTEND_PORT = 6866;
    /** 直接落在 Boss 直聘页：根路径要做一次客户端跳转，会闪一下空白 */
    private static final String PAGE_PATH = "/boss";
    private static final String FRONTEND_URL = "http://localhost:" + FRONTEND_PORT + PAGE_PATH;
    private static final String BACKEND_URL = "http://localhost:";

    @Autowired
    private PlaywrightManager playwrightManager;

    @Override
    public void run(ApplicationArguments args) throws Exception {
        if (openBrowserEnabled) {
            if (isPageAlreadyOpen()) {
                log.info("检测到管理页面已在浏览器中打开，跳过自动打开");
            } else {
                String urlToOpen = determineUrlToOpen();
                if (urlToOpen != null) {
                    openBrowser(urlToOpen);
                } else {
                    log.info("未找到可用的管理页面，跳过自动打开浏览器");
                }
            }
        } else {
            log.info("已关闭启动时自动打开浏览器（app.open-browser=false）");
        }

        // 在尝试打开管理页面之后，初始化 Playwright（满足“先打开管理页，再实例化”）
        try {
            playwrightManager.init();
        } catch (Exception e) {
            log.error("Playwright 初始化失败: {}", e.getMessage());
            throw e;
        }
    }

    /**
     * 浏览器里是否已经有「OfferPilot」页面开着。
     *
     * <p>用 tasklist 读窗口标题：Chrome 的窗口标题跟随**当前激活标签**，所以这里只能判断
     * "某个浏览器窗口此刻正停在配置页"。用户把标签切走时会判不出来、于是多开一个——
     * 这是没有浏览器扩展时可接受的近似；比起每次启动都无条件新开，已经能挡住绝大多数重复。
     *
     * <p>标题里的中文在 GBK 控制台下会乱码，但 "OfferPilot" 是 ASCII，按 UTF-8 解码后照样能匹配。
     */
    private boolean isPageAlreadyOpen() {
        try {
            Process p = new ProcessBuilder("tasklist", "/v", "/fo", "csv", "/nh")
                    .redirectErrorStream(true)
                    .start();
            String out = new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS);
            return out.contains("OfferPilot");
        } catch (Exception e) {
            log.debug("检测已打开的浏览器窗口失败（按未打开处理）: {}", e.getMessage());
            return false;
        }
    }

    /**
     * 确定要打开的URL
     * 优先级：前端开发服务 > 后端静态资源 > null
     */
    private String determineUrlToOpen() {
        // 1. 用户自己跑着 pnpm dev
        if (isServiceRunning(FRONTEND_PORT)) {
            log.info("检测到前端开发服务(端口 {})，打开该地址", FRONTEND_PORT);
            return FRONTEND_URL;
        }

        // 2. 后端自身提供静态资源
        if (hasStaticResources()) {
            log.info("检测到后端静态资源，使用后端URL");
            return BACKEND_URL + backendPort + PAGE_PATH;
        }

        // 3. 都没有，返回null
        log.info("未检测到前端服务或静态资源");
        return null;
    }

    /**
     * 检查指定端口的服务是否在运行
     * 支持 IPv4 和 IPv6
     */
    private boolean isServiceRunning(int port) {
        // 尝试多个地址：IPv4 和 IPv6
        String[] hosts = {"127.0.0.1", "[::1]", "localhost"};

        for (String host : hosts) {
            try {
                // 使用URI替代已过时的URL构造函数
                HttpURLConnection connection = (HttpURLConnection) URI.create("http://" + host + ":" + port)
                        .toURL()
                        .openConnection();

                connection.setConnectTimeout(2000);
                connection.setReadTimeout(2000);
                connection.setRequestMethod("GET");
                connection.setInstanceFollowRedirects(false);

                int responseCode = connection.getResponseCode();
                connection.disconnect();

                // 接受所有2xx, 3xx, 4xx响应码（说明服务在运行）
                if (responseCode >= 200 && responseCode < 500) {
                    log.debug("检测到端口 {} 的服务 (地址: {})", port, host);
                    return true;
                }
            } catch (Exception e) {
                log.debug("端口 {} HTTP服务检测失败 ({}): {}", port, host, e.getMessage());
            }
        }

        return false;
    }

    /**
     * 检查是否存在静态资源文件夹
     * 检查 src/main/resources/dist/ 是否存在且包含文件
     */
    private boolean hasStaticResources() {
        try {
            // 检查dist文件夹是否存在
            java.io.File distDir = new java.io.File("src/main/resources/dist");
            if (distDir.exists() && distDir.isDirectory()) {
                // 检查是否有文件（不包括隐藏文件）
                java.io.File[] files = distDir.listFiles(file -> !file.getName().startsWith("."));
                if (files != null && files.length > 0) {
                    log.info("发现静态资源文件夹: {}, 文件数: {}", distDir.getAbsolutePath(), files.length);
                    return true;
                }
            }
        } catch (Exception e) {
            log.debug("检查静态资源时出错: {}", e.getMessage());
        }
        return false;
    }

    /**
     * 打开默认浏览器
     */
    private void openBrowser(String url) {
        try {
            String os = System.getProperty("os.name").toLowerCase();
            ProcessBuilder processBuilder;

            if (os.contains("win")) {
                processBuilder = new ProcessBuilder("cmd", "/c", "start", "", url);
            } else if (os.contains("mac")) {
                processBuilder = new ProcessBuilder("open", url);
            } else if (os.contains("nix") || os.contains("nux")) {
                processBuilder = new ProcessBuilder("xdg-open", url);
            } else {
                log.warn("未知操作系统类型，无法自动打开浏览器，请手动访问: {}", url);
                return;
            }

            processBuilder.start();
            log.info("已打开浏览器: {}", url);
        } catch (IOException e) {
            log.error("打开浏览器失败: {}", e.getMessage());
            log.info("请手动访问管理页面: {}", url);
        }
    }
}
