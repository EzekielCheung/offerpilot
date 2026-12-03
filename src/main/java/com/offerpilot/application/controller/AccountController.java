package com.offerpilot.application.controller;

import com.offerpilot.application.entity.AccountEntity;
import com.offerpilot.application.service.AccountService;
import com.offerpilot.worker.manager.PlaywrightManager;
import com.offerpilot.worker.service.BossJobService;
import com.offerpilot.worker.service.LiepinJobService;
import com.offerpilot.worker.service.LiveActivityStore;
import com.offerpilot.worker.service.StartCooldown;
import com.offerpilot.worker.service.ZhilianJobService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 多账号管理 API。
 *
 * <p>同一平台可以有多个账号，但任一时刻只有一个激活账号——投递任务和浏览器会话都
 * 只认激活账号。切换前必须确认该平台没有在投递，避免把任务正在用的 Page 换掉。</p>
 */
@Slf4j
@RestController
@RequestMapping("/api/accounts")
@CrossOrigin(origins = "*")
@RequiredArgsConstructor
public class AccountController {

    private final AccountService accountService;
    private final PlaywrightManager playwrightManager;
    private final StartCooldown startCooldown;
    private final LiveActivityStore liveActivityStore;
    private final BossJobService bossJobService;
    private final LiepinJobService liepinJobService;
    private final ZhilianJobService zhilianJobService;

    @GetMapping
    public ResponseEntity<Map<String, Object>> list(@RequestParam(required = false) String platform) {
        try {
            List<AccountEntity> accounts = platform == null || platform.isBlank()
                    ? accountService.listAll()
                    : accountService.list(platform);
            List<Map<String, Object>> data = new ArrayList<>();
            for (AccountEntity a : accounts) {
                data.add(toDto(a));
            }
            return ResponseEntity.ok(Map.of("success", true, "data", data));
        } catch (Exception e) {
            return bad(e.getMessage());
        }
    }

    @GetMapping("/active")
    public ResponseEntity<Map<String, Object>> active(@RequestParam String platform) {
        try {
            AccountEntity a = accountService.getActive(platform);
            return ResponseEntity.ok(Map.of("success", true, "data", a == null ? Map.of() : toDto(a)));
        } catch (Exception e) {
            return bad(e.getMessage());
        }
    }

    /** 新建账号。传 cookieValue 可导入已有登录态；不传则新建后走扫码登录。 */
    @PostMapping
    public ResponseEntity<Map<String, Object>> create(@RequestBody Map<String, Object> body) {
        try {
            String platform = str(body.get("platform"));
            String name = str(body.get("name"));
            String cookieValue = str(body.get("cookieValue"));
            String remark = str(body.get("remark"));
            AccountEntity created = accountService.create(platform, name, cookieValue, remark);
            return ResponseEntity.ok(Map.of("success", true, "data", toDto(created)));
        } catch (Exception e) {
            return bad(e.getMessage());
        }
    }

    @PutMapping("/{id}")
    public ResponseEntity<Map<String, Object>> update(@PathVariable long id,
                                                       @RequestBody Map<String, Object> body) {
        try {
            boolean ok = accountService.update(id, str(body.get("name")), str(body.get("remark")));
            return ResponseEntity.ok(Map.of("success", ok,
                    "message", ok ? "账号信息已更新" : "账号不存在"));
        } catch (Exception e) {
            return bad(e.getMessage());
        }
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Map<String, Object>> delete(@PathVariable long id) {
        try {
            AccountEntity a = accountService.get(id);
            if (a != null && isRunning(a.getPlatform())) {
                return ResponseEntity.ok(Map.of("success", false,
                        "message", "请先停止该平台的投递任务，再删除账号"));
            }
            boolean ok = accountService.delete(id);
            return ResponseEntity.ok(Map.of("success", ok,
                    "message", ok ? "账号已删除" : "激活中的账号或最后一个账号不能删除"));
        } catch (Exception e) {
            return bad(e.getMessage());
        }
    }

    /** 切换激活账号：先确保平台空闲，再切浏览器 profile */
    @PostMapping("/{id}/activate")
    public ResponseEntity<Map<String, Object>> activate(@PathVariable long id) {
        try {
            AccountEntity a = accountService.get(id);
            if (a == null) {
                return ResponseEntity.ok(Map.of("success", false, "message", "账号不存在"));
            }
            if (a.isActive()) {
                return ResponseEntity.ok(Map.of("success", true, "message", "该账号已是当前账号"));
            }
            if (isRunning(a.getPlatform())) {
                return ResponseEntity.ok(Map.of("success", false,
                        "message", "请先停止该平台的投递任务，再切换账号"));
            }
            Long previousId = a.isActive() ? null : currentActiveId(a.getPlatform());
            accountService.activate(id);
            try {
                playwrightManager.switchAccount(a.getPlatform(), id);
            } catch (Exception switchError) {
                // 浏览器切失败就回滚数据库，避免"库里是新号、浏览器还在旧号"这种最难排查的状态
                if (previousId != null) {
                    accountService.activate(previousId);
                }
                throw switchError;
            }
            liveActivityStore.clear(a.getPlatform());
            return ResponseEntity.ok(Map.of("success", true,
                    "message", "已切换到账号「" + a.getName() + "」"));
        } catch (Exception e) {
            log.error("切换账号失败", e);
            return bad(e.getMessage());
        }
    }

    /** 打开该平台的登录页让用户扫码；若不是当前账号则先切换 */
    @PostMapping("/{id}/login")
    public ResponseEntity<Map<String, Object>> login(@PathVariable long id) {
        try {
            AccountEntity a = accountService.get(id);
            if (a == null) {
                return ResponseEntity.ok(Map.of("success", false, "message", "账号不存在"));
            }
            if (isRunning(a.getPlatform())) {
                return ResponseEntity.ok(Map.of("success", false,
                        "message", "请先停止该平台的投递任务，再登录其他账号"));
            }
            if (!a.isActive()) {
                Long previousId = currentActiveId(a.getPlatform());
                accountService.activate(id);
                try {
                    playwrightManager.switchAccount(a.getPlatform(), id);
                } catch (Exception switchError) {
                    if (previousId != null) {
                        accountService.activate(previousId);
                    }
                    throw switchError;
                }
                liveActivityStore.clear(a.getPlatform());
            }
            switch (a.getPlatform()) {
                case "boss" -> playwrightManager.triggerBossLogin();
                case "liepin" -> playwrightManager.triggerLiepinLogin();
                case "zhilian" -> playwrightManager.triggerZhilianLogin();
                default -> throw new IllegalArgumentException("不支持的平台: " + a.getPlatform());
            }
            // 状态交给登录监控如实更新：扫码成功后自动写 logged_in 并落库 Cookie。
            // 这里不再强制写 logged_out，否则会和随后到来的成功状态打架。
            return ResponseEntity.ok(Map.of("success", true,
                    "message", "已打开「" + a.getName() + "」的登录页，请在浏览器中扫码"));
        } catch (Exception e) {
            log.error("触发账号登录失败", e);
            return bad(e.getMessage());
        }
    }

    /** 手动保存当前浏览器会话的 Cookie 到该账号 */
    @PostMapping("/{id}/save-cookie")
    public ResponseEntity<Map<String, Object>> saveCookie(@PathVariable long id) {
        try {
            AccountEntity a = accountService.get(id);
            if (a == null) {
                return ResponseEntity.ok(Map.of("success", false, "message", "账号不存在"));
            }
            if (!a.isActive()) {
                return ResponseEntity.ok(Map.of("success", false, "message", "只能保存当前账号的 Cookie"));
            }
            playwrightManager.saveCookiesToDb(a.getPlatform(), "手动保存");
            return ResponseEntity.ok(Map.of("success", true, "message", "登录态已保存到「" + a.getName() + "」"));
        } catch (Exception e) {
            return bad(e.getMessage());
        }
    }

    @PostMapping("/{id}/logout")
    public ResponseEntity<Map<String, Object>> logout(@PathVariable long id) {
        try {
            AccountEntity a = accountService.get(id);
            if (a == null || !a.isActive()) {
                return ResponseEntity.ok(Map.of("success", false, "message", "只能退出当前账号"));
            }
            if (isRunning(a.getPlatform())) {
                return ResponseEntity.ok(Map.of("success", false, "message", "请先停止投递任务"));
            }
            switch (a.getPlatform()) {
                case "boss" -> playwrightManager.clearBossCookies();
                case "liepin" -> playwrightManager.clearLiepinCookies();
                case "zhilian" -> playwrightManager.clearZhilianCookies();
                default -> throw new IllegalArgumentException("不支持的平台: " + a.getPlatform());
            }
            accountService.clearCookie(a.getPlatform(), "手动退出");
            accountService.markStatus(id, "logged_out");
            return ResponseEntity.ok(Map.of("success", true, "message", "已退出「" + a.getName() + "」"));
        } catch (Exception e) {
            return bad(e.getMessage());
        }
    }

    private Map<String, Object> toDto(AccountEntity a) {
        Map<String, Object> m = new HashMap<>();
        m.put("id", a.getId());
        m.put("platform", a.getPlatform());
        m.put("name", a.getName());
        m.put("remark", localizeRemark(a.getRemark()));
        m.put("active", a.isActive());
        m.put("status", a.getStatus());
        m.put("hasCookie", a.getCookieValue() != null && !a.getCookieValue().isBlank());
        m.put("banUntil", a.getBanUntil());
        m.put("banRemainingMs", Math.max(0L, a.getBanUntil() - System.currentTimeMillis()));
        m.put("banReason", a.getBanReason());
        m.put("lastUsedAt", a.getLastUsedAt());
        m.put("createdAt", a.getCreatedAt());
        m.put("updatedAt", a.getUpdatedAt());
        return m;
    }

    /** 历史库里存的是英文备注，展示时映射成中文，不必改数据库 */
    private static String localizeRemark(String remark) {
        if (remark == null) {
            return "";
        }
        return switch (remark.trim()) {
            case "manual save", "account save" -> "手动保存";
            case "manual logout" -> "手动退出";
            case "login success" -> "登录成功";
            case "seed" -> "初始化";
            case "migrated from cookie" -> "从旧登录态迁移";
            default -> remark;
        };
    }

    private Long currentActiveId(String platform) {
        AccountEntity current = accountService.getActive(platform);
        return current == null ? null : current.getId();
    }

    private boolean isRunning(String platform) {
        return switch (platform) {
            case "boss" -> bossJobService.isRunning();
            case "liepin" -> liepinJobService.isRunning();
            case "zhilian" -> zhilianJobService.isRunning();
            default -> false;
        };
    }

    private static String str(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private ResponseEntity<Map<String, Object>> bad(String message) {
        return ResponseEntity.ok(Map.of("success", false, "message", message == null ? "操作失败" : message));
    }
}
