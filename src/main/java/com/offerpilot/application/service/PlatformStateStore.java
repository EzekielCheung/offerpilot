package com.offerpilot.application.service;

import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * 平台运行状态的结构化存储（任务状态 + 封禁冷却）。
 *
 * <p><b>为什么要建表（2026-12-03）：</b>原先这些状态全塞在通用 config 表里，
 * 用管道符拼字符串：{@code TASK_state|startedAt|finishedAt|reason}、
 * {@code BAN_until|reason}。三个问题：</p>
 * <ol>
 *   <li>reason 里的 {@code |} 得手动 replace 成 {@code /}，数据被悄悄改写；</li>
 *   <li>读取靠 split 位置，加一个字段就要改所有解析处，老数据还会错位；</li>
 *   <li>查询/统计/排查都只能 LIKE，没法按时间排序或直接看某个字段。</li>
 * </ol>
 *
 * <p><b>做法：</b>两张专表，各字段独立列。用 {@code CREATE TABLE IF NOT EXISTS}
 * 启动即建，幂等、不影响老库（项目 sql.init.mode=never，库文件带表结构，
 * 所以必须自己建）。旧 config 数据一次性迁移进新表——迁移只在"新表没有该平台记录"
 * 时进行，不覆盖新数据，所以升级/回滚都不丢状态。</p>
 *
 * <p>{@link TaskStateStore} 与 {@link StartCooldown} 只把内部读写换到这里，
 * 公共 API 一个字不变，调用方（三个 JobService、三个 Controller）无感知。</p>
 */
@Slf4j
@Component
public class PlatformStateStore {

    private final JdbcTemplate jdbc;
    private final ConfigService configService;
    /** 账号作用域；测试里用两参构造时不注入，退化为按平台隔离 */
    private final AccountScope accountScope;

    public PlatformStateStore(JdbcTemplate jdbc, ConfigService configService) {
        this(jdbc, configService, null);
    }

    @Autowired
    public PlatformStateStore(JdbcTemplate jdbc, ConfigService configService, AccountScope accountScope) {
        this.jdbc = jdbc;
        this.configService = configService;
        this.accountScope = accountScope;
    }

    /** 运行状态/封禁冷却的 key：默认账号沿用 platform，新账号用 platform#id */
    private String scope(String platform) {
        return accountScope == null ? platform : accountScope.key(platform);
    }

    private static final String[] PLATFORMS = {"boss", "liepin", "zhilian"};
    private static final String TASK_PREFIX = "TASK_STATE_";
    private static final String BAN_PREFIX = "BAN_COOLDOWN_";

    @PostConstruct
    public void init() {
        try {
            jdbc.execute("CREATE TABLE IF NOT EXISTS platform_run_state ("
                    + "platform TEXT PRIMARY KEY, "
                    + "state TEXT NOT NULL, "
                    + "started_at INTEGER NOT NULL DEFAULT 0, "
                    + "finished_at INTEGER NOT NULL DEFAULT 0, "
                    + "reason TEXT NOT NULL DEFAULT '')");
            jdbc.execute("CREATE TABLE IF NOT EXISTS platform_ban ("
                    + "platform TEXT PRIMARY KEY, "
                    + "until_ts INTEGER NOT NULL DEFAULT 0, "
                    + "reason TEXT NOT NULL DEFAULT '')");
            migrateLegacy();
            log.info("平台状态表已就绪（platform_run_state / platform_ban）");
        } catch (Exception e) {
            // 建表失败不能挡住应用启动；降级为旧 config 读写仍可用
            log.warn("平台状态表初始化失败，沿用旧 config 存储: {}", e.getMessage());
        }
    }

    /** 把老库 config 表里的管道字符串搬进新表；只在目标平台尚无记录时写 */
    private void migrateLegacy() {
        for (String platform : PLATFORMS) {
            try {
                String raw = configService.getConfigValue(TASK_PREFIX + platform);
                if (raw != null && !raw.isBlank()) {
                    Integer count = jdbc.queryForObject(
                            "SELECT COUNT(*) FROM platform_run_state WHERE platform=?", Integer.class, scope(platform));
                    if (count != null && count == 0) {
                        String[] p = raw.split("\\|", 4);
                        saveRunState(platform,
                                p.length > 0 ? p[0] : "",
                                p.length > 1 ? parseLong(p[1]) : 0L,
                                p.length > 2 ? parseLong(p[2]) : 0L,
                                p.length > 3 ? p[3] : "");
                        log.info("[{}] 已迁移旧任务状态到结构化表", platform);
                    }
                }
                String banRaw = configService.getConfigValue(BAN_PREFIX + platform);
                if (banRaw != null && !banRaw.isBlank()) {
                    Integer c = jdbc.queryForObject(
                            "SELECT COUNT(*) FROM platform_ban WHERE platform=?", Integer.class, scope(platform));
                    if (c != null && c == 0) {
                        String[] bp = banRaw.split("\\|", 2);
                        saveBan(platform, bp.length > 0 ? parseLong(bp[0]) : 0L,
                                bp.length > 1 ? bp[1] : "");
                        log.info("[{}] 已迁移旧封禁冷却到结构化表", platform);
                    }
                }
            } catch (Exception e) {
                log.warn("[{}] 迁移旧状态失败（忽略，不影响启动）: {}", platform, e.getMessage());
            }
        }
    }

    // ===== 任务状态 =====

    public void saveRunState(String platform, String state, long startedAt, long finishedAt, String reason) {
        try {
            jdbc.update("INSERT OR REPLACE INTO platform_run_state"
                            + "(platform,state,started_at,finished_at,reason) VALUES(?,?,?,?,?)",
                    scope(platform), state, startedAt, finishedAt, clamp(reason));
        } catch (Exception e) {
            log.debug("[{}] 写结构化任务状态失败: {}", platform, e.getMessage());
        }
    }

    public RunState readRunState(String platform) {
        try {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT state,started_at,finished_at,reason FROM platform_run_state WHERE platform=?",
                    scope(platform));
            if (!rows.isEmpty()) {
                Map<String, Object> row = rows.get(0);
                RunState st = new RunState();
                st.state = String.valueOf(row.getOrDefault("state", ""));
                st.startedAt = toLong(row.get("started_at"));
                st.finishedAt = toLong(row.get("finished_at"));
                st.reason = String.valueOf(row.getOrDefault("reason", ""));
                return st;
            }
        } catch (Exception e) {
            log.debug("[{}] 读结构化任务状态失败: {}", platform, e.getMessage());
        }
        // 兼容降级：新表没有时读旧 config（例如建表失败的场景）
        String raw = configService.getConfigValue(TASK_PREFIX + platform);
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String[] p = raw.split("\\|", 4);
        RunState st = new RunState();
        st.state = p.length > 0 ? p[0] : "";
        st.startedAt = p.length > 1 ? parseLong(p[1]) : 0L;
        st.finishedAt = p.length > 2 ? parseLong(p[2]) : 0L;
        st.reason = p.length > 3 ? p[3] : "";
        return st;
    }

    // ===== 封禁冷却 =====

    public void saveBan(String platform, long untilTs, String reason) {
        try {
            jdbc.update("INSERT OR REPLACE INTO platform_ban(platform,until_ts,reason) VALUES(?,?,?)",
                    scope(platform), untilTs, clamp(reason));
        } catch (Exception e) {
            log.debug("[{}] 写结构化封禁冷却失败: {}", platform, e.getMessage());
        }
    }

    public BanState readBan(String platform) {
        try {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT until_ts,reason FROM platform_ban WHERE platform=?", scope(platform));
            if (!rows.isEmpty()) {
                Map<String, Object> row = rows.get(0);
                BanState st = new BanState();
                st.untilTs = toLong(row.get("until_ts"));
                st.reason = String.valueOf(row.getOrDefault("reason", ""));
                return st;
            }
        } catch (Exception e) {
            log.debug("[{}] 读结构化封禁冷却失败: {}", platform, e.getMessage());
        }
        String raw = configService.getConfigValue(BAN_PREFIX + platform);
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String[] p = raw.split("\\|", 2);
        BanState st = new BanState();
        st.untilTs = p.length > 0 ? parseLong(p[0]) : 0L;
        st.reason = p.length > 1 ? p[1] : "";
        return st;
    }

    public void clearBan(String platform) {
        try {
            jdbc.update("DELETE FROM platform_ban WHERE platform=?", scope(platform));
        } catch (Exception e) {
            log.debug("[{}] 清除结构化封禁冷却失败: {}", platform, e.getMessage());
        }
    }

    // ===== 工具 =====

    private static String clamp(String s) {
        if (s == null) {
            return "";
        }
        return s.length() > 120 ? s.substring(0, 120) : s;
    }

    private static long parseLong(String s) {
        try {
            return Long.parseLong(s.trim());
        } catch (Exception e) {
            return 0L;
        }
    }

    private static long toLong(Object v) {
        if (v instanceof Number n) {
            return n.longValue();
        }
        return parseLong(String.valueOf(v));
    }

    public static class RunState {
        public String state;
        public long startedAt;
        public long finishedAt;
        public String reason;
    }

    public static class BanState {
        public long untilTs;
        public String reason;
    }
}
