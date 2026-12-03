package com.offerpilot.application.service;

import lombok.extern.slf4j.Slf4j;
import org.apache.catalina.connector.ClientAbortException;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * SSE 连接池公共组件。
 *
 * <p><b>为什么要抽（2026-12-03）：</b>BossController 的进度推送、JobController 的登录状态
 * 推送，各维护一份 {@code CopyOnWriteArrayList<SseEmitter>}，并且把同一段
 * "发送 → 捕获 ClientAbortException / AsyncRequestNotUsableException /
 * '中止了一个已建立的连接' → 判定死连接 → 移除"的逻辑抄了两遍，加上 30 秒心跳
 * 又是两遍。浏览器断开的方式五花八门，这段判断少一个分支就会让死连接堆积、每次
 * 推送都多打一条 ERROR，把真正有用的投递日志挤掉。</p>
 *
 * <p>现在把连接池、断连判定、心跳收敛到这里；各 Controller 只负责决定"发什么事件"。
 * 每个逻辑通道（boss-progress / login-status）各持一个实例，互不干扰。</p>
 */
@Slf4j
@Component
public class SseEmitterRegistry {

    /** 该通道的名字，仅用于日志区分 */
    private final String channel;
    private final List<SseEmitter> emitters = new CopyOnWriteArrayList<>();

    /** Boss 进度通道（构造器注入用） */
    public SseEmitterRegistry() {
        this("default");
    }

    public SseEmitterRegistry(String channel) {
        this.channel = channel;
    }

    public SseEmitter create() {
        SseEmitter emitter = new SseEmitter(0L); // 0 = 永不超时
        emitters.add(emitter);
        emitter.onCompletion(() -> {
            log.debug("[{}] SSE连接已完成", channel);
            emitters.remove(emitter);
        });
        emitter.onTimeout(() -> {
            log.debug("[{}] SSE连接超时", channel);
            emitters.remove(emitter);
        });
        emitter.onError(e -> {
            log.debug("[{}] SSE连接错误: {}", channel, e.getMessage());
            emitters.remove(emitter);
        });
        return emitter;
    }

    public void remove(SseEmitter emitter) {
        emitters.remove(emitter);
    }

    public boolean isEmpty() {
        return emitters.isEmpty();
    }

    /** 向所有连接发送一个字符串事件；死连接自动清理。data 由调用方序列化好 */
    public void broadcast(String eventName, String data) {
        if (emitters.isEmpty()) {
            return;
        }
        List<SseEmitter> dead = new CopyOnWriteArrayList<>();
        for (SseEmitter emitter : emitters) {
            try {
                emitter.send(SseEmitter.event().name(eventName).data(data == null ? "" : data));
            } catch (Exception e) {
                handleDead(emitter, dead, e, "推送");
            }
        }
        emitters.removeAll(dead);
    }

    /** 30 秒心跳，保持连接不被中间代理掐断 */
    public void heartbeat() {
        if (emitters.isEmpty()) {
            return;
        }
        List<SseEmitter> dead = new CopyOnWriteArrayList<>();
        for (SseEmitter emitter : emitters) {
            try {
                emitter.send(SseEmitter.event().name("ping").data("keep-alive"));
            } catch (Exception e) {
                handleDead(emitter, dead, e, "心跳");
            }
        }
        emitters.removeAll(dead);
    }

    /** 统一的死连接判定——浏览器关闭、请求取消、Tomcat 中止连接都算正常断开 */
    private void handleDead(SseEmitter emitter, List<SseEmitter> dead, Exception e, String stage) {
        if (isClientGone(e)) {
            log.debug("[{}] SSE客户端已断开（{}），移除连接: {}", channel, stage, e.getMessage());
            try {
                emitter.complete();
            } catch (Exception ignored) {
            }
        } else {
            log.error("[{}] SSE{}失败", channel, stage, e);
        }
        dead.add(emitter);
    }

    private static boolean isClientGone(Throwable e) {
        if (e instanceof AsyncRequestNotUsableException || e instanceof ClientAbortException) {
            return true;
        }
        Throwable cause = e.getCause();
        if (cause instanceof ClientAbortException) {
            return true;
        }
        return e instanceof IOException && String.valueOf(e.getMessage()).contains("中止了一个已建立的连接");
    }
}
