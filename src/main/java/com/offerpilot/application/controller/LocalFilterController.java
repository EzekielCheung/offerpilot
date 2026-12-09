package com.offerpilot.application.controller;

import com.offerpilot.application.entity.LocalFilterConfigEntity;
import com.offerpilot.application.service.LocalFilterService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.HashMap;
import java.util.Map;

/**
 * 本地判定配置接口（三个平台共用一套）。
 *
 * <p>站点层已经不再下发筛选参数，投递前的所有筛选（学历/经验/规模/薪资/活跃度/黑名单/方向闸门）
 * 都由这套配置在本地判定。前端「本地判定」页面读写这里。</p>
 */
@Slf4j
@RestController
@RequestMapping("/api/local-filter")
@CrossOrigin(origins = "*")
@RequiredArgsConstructor
public class LocalFilterController {

    private final LocalFilterService localFilterService;

    /** 读取当前生效的本地判定配置 */
    @GetMapping
    public ResponseEntity<Map<String, Object>> get() {
        Map<String, Object> response = new HashMap<>();
        try {
            response.put("success", true);
            response.put("data", localFilterService.get());
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("读取本地判定配置失败", e);
            response.put("success", false);
            response.put("message", "读取本地判定配置失败: " + e.getMessage());
            return ResponseEntity.internalServerError().body(response);
        }
    }

    /** 保存本地判定配置（单行 upsert） */
    @PostMapping
    public ResponseEntity<Map<String, Object>> save(@RequestBody LocalFilterConfigEntity entity) {
        Map<String, Object> response = new HashMap<>();
        try {
            LocalFilterConfigEntity saved = localFilterService.save(entity);
            response.put("success", true);
            response.put("data", saved);
            response.put("message", "本地判定配置已保存");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("保存本地判定配置失败", e);
            response.put("success", false);
            response.put("message", "保存失败: " + e.getMessage());
            return ResponseEntity.internalServerError().body(response);
        }
    }
}
