package com.offerpilot.worker.panel;

import com.offerpilot.worker.manager.PlaywrightManager;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * 把 CDP 的 screencast 帧分发给页面上挂着的 SSE 连接。
 *
 * <p>一个平台只有一条 CDP 帧流：第一个订阅者进来时启动，最后一个离开时停止。
 * 这样不会有两个标签页各开一条流、把 Playwright 线程白白拖慢。</p>
 */
@Slf4j
@Component
public class ScreencastService {

    private final PlaywrightManager playwrightManager;

    private final Map<String, List<Consumer<String>>> subscribers = new ConcurrentHashMap<>();
    private final Map<String, Boolean> active = new ConcurrentHashMap<>();

    public ScreencastService(PlaywrightManager playwrightManager) {
        this.playwrightManager = playwrightManager;
    }

    /** 订阅一帧一帧的 JPEG base64；返回的 consumer 必须传给 unsubscribe */
    public void subscribe(String platform, Consumer<String> consumer) {
        subscribers.computeIfAbsent(platform, key -> new CopyOnWriteArrayList<>()).add(consumer);
        if (active.putIfAbsent(platform, Boolean.TRUE) == null) {
            try {
                playwrightManager.startScreencast(platform, frame -> broadcast(platform, frame));
                log.info("[{}] 实时画面流已启动", platform);
            } catch (Exception e) {
                active.remove(platform);
                log.warn("[{}] 实时画面流启动失败，前端会退回截图轮询: {}", platform, e.getMessage());
            }
        }
    }

    public void unsubscribe(String platform, Consumer<String> consumer) {
        List<Consumer<String>> list = subscribers.get(platform);
        if (list != null) {
            list.remove(consumer);
            if (!list.isEmpty()) {
                return;
            }
        }
        subscribers.remove(platform);
        if (active.remove(platform) != null) {
            try {
                playwrightManager.stopScreencast(platform);
                log.info("[{}] 实时画面流已停止", platform);
            } catch (Exception e) {
                log.debug("[{}] 停止实时画面流失败（忽略）: {}", platform, e.getMessage());
            }
        }
    }

    private void broadcast(String platform, String frame) {
        List<Consumer<String>> list = subscribers.get(platform);
        if (list == null) {
            return;
        }
        for (Consumer<String> consumer : list) {
            try {
                consumer.accept(frame);
            } catch (Exception ignore) {
                // 某个浏览器标签页关掉了，不影响其他订阅者
            }
        }
    }
}
