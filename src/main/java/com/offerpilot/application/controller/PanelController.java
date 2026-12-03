package com.offerpilot.application.controller;

import com.offerpilot.worker.manager.PlaywrightManager;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeoutException;

/**
 * 内嵌浏览器画面的接口。
 *
 * <p>桌面客户端把三个平台的浏览器启动在屏幕外，用户通过这个接口看到画面、
 * 用鼠标点/拖，必要时把真实窗口拉回屏幕。浏览器版网页也能调（同源 + CORS 全开），
 * 只是没有客户端窗口来承载这些画面。</p>
 *
 * <p>状态码约定（前端据此决定是重试还是提示）：
 * <ul>
 *   <li>200 —— 正常，截图直接是 JPEG 字节流；</li>
 *   <li>409 —— 该平台浏览器没启动；</li>
 *   <li>504 —— 平台正忙（投递任务占着线程，画面请求排不上），前端应降低刷新频率；</li>
 *   <li>503 —— 其他失败（页面正在导航、浏览器崩了）。</li>
 * </ul>
 * </p>
 */
@Slf4j
@RestController
@RequestMapping("/api/panel")
public class PanelController {

    private static final List<String> PLATFORMS = List.of("boss", "liepin", "zhilian");
    private static final Set<String> PLATFORM_SET = Set.copyOf(PLATFORMS);

    private final PlaywrightManager playwrightManager;

    public PanelController(PlaywrightManager playwrightManager) {
        this.playwrightManager = playwrightManager;
    }

    /** 三个平台的状态：是否运行、当前页面、是否需要用户介入（登录/验证） */
    @GetMapping("/state")
    public Map<String, Object> state() {
        Map<String, Object> result = new LinkedHashMap<>();
        for (String platform : PLATFORMS) {
            result.put(platform, playwrightManager.panelState(platform));
        }
        return result;
    }

    /** 截一帧 JPEG。前端按固定间隔轮询，内容不缓存。 */
    @GetMapping(value = "/{platform}/shot", produces = MediaType.IMAGE_JPEG_VALUE)
    public ResponseEntity<byte[]> shot(@PathVariable String platform,
                                       @RequestParam(defaultValue = "62") int quality) {
        if (!PLATFORM_SET.contains(platform)) {
            return ResponseEntity.badRequest().build();
        }
        try {
            byte[] jpeg = playwrightManager.panelScreenshot(platform, quality);
            if (jpeg == null || jpeg.length == 0) {
                return ResponseEntity.status(503).build();
            }
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.IMAGE_JPEG)
                    .body(jpeg);
        } catch (TimeoutException e) {
            return ResponseEntity.status(504).build();
        } catch (IllegalStateException e) {
            return ResponseEntity.status(409).build();
        } catch (Exception e) {
            log.debug("[panel] 截图失败[{}]: {}", platform, e.getMessage());
            return ResponseEntity.status(503).build();
        }
    }

    /** 转发一次点击。坐标是页面 CSS 像素（与截图同尺度）。 */
    @PostMapping("/{platform}/click")
    public ResponseEntity<Map<String, Object>> click(@PathVariable String platform,
                                                     @RequestBody Map<String, Object> body) {
        if (!PLATFORM_SET.contains(platform)) {
            return badRequest();
        }
        try {
            playwrightManager.panelClick(platform, asDouble(body.get("x")), asDouble(body.get("y")));
            return ResponseEntity.ok(Map.of("ok", true));
        } catch (Exception e) {
            return failure(platform, "click", e);
        }
    }

    /** 转发一次拖拽（滑块验证）。起止点都由用户在画面上给出。 */
    @PostMapping("/{platform}/drag")
    public ResponseEntity<Map<String, Object>> drag(@PathVariable String platform,
                                                    @RequestBody Map<String, Object> body) {
        if (!PLATFORM_SET.contains(platform)) {
            return badRequest();
        }
        try {
            playwrightManager.panelDrag(platform,
                    asDouble(body.get("fromX")), asDouble(body.get("fromY")),
                    asDouble(body.get("toX")), asDouble(body.get("toY")));
            return ResponseEntity.ok(Map.of("ok", true));
        } catch (Exception e) {
            return failure(platform, "drag", e);
        }
    }

    /** 把真实浏览器窗口移回屏幕 / 移到屏幕外 */
    @PostMapping("/{platform}/visible")
    public ResponseEntity<Map<String, Object>> visible(@PathVariable String platform,
                                                       @RequestBody Map<String, Object> body) {
        if (!PLATFORM_SET.contains(platform)) {
            return badRequest();
        }
        boolean visible = !Boolean.FALSE.equals(body.get("visible"));
        try {
            boolean ok = playwrightManager.panelSetVisible(platform, visible);
            return ResponseEntity.ok(Map.of("ok", ok, "visible", visible));
        } catch (Exception e) {
            return failure(platform, "visible", e);
        }
    }

    /** 用户已经看过这个平台的画面，撤掉"需要介入"标记，客户端不再自动弹窗 */
    @PostMapping("/{platform}/seen")
    public ResponseEntity<Map<String, Object>> seen(@PathVariable String platform) {
        if (!PLATFORM_SET.contains(platform)) {
            return badRequest();
        }
        playwrightManager.clearPanelAttention(platform);
        return ResponseEntity.ok(Map.of("ok", true));
    }

    private ResponseEntity<Map<String, Object>> failure(String platform, String action, Exception e) {
        if (e instanceof TimeoutException) {
            return ResponseEntity.status(504).body(Map.of("ok", false, "error", "平台正忙，请稍后再试"));
        }
        log.debug("[panel] {} 失败[{}]: {}", action, platform, e.getMessage());
        return ResponseEntity.status(503).body(Map.of("ok", false, "error", String.valueOf(e.getMessage())));
    }

    private ResponseEntity<Map<String, Object>> badRequest() {
        return ResponseEntity.badRequest().body(Map.of("ok", false, "error", "未知平台"));
    }

    private static double asDouble(Object value) {
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        return Double.parseDouble(String.valueOf(value));
    }
}
