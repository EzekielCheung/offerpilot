package com.offerpilot.application.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.offerpilot.worker.manager.PlaywrightManager;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.catalina.connector.ClientAbortException;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 登录状态推送控制器。
 * <p>2026-11-27 精简：原来这个类同时承载 51job 全套接口（配置/登录/Cookie/任务/分析/进度 SSE），
 * 51job 平台已整体下线，这里只保留<b>三个平台共用</b>的登录状态 SSE
 * （{@code /api/jobs/login-status/stream}，Boss / 猎聘 / 智联的前端都在订阅它）。</p>
 */
@Slf4j
@RestController
@RequestMapping("/api")
@CrossOrigin(origins = "*")
@RequiredArgsConstructor
public class JobController {
    private static final ObjectMapper objectMapper = new ObjectMapper();

    private final PlaywrightManager playwrightManager;

    /** 登录状态 SSE 连接池 */
    private final List<SseEmitter> loginStatusEmitters = new CopyOnWriteArrayList<>();

    /** SSE - 登录状态变化推送（三平台共用） */
    @GetMapping(value = "/jobs/login-status/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamLoginStatus() {
        SseEmitter emitter = new SseEmitter(0L); // 0 = 永不超时
        loginStatusEmitters.add(emitter);

        playwrightManager.addLoginStatusListener(this::sendLoginStatusChange);

        emitter.onCompletion(() -> {
            // 这是长连接的正常断开，页面每刷新一次就打一条 INFO 纯属噪音，
            // 会把控制台里真正有用的投递日志挤掉。降级到 debug。
            log.debug("登录状态SSE连接已完成");
            loginStatusEmitters.remove(emitter);
        });

        emitter.onTimeout(() -> {
            log.debug("登录状态SSE连接超时");
            loginStatusEmitters.remove(emitter);
        });

        emitter.onError(e -> {
            log.error("登录状态SSE连接错误", e);
            loginStatusEmitters.remove(emitter);
        });

        try {
            boolean bossLoggedIn = playwrightManager.isLoggedIn("boss");
            boolean liepinLoggedIn = playwrightManager.isLoggedIn("liepin");
            boolean zhilianLoggedIn = playwrightManager.isLoggedIn("zhilian");

            emitter.send(SseEmitter.event()
                    .name("connected")
                    .data(Map.of(
                            "message", "已连接到登录状态推送",
                            "bossLoggedIn", bossLoggedIn,
                            "liepinLoggedIn", liepinLoggedIn,
                            "zhilianLoggedIn", zhilianLoggedIn
                    )));
        } catch (IOException e) {
            log.error("发送SSE连接消息失败", e);
        }

        return emitter;
    }

    private void sendLoginStatusChange(PlaywrightManager.LoginStatusChange change) {
        List<SseEmitter> deadEmitters = new CopyOnWriteArrayList<>();
        for (SseEmitter emitter : loginStatusEmitters) {
            try {
                emitter.send(SseEmitter.event()
                        .name("login-status")
                        .data(objectMapper.writeValueAsString(Map.of(
                                "platform", change.platform(),
                                "isLoggedIn", change.isLoggedIn(),
                                "timestamp", change.timestamp()
                        ))));
            } catch (Exception e) {
                if (e instanceof AsyncRequestNotUsableException ||
                        e instanceof ClientAbortException ||
                        (e.getCause() instanceof ClientAbortException) ||
                        (e instanceof IOException && String.valueOf(e.getMessage()).contains("中止了一个已建立的连接"))) {
                    log.debug("登录状态 SSE 客户端已断开，移除连接: {}", e.getMessage());
                    try { emitter.complete(); } catch (Exception ignored) {}
                } else {
                    log.error("发送登录状态消息失败", e);
                }
                deadEmitters.add(emitter);
            }
        }
        loginStatusEmitters.removeAll(deadEmitters);
    }

    /** 心跳 - 登录状态 SSE */
    @Scheduled(fixedRate = 30000)
    public void heartbeatLoginStatus() {
        if (loginStatusEmitters.isEmpty()) return;
        List<SseEmitter> deadEmitters = new CopyOnWriteArrayList<>();
        for (SseEmitter emitter : loginStatusEmitters) {
            try {
                emitter.send(SseEmitter.event().name("ping").data("keep-alive"));
            } catch (Exception e) {
                if (e instanceof AsyncRequestNotUsableException ||
                        e instanceof ClientAbortException ||
                        (e.getCause() instanceof ClientAbortException) ||
                        (e instanceof IOException && String.valueOf(e.getMessage()).contains("中止了一个已建立的连接"))) {
                    log.debug("登录状态 SSE 客户端已断开（心跳），移除连接: {}", e.getMessage());
                    try { emitter.complete(); } catch (Exception ignored) {}
                } else {
                    log.error("发送登录状态心跳失败", e);
                }
                deadEmitters.add(emitter);
            }
        }
        loginStatusEmitters.removeAll(deadEmitters);
    }
}
