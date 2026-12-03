package com.offerpilot.application.controller;

import com.offerpilot.application.entity.CookieEntity;
import com.offerpilot.application.entity.LiepinConfigEntity;
import com.offerpilot.application.entity.LiepinOptionEntity;
import com.offerpilot.application.service.CookieService;
import com.offerpilot.application.service.LiepinService;
import com.offerpilot.worker.manager.PlaywrightManager;
import com.offerpilot.worker.service.LiepinJobService;
import com.offerpilot.worker.service.LiveActivityStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * 猎聘控制器
 * 提供猎聘自动投递功能的REST API接口
 */
@RestController
@RequestMapping("/api/liepin")
@CrossOrigin(origins = "*")
public class LiepinController {

    private static final Logger log = LoggerFactory.getLogger(LiepinController.class);

    @Autowired
    private LiepinJobService liepinJobService;

    @Autowired
    private PlaywrightManager playwrightManager;

    @Autowired
    private CookieService cookieService;

    @Autowired
    private LiepinService liepinService;

    @Autowired
    private LiveActivityStore liveActivityStore;

    /** 暂停投递（断点续跑）：停在最近检查点等待，回消息后 /resume 接着投 */
    @PostMapping("/pause")
    public ResponseEntity<Map<String, Object>> pauseLiepinJob() {
        Map<String, Object> response = new HashMap<>();
        boolean ok = liepinJobService.pauseDelivery();
        response.put("success", ok);
        response.put("paused", true);
        response.put("message", ok ? "投递已暂停，回消息后点「继续投递」从断点接着跑"
                : "没有正在运行的猎聘任务，无需暂停");
        return ResponseEntity.ok(response);
    }

    /** 恢复投递：worker 在下一个检查点自然继续 */
    @PostMapping("/resume")
    public ResponseEntity<Map<String, Object>> resumeLiepinJob() {
        Map<String, Object> response = new HashMap<>();
        boolean ok = liepinJobService.resumeDelivery();
        response.put("success", ok);
        response.put("paused", !ok);
        response.put("message", ok ? "投递已恢复，从断点继续" : "任务当前不在暂停状态");
        return ResponseEntity.ok(response);
    }

    /**
     * 检查登录状态
     * @return 登录状态信息
     */
    /** 触发猎聘登录：打开首页并点击登录入口 */
    @PostMapping("/login")
    public ResponseEntity<Map<String, Object>> triggerLiepinLogin() {
        Map<String, Object> response = new HashMap<>();
        try {
            new Thread(() -> {
                try {
                    playwrightManager.triggerLiepinLogin();
                } catch (Exception ex) {
                    log.warn("后台触发猎聘登录失败: {}", ex.getMessage());
                }
            }, "liepin-login-trigger").start();
            response.put("success", true);
            response.put("message", "已打开猎聘登录入口，请在浏览器弹窗里扫码");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("触发猎聘登录失败", e);
            response.put("success", false);
            response.put("message", "触发猎聘登录失败: " + e.getMessage());
            return ResponseEntity.internalServerError().body(response);
        }
    }

    @GetMapping("/login-status")
    public ResponseEntity<Map<String, Object>> checkLoginStatus() {
        Map<String, Object> response = new HashMap<>();

        try {
            boolean isLoggedIn = playwrightManager.isLoggedIn("liepin");
            response.put("success", true);
            response.put("isLoggedIn", isLoggedIn);
            response.put("message", isLoggedIn ? "已登录" : "未登录");

            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("检查猎聘登录状态失败", e);
            response.put("success", false);
            response.put("message", "检查登录状态失败: " + e.getMessage());
            return ResponseEntity.internalServerError().body(response);
        }
    }

    /**
     * 启动猎聘自动投递任务
     * @return 响应结果
     */
    @PostMapping("/start")
    public ResponseEntity<Map<String, Object>> startLiepinJob() {
        Map<String, Object> response = new HashMap<>();

        try {
            // 未登录则不允许启动
            if (!playwrightManager.isLoggedIn("liepin")) {
                response.put("success", false);
                response.put("message", "请先登录猎聘");
                response.put("status", "not_logged_in");
                return ResponseEntity.badRequest().body(response);
            }

            // 检查是否已有任务在运行
            if (liepinJobService.isRunning()) {
                response.put("success", false);
                response.put("message", "猎聘任务已在运行中，请等待当前任务完成");
                response.put("status", "running");
                return ResponseEntity.badRequest().body(response);
            }

            // 异步启动新任务
            CompletableFuture.runAsync(() -> {
                liepinJobService.executeDelivery(progressMessage -> {
                    liveActivityStore.record(progressMessage);
                    log.info("[{}] {}", progressMessage.getPlatform(), progressMessage.getMessage());
                });
            });

            response.put("success", true);
            response.put("message", "猎聘任务启动成功");
            response.put("status", "started");

            log.info("通过API启动猎聘任务成功");
            return ResponseEntity.ok(response);

        } catch (Exception e) {
            log.error("启动猎聘任务失败", e);
            response.put("success", false);
            response.put("message", "启动猎聘任务失败: " + e.getMessage());
            response.put("error", e.getClass().getSimpleName());
            return ResponseEntity.internalServerError().body(response);
        }
    }

    /**
     * 停止猎聘任务
     * @return 响应结果
     */
    @PostMapping("/stop")
    public ResponseEntity<Map<String, Object>> stopLiepinJob() {
        Map<String, Object> response = new HashMap<>();

        try {
            if (!liepinJobService.isRunning()) {
                response.put("success", false);
                response.put("message", "没有正在运行的猎聘任务");
                return ResponseEntity.badRequest().body(response);
            }

            // 双击「开始投递」时，第二次点击会落在刚切换出来的「停止」上
            if (liepinJobService.isWithinStartupGuard()) {
                response.put("success", false);
                response.put("message", "任务刚启动，稍等一下再停止");
                log.warn("忽略启动 3 秒内的停止请求（疑似误触）");
                return ResponseEntity.ok(response);
            }

            liepinJobService.stopDelivery();

            response.put("success", true);
            response.put("message", "猎聘任务停止请求已发送");

            log.info("通过API停止猎聘任务");
            return ResponseEntity.ok(response);

        } catch (Exception e) {
            log.error("停止猎聘任务失败", e);
            response.put("success", false);
            response.put("message", "停止猎聘任务失败: " + e.getMessage());
            return ResponseEntity.internalServerError().body(response);
        }
    }

    /**
     * 获取当前运行状态
     * @return 当前状态信息
     */
    @GetMapping("/status")
    public ResponseEntity<Map<String, Object>> getCurrentStatus() {
        Map<String, Object> response = new HashMap<>();

        try {
            Map<String, Object> status = liepinJobService.getStatus();
            response.put("success", true);
            response.putAll(status);
            response.put("timestamp", System.currentTimeMillis());

            return ResponseEntity.ok(response);

        } catch (Exception e) {
            log.error("获取猎聘当前状态失败", e);
            response.put("success", false);
            response.put("message", "获取状态失败: " + e.getMessage());
            return ResponseEntity.internalServerError().body(response);
        }
    }

    /**
     * 开/关自动续跑。
     * <p>语义：一轮跑完后自动等 3 分钟再开下一轮，最多 6 轮。
     * <b>不做 0 投递刹车</b>（2026-11-28 18:59 按用户要求删除：
     * 猎聘每轮 0 投递，那道刹车让续跑形同虚设）。关闭后当前这一轮跑完就收尾。</p>
     */
    @PostMapping("/auto-continue")
    public ResponseEntity<Map<String, Object>> setAutoContinue(@RequestParam("enabled") boolean enabled) {
        Map<String, Object> response = new HashMap<>();
        try {
            liepinJobService.setAutoContinue(enabled);
            response.put("success", true);
            response.put("autoContinue", enabled);
            response.put("message", enabled
                    ? "已开启自动续跑：一轮结束后自动开始下一轮"
                    : "已关闭自动续跑：本轮结束后不再自动开始");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            response.put("success", false);
            response.put("message", "设置自动续跑失败: " + e.getMessage());
            return ResponseEntity.internalServerError().body(response);
        }
    }

    /**
     * 健康检查接口
     * @return 服务状态
     */
    @GetMapping("/health")
    public ResponseEntity<Map<String, Object>> healthCheck() {
        Map<String, Object> response = new HashMap<>();
        response.put("success", true);
        response.put("service", "LiepinController");
        response.put("status", "healthy");
        response.put("timestamp", System.currentTimeMillis());

        return ResponseEntity.ok(response);
    }

    // ==================== 配置管理（合并） ====================

    /** 获取所有猎聘配置信息（包括选项） */
    @GetMapping("/config")
    public Map<String, Object> getAllLiepinConfig() {
        Map<String, Object> result = new HashMap<>();
        LiepinConfigEntity config = liepinService.getFirstConfig();
        if (config == null) config = new LiepinConfigEntity();
        Map<String, java.util.List<LiepinOptionEntity>> options = new HashMap<>();
        options.put("city", liepinService.getOptionsByType("city"));
        result.put("config", config);
        result.put("options", options);
        return result;
    }

    /** 更新猎聘配置 */
    @PutMapping("/config")
    public LiepinConfigEntity updateConfig(@RequestBody LiepinConfigEntity config) {
        // 城市支持多选：逗号分隔存中文名（如「北京,上海」），前端可能传代码，这里统一转名称
        if (config.getCity() != null && !config.getCity().isEmpty()) {
            config.setCity(liepinService.normalizeCitiesToNames(config.getCity()));
        }
        if (config.getId() != null) {
            return liepinService.updateConfig(config);
        }
        return liepinService.saveOrUpdateFirstSelective(config);
    }

    /** 获取指定类型的选项列表 */
    @GetMapping("/config/options/{type}")
    public java.util.List<LiepinOptionEntity> getOptionsByType(@PathVariable String type) {
        return liepinService.getOptionsByType(type);
    }

    /**
     * 调试接口：读取数据库中的猎聘 Cookie 记录
     */
    @GetMapping("/cookie")
    public ResponseEntity<Map<String, Object>> getLiepinCookieRecord() {
        Map<String, Object> response = new HashMap<>();
        try {
            CookieEntity cookie = cookieService.getCookieByPlatform("liepin");
            Map<String, Object> data = new HashMap<>();
            if (cookie != null) {
                data.put("platform", cookie.getPlatform());
                data.put("cookie_value", cookie.getCookieValue());
                data.put("remark", cookie.getRemark());
                data.put("created_at", cookie.getCreatedAt());
                data.put("updated_at", cookie.getUpdatedAt());
            } else {
                data.put("platform", "liepin");
                data.put("cookie_value", null);
                data.put("message", "未找到猎聘Cookie记录");
            }
            response.put("success", true);
            response.put("data", data);
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            response.put("success", false);
            response.put("message", "读取Cookie记录失败: " + e.getMessage());
            return ResponseEntity.internalServerError().body(response);
        }
    }

    /**
     * 退出登录：清空数据库Cookie并清理运行中的上下文Cookie
     */
    @PostMapping("/logout")
    public ResponseEntity<Map<String, Object>> logoutLiepin() {
        Map<String, Object> response = new HashMap<>();
        try {
            // 更新登录状态为未登录并触发SSE通知
            playwrightManager.setLoginStatus("liepin", false);

            // 清空数据库中猎聘平台的所有 Cookie 值
            cookieService.clearCookieByPlatform("liepin", "manual logout");

            // 清理运行中的上下文Cookie
            try {
                playwrightManager.clearLiepinCookies();
            } catch (Exception e) {
                log.warn("清理猎聘上下文Cookie时发生异常，但不影响退出流程: {}", e.getMessage());
            }

            response.put("success", true);
            response.put("message", "猎聘已退出登录，数据库Cookie和上下文Cookie均已清理");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("猎聘退出登录失败", e);
            response.put("success", false);
            response.put("message", "退出登录失败: " + e.getMessage());
            return ResponseEntity.internalServerError().body(response);
        }
    }

    /**
     * 调试接口：主动保存当前上下文中的猎聘 Cookie 到数据库
     */
    @PostMapping("/save-cookie")
    public ResponseEntity<Map<String, Object>> saveLiepinCookie() {
        Map<String, Object> response = new HashMap<>();
        try {
            playwrightManager.saveLiepinCookiesToDb("manual save");
            response.put("success", true);
            response.put("message", "已主动保存猎聘Cookie到数据库");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            response.put("success", false);
            response.put("message", "保存猎聘Cookie失败: " + e.getMessage());
            return ResponseEntity.internalServerError().body(response);
        }
    }
}
