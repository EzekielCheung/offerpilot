package com.offerpilot.application.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.offerpilot.application.service.CookieService;
import com.offerpilot.worker.dto.JobProgressMessage;
import com.offerpilot.worker.manager.PlaywrightManager;
import com.offerpilot.worker.service.BossJobService;
import com.offerpilot.worker.service.LiveActivityStore;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.catalina.connector.ClientAbortException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Boss 平台控制器（单平台合并版）：进度 SSE 与任务接口
 */
@Slf4j
@RestController
@RequestMapping("/api/boss")
@CrossOrigin(origins = "*")
@RequiredArgsConstructor
public class BossController {
    private static final ObjectMapper objectMapper = new ObjectMapper();

    private final BossJobService bossJobService;
    private final PlaywrightManager playwrightManager;
    private final CookieService cookieService;
    private final LiveActivityStore liveActivityStore;

    private final List<SseEmitter> bossProgressEmitters = new CopyOnWriteArrayList<>();

    /** SSE - Boss投递任务进度推送 */
    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamBossProgress() {
        SseEmitter emitter = new SseEmitter(0L); // 永不超时
        bossProgressEmitters.add(emitter);

        emitter.onCompletion(() -> {
            log.info("Boss进度SSE连接已完成");
            bossProgressEmitters.remove(emitter);
        });
        emitter.onTimeout(() -> {
            log.info("Boss进度SSE连接超时");
            bossProgressEmitters.remove(emitter);
        });
        emitter.onError(e -> {
            log.error("Boss进度SSE连接错误", e);
            bossProgressEmitters.remove(emitter);
        });

        try {
            emitter.send(SseEmitter.event().name("connected").data(Map.of("message", "已连接到Boss投递进度推送")));
        } catch (IOException e) {
            log.error("发送SSE连接消息失败", e);
        }
        return emitter;
    }

    /** POST - 启动Boss投递任务 */
    @PostMapping("/execute")
    public ResponseEntity<Map<String, Object>> executeBoss() {
        if (bossJobService.isRunning()) {
            return ResponseEntity.ok(Map.of(
                    "status", "already_running",
                    "message", "Boss投递任务已在运行中"
            ));
        }

        CompletableFuture.runAsync(() -> bossJobService.executeDelivery(this::sendBossProgress));

        return ResponseEntity.ok(Map.of(
                "status", "started",
                "message", "Boss投递任务已启动"
        ));
    }

    /** POST - 启动Boss投递任务（前端使用的接口）*/
    @PostMapping("/start")
    public ResponseEntity<Map<String, Object>> startBoss() {
        Map<String, Object> response = new HashMap<>();
        try {
            if (!playwrightManager.isLoggedIn("boss")) {
                response.put("success", false);
                response.put("message", "请先登录Boss直聘");
                response.put("status", "not_logged_in");
                return ResponseEntity.badRequest().body(response);
            }
            if (bossJobService.isRunning()) {
                long seconds = bossJobService.runningForMillis() / 1000;
                response.put("success", false);
                response.put("message", String.format(
                        "Boss任务已在运行中（已运行 %d 分 %d 秒）。如果长时间没有进展，先点\"停止投递\"再重新开始",
                        seconds / 60, seconds % 60));
                response.put("status", "running");
                response.put("runningSeconds", seconds);
                return ResponseEntity.badRequest().body(response);
            }
            CompletableFuture.runAsync(() -> bossJobService.executeDelivery(pm -> {
                sendBossProgress(pm);
                log.info("[{}] {}", pm.getPlatform(), pm.getMessage());
            }));
            response.put("success", true);
            response.put("message", "Boss任务启动成功");
            response.put("status", "started");
            log.info("通过API启动Boss任务成功");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("启动Boss任务失败", e);
            response.put("success", false);
            response.put("message", "启动Boss任务失败: " + e.getMessage());
            response.put("error", e.getClass().getSimpleName());
            return ResponseEntity.internalServerError().body(response);
        }
    }

    /** POST - 停止Boss投递任务 */
    @PostMapping("/stop")
    public ResponseEntity<Map<String, Object>> stopBoss() {
        Map<String, Object> response = new HashMap<>();
        try {
            if (!bossJobService.isRunning()) {
                response.put("success", false);
                response.put("message", "没有正在运行的Boss任务");
                return ResponseEntity.badRequest().body(response);
            }
            bossJobService.stopDelivery();
            response.put("success", true);
            response.put("message", "Boss任务停止请求已发送");
            log.info("通过API停止Boss任务");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("停止Boss任务失败", e);
            response.put("success", false);
            response.put("message", "停止Boss任务失败: " + e.getMessage());
            return ResponseEntity.internalServerError().body(response);
        }
    }

    /**
     * 暂停投递（断点续跑）：任务保持运行中，worker 停在最近的检查点等待，
     * 页面/进度/去重集合都保留；回消息后调 /resume 从断点接着投。
     */
    @PostMapping("/pause")
    public ResponseEntity<Map<String, Object>> pauseBoss() {
        Map<String, Object> response = new HashMap<>();
        boolean ok = bossJobService.pauseDelivery();
        response.put("success", ok);
        response.put("paused", true);
        response.put("message", ok ? "投递已暂停，回消息后点「继续投递」从断点接着跑"
                : "没有正在运行的Boss任务，无需暂停");
        return ResponseEntity.ok(response);
    }

    /** 恢复投递：worker 在下一个检查点自然继续，无需重新点开始 */
    @PostMapping("/resume")
    public ResponseEntity<Map<String, Object>> resumeBoss() {
        Map<String, Object> response = new HashMap<>();
        boolean ok = bossJobService.resumeDelivery();
        response.put("success", ok);
        response.put("paused", !ok);
        response.put("message", ok ? "投递已恢复，从断点继续" : "任务当前不在暂停状态");
        return ResponseEntity.ok(response);
    }

    /**
     * 开/关自动续跑。
     * <p>语义：一轮跑完后自动等 3 分钟再开下一轮，最多 6 轮。<b>不做 0 投递刹车</b>。
     * 终止条件只有三个：用户点停止、Boss 提示今日沟通上限、跑满 6 轮。
     * 关闭后当前这一轮跑完就收尾。</p>
     */
    @PostMapping("/auto-continue")
    public ResponseEntity<Map<String, Object>> setAutoContinue(@RequestParam("enabled") boolean enabled) {
        Map<String, Object> response = new HashMap<>();
        try {
            bossJobService.setAutoContinue(enabled);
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

    /** POST - 触发Boss登录（后台打开登录页并切二维码，用户扫码） */
    @PostMapping("/login")
    public ResponseEntity<Map<String, Object>> loginBoss() {
        Map<String, Object> response = new HashMap<>();
        try {
            // 后台线程异步触发，避免 navigate 长耗时把接口挂住（与智联/猎聘登录接口保持一致）
            new Thread(() -> {
                try {
                    playwrightManager.triggerBossLogin();
                } catch (Exception ex) {
                    log.warn("后台触发Boss登录失败: {}", ex.getMessage());
                }
            }, "boss-login-trigger").start();
            response.put("success", true);
            response.put("message", "已打开Boss登录页，请在浏览器窗口扫码登录");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("触发Boss登录失败", e);
            response.put("success", false);
            response.put("message", "触发Boss登录失败: " + e.getMessage());
            return ResponseEntity.internalServerError().body(response);
        }
    }

    /** POST - 退出Boss登录 */
    @PostMapping("/logout")
    public ResponseEntity<Map<String, Object>> logoutBoss() {
        Map<String, Object> response = new HashMap<>();
        try {
            playwrightManager.setLoginStatus("boss", false);
            cookieService.clearCookieByPlatform("boss", "manual logout");
            try { 
                playwrightManager.clearBossCookies(); 
            } catch (Exception e) { 
                log.warn("清理Boss上下文Cookie异常: {}", e.getMessage()); 
            }
            response.put("success", true);
            response.put("message", "Boss已退出登录，数据库Cookie和上下文Cookie均已清理");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("退出登录失败", e);
            response.put("success", false);
            response.put("message", "退出登录失败: " + e.getMessage());
            return ResponseEntity.internalServerError().body(response);
        }
    }

    /** GET - 获取Boss任务状态 */
    @GetMapping("/status")
    public ResponseEntity<Map<String, Object>> getBossStatus() {
        return ResponseEntity.ok(bossJobService.getStatus());
    }

    /**
     * 手动解除 Boss 的封禁冷却。
     *
     * <p>封禁记录按平台记、不认账号：换了新账号登录后，旧账号留下的 8 小时冷却
     * 仍会拦住启动，界面显示"账号封禁 · 7 小时后解封"，用户会误以为登录失败。
     * 这个接口让用户在确认已换号 / 限制已解除时自助清掉它。</p>
     *
     * <p>只清程序侧的冷却，站点那边的账号标记不受影响 —— 若仍是同一个账号，
     * 立刻重投会再次 403 并重新记 8 小时，所以前端要提示用户先确认。</p>
     */
    @PostMapping("/clear-ban")
    public ResponseEntity<Map<String, Object>> clearBanCooldown() {
        Map<String, Object> response = new HashMap<>();
        try {
            bossJobService.clearBanCooldown();
            response.put("success", true);
            response.put("message", "已解除封禁冷却，可以重新开始投递");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("解除Boss封禁冷却失败", e);
            response.put("success", false);
            response.put("message", "解除失败: " + e.getMessage());
            return ResponseEntity.internalServerError().body(response);
        }
    }

    private void sendBossProgress(JobProgressMessage message) {
        // 仪表盘的「当前状态」框跟着最新一条进度走，和 SSE 用的是同一份消息
        liveActivityStore.record(message);
        List<SseEmitter> deadEmitters = new CopyOnWriteArrayList<>();
        for (SseEmitter emitter : bossProgressEmitters) {
            try {
                emitter.send(SseEmitter.event().name("progress").data(objectMapper.writeValueAsString(message)));
            } catch (Exception e) {
                if (e instanceof AsyncRequestNotUsableException ||
                        e instanceof ClientAbortException ||
                        (e.getCause() instanceof ClientAbortException) ||
                        (e instanceof IOException && String.valueOf(e.getMessage()).contains("中止了一个已建立的连接"))) {
                    log.debug("Boss进度 SSE 客户端已断开，移除连接: {}", e.getMessage());
                    try { emitter.complete(); } catch (Exception ignored) {}
                } else {
                    log.error("发送Boss进度消息失败", e);
                }
                deadEmitters.add(emitter);
            }
        }
        bossProgressEmitters.removeAll(deadEmitters);
    }

    /** 心跳 - Boss进度 SSE */
    @Scheduled(fixedRate = 30000)
    public void heartbeatBossProgress() {
        if (bossProgressEmitters.isEmpty()) return;
        List<SseEmitter> deadEmitters = new CopyOnWriteArrayList<>();
        for (SseEmitter emitter : bossProgressEmitters) {
            try {
                emitter.send(SseEmitter.event().name("ping").data("keep-alive"));
            } catch (Exception e) {
                if (e instanceof AsyncRequestNotUsableException ||
                        e instanceof ClientAbortException ||
                        (e.getCause() instanceof ClientAbortException) ||
                        (e instanceof IOException && String.valueOf(e.getMessage()).contains("中止了一个已建立的连接"))) {
                    log.debug("Boss进度 SSE 客户端已断开（心跳），移除连接: {}", e.getMessage());
                    try { emitter.complete(); } catch (Exception ignored) {}
                } else {
                    log.error("发送Boss进度心跳失败", e);
                }
                deadEmitters.add(emitter);
            }
        }
        bossProgressEmitters.removeAll(deadEmitters);
    }
}