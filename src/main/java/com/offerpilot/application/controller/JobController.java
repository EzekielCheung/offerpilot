package com.offerpilot.application.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.offerpilot.application.service.SseEmitterRegistry;
import com.offerpilot.worker.manager.PlaywrightManager;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.List;
import java.util.Map;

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

    /** 登录状态 SSE 连接池：断连判定与心跳由公共组件负责 */
    private final SseEmitterRegistry loginStatusEmitters = new SseEmitterRegistry("login-status");

    /** SSE - 登录状态变化推送（三平台共用） */
    @GetMapping(value = "/jobs/login-status/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamLoginStatus() {
        SseEmitter emitter = loginStatusEmitters.create();

        playwrightManager.addLoginStatusListener(this::sendLoginStatusChange);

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
        try {
            String json = objectMapper.writeValueAsString(Map.of(
                    "platform", change.platform(),
                    "isLoggedIn", change.isLoggedIn(),
                    "timestamp", change.timestamp()));
            loginStatusEmitters.broadcast("login-status", json);
        } catch (Exception e) {
            log.error("序列化登录状态消息失败", e);
        }
    }

    /** 心跳 - 登录状态 SSE */
    @Scheduled(fixedRate = 30000)
    public void heartbeatLoginStatus() {
        loginStatusEmitters.heartbeat();
    }
}
