package com.offerpilot.application.controller;

import com.offerpilot.application.entity.BlacklistEntity;
import com.offerpilot.application.service.BlacklistService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 黑名单接口（多平台统一入口）。
 *
 * <p>路径形如 {@code /api/blacklist/{platform}}，platform 取 boss / liepin / zhilian。
 * Boss 原有的 {@code /api/boss/config/blacklist} 保持不动（前端在用），
 * 这里提供的是三个平台共用的一套，猎聘与智联走这里。
 */
@Slf4j
@RestController
@RequestMapping("/api/blacklist")
@CrossOrigin(origins = "*")
@RequiredArgsConstructor
public class BlacklistController {

    private final BlacklistService blacklistService;

    /**
     * 取某个平台的黑名单。
     *
     * <p>不带 type 时返回全部（前端按 type 分组渲染）；
     * 带 type 时只返回该类型。
     */
    @GetMapping("/{platform}")
    public ResponseEntity<Map<String, Object>> list(
            @PathVariable String platform,
            @RequestParam(required = false) String type) {
        Map<String, Object> response = new HashMap<>();
        try {
            List<BlacklistEntity> list = (type == null || type.isBlank())
                    ? blacklistService.listAll(platform)
                    : blacklistService.list(platform, type);
            response.put("success", true);
            response.put("data", list);
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("获取黑名单失败: platform={}, type={}", platform, type, e);
            response.put("success", false);
            response.put("message", "获取黑名单失败: " + e.getMessage());
            return ResponseEntity.internalServerError().body(response);
        }
    }

    /**
     * 新增一条黑名单。
     *
     * <p>请求体复用 {@link BlacklistEntity}，platform 以路径为准（避免两处不一致）。
     * type 缺省为 company——前端"公司黑名单"是最常用的一类。
     */
    @PostMapping("/{platform}")
    public ResponseEntity<Map<String, Object>> add(
            @PathVariable String platform,
            @RequestBody BlacklistEntity body) {
        Map<String, Object> response = new HashMap<>();
        try {
            String type = (body.getType() == null || body.getType().isBlank())
                    ? BlacklistService.TYPE_COMPANY
                    : body.getType();
            String value = body.getValue();

            if (value == null || value.isBlank()) {
                response.put("success", false);
                response.put("message", "黑名单内容不能为空");
                return ResponseEntity.badRequest().body(response);
            }

            boolean added = blacklistService.add(platform, type, value);
            response.put("success", added);
            response.put("message", added ? "已加入黑名单" : "该内容已在黑名单中");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("添加黑名单失败: platform={}", platform, e);
            response.put("success", false);
            response.put("message", "添加失败: " + e.getMessage());
            return ResponseEntity.internalServerError().body(response);
        }
    }

    /**
     * 按 id 删除。
     *
     * <p>删除条件带 platform，防止前端传错 id 时把别的平台的数据删掉。
     */
    @DeleteMapping("/{platform}/{id}")
    public ResponseEntity<Map<String, Object>> delete(
            @PathVariable String platform,
            @PathVariable Long id) {
        Map<String, Object> response = new HashMap<>();
        try {
            boolean removed = blacklistService.removeById(platform, id);
            response.put("success", removed);
            response.put("message", removed ? "已移出黑名单" : "未找到该记录");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("删除黑名单失败: platform={}, id={}", platform, id, e);
            response.put("success", false);
            response.put("message", "删除失败: " + e.getMessage());
            return ResponseEntity.internalServerError().body(response);
        }
    }
}
