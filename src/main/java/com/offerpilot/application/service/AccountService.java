package com.offerpilot.application.service;

import com.offerpilot.application.entity.AccountEntity;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.List;
import java.util.Set;

/**
 * 多账号存储与切换的权威组件。
 *
 * <p>启动时做三件事：建 account 表、把旧 cookie 表每个平台那一条记录迁成「默认账号」、
 * 保证每个平台至少有一个激活账号。迁移只在新表为空时做，不覆盖用户后来新增的数据。</p>
 *
 * <p>CookieService 继续保留原有公共 API，但内部读写都委托到这里，因此
 * PlaywrightManager 里那些 {@code cookieService.getCookieByPlatform("boss")} 调用
 * 会自动落到「当前激活账号」上，不需要改动 2000 多行的管理器。</p>
 *
 * <p><b>刻意不按账号隔离的部分：</b>投递去重集合仍按平台全局共享。同一家公司/HR
 * 已经被 A 号打过招呼，B 号就不该再投一遍——同 IP 下重复触达是比「少投几个岗位」
 * 严重得多的风险。运行状态、封禁冷却则按账号隔离，避免一个号被封拖死其他号。</p>
 *
 * <p><b>每日投递额度是账号级的：</b>上限来自站点给<b>单个账号</b>的配额，所以
 * {@code boss_data} / {@code zhilian_data} 各自带一列 {@code account_key}，
 * 统计"今天投了多少"时只算当前激活账号（换号即重新起算）。这条与去重集合的
 * 全局共享并不冲突：去重是"别重复打扰同一个人"，额度是"这个号还能发多少"。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AccountService {

    public static final Set<String> PLATFORMS = Set.of("boss", "liepin", "zhilian");
    public static final String DEFAULT_NAME = "默认账号";

    private final JdbcTemplate jdbc;

    private static final RowMapper<AccountEntity> MAPPER = (rs, rowNum) -> {
        AccountEntity a = new AccountEntity();
        a.setId(rs.getLong("id"));
        a.setPlatform(rs.getString("platform"));
        a.setName(rs.getString("name"));
        a.setCookieValue(rs.getString("cookie_value"));
        a.setRemark(rs.getString("remark"));
        a.setActive(rs.getInt("is_active") == 1);
        a.setProfileDir(rs.getString("profile_dir"));
        a.setStatus(rs.getString("status"));
        a.setBanUntil(rs.getLong("ban_until"));
        a.setBanReason(rs.getString("ban_reason"));
        a.setLastUsedAt(rs.getLong("last_used_at"));
        a.setCreatedAt(rs.getString("created_at"));
        a.setUpdatedAt(rs.getString("updated_at"));
        return a;
    };

    @PostConstruct
    public void init() {
        try {
            jdbc.execute("CREATE TABLE IF NOT EXISTS account ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                    + "platform TEXT NOT NULL, "
                    + "name TEXT NOT NULL, "
                    + "cookie_value TEXT NOT NULL DEFAULT '', "
                    + "remark TEXT NOT NULL DEFAULT '', "
                    + "is_active INTEGER NOT NULL DEFAULT 0, "
                    + "profile_dir TEXT NOT NULL DEFAULT '', "
                    + "status TEXT NOT NULL DEFAULT 'unknown', "
                    + "ban_until INTEGER NOT NULL DEFAULT 0, "
                    + "ban_reason TEXT NOT NULL DEFAULT '', "
                    + "last_used_at INTEGER NOT NULL DEFAULT 0, "
                    + "created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP, "
                    + "updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
            jdbc.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_account_platform_name "
                    + "ON account(platform, name)");
            // SQLite 支持部分索引：用它保证「同一平台只有一个激活账号」，比在代码里加锁可靠
            jdbc.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_account_one_active "
                    + "ON account(platform) WHERE is_active = 1");
            migrateLegacyCookies();
            ensureActiveAccount();
            log.info("账号表已就绪（account），共 {} 个账号", countAll());
        } catch (Exception e) {
            log.error("账号表初始化失败，多账号功能不可用: {}", e.getMessage(), e);
        }
    }

    /** 旧 cookie 表每平台一条记录 → 该平台的默认账号，profile 后缀留空以复用旧 profile */
    private void migrateLegacyCookies() {
        for (String platform : PLATFORMS) {
            try {
                Integer count = jdbc.queryForObject(
                        "SELECT COUNT(*) FROM account WHERE platform=?", Integer.class, platform);
                if (count != null && count > 0) {
                    continue;
                }
                List<AccountEntity> legacy = jdbc.query(
                        "SELECT cookie_value, remark FROM cookie WHERE platform=?", (rs, i) -> {
                            AccountEntity a = new AccountEntity();
                            a.setCookieValue(rs.getString("cookie_value"));
                            a.setRemark(rs.getString("remark"));
                            return a;
                        }, platform);
                String cookieValue = legacy.isEmpty() ? "" : nullToEmpty(legacy.get(0).getCookieValue());
                String remark = legacy.isEmpty() ? "从旧登录态迁移" : nullToEmpty(legacy.get(0).getRemark());
                jdbc.update("INSERT INTO account(platform,name,cookie_value,remark,is_active,profile_dir,status,"
                                + "created_at,updated_at) VALUES(?,?,?,?,1,'','unknown',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",
                        platform, DEFAULT_NAME, cookieValue, remark);
                log.info("[{}] 已迁移旧 Cookie 为默认账号（cookie 长度 {}）", platform, cookieValue.length());
            } catch (Exception e) {
                // 老库可能没有 cookie 表；这里失败也要继续给该平台建一个空默认账号
                try {
                    Integer c = jdbc.queryForObject(
                            "SELECT COUNT(*) FROM account WHERE platform=?", Integer.class, platform);
                    if (c == null || c == 0) {
                        jdbc.update("INSERT INTO account(platform,name,cookie_value,remark,is_active,profile_dir,status,"
                                        + "created_at,updated_at) VALUES(?,?,?,?,1,'','unknown',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",
                                platform, DEFAULT_NAME, "", "");
                    }
                } catch (Exception ignore) {
                    log.warn("[{}] 建默认账号失败: {}", platform, e.getMessage());
                }
            }
        }
    }

    private void ensureActiveAccount() {
        for (String platform : PLATFORMS) {
            Integer active = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM account WHERE platform=? AND is_active=1", Integer.class, platform);
            if (active != null && active > 0) {
                continue;
            }
            List<AccountEntity> all = list(platform);
            if (!all.isEmpty()) {
                jdbc.update("UPDATE account SET is_active=1, last_used_at=? WHERE id=?",
                        System.currentTimeMillis(), all.get(0).getId());
            }
        }
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }

    public List<AccountEntity> list(String platform) {
        requirePlatform(platform);
        return jdbc.query("SELECT * FROM account WHERE platform=? ORDER BY is_active DESC, id ASC", MAPPER, platform);
    }

    public List<AccountEntity> listAll() {
        return jdbc.query("SELECT * FROM account ORDER BY platform, is_active DESC, id ASC", MAPPER);
    }

    public AccountEntity get(Long id) {
        if (id == null) {
            return null;
        }
        List<AccountEntity> rows = jdbc.query("SELECT * FROM account WHERE id=?", MAPPER, id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public AccountEntity getActive(String platform) {
        requirePlatform(platform);
        List<AccountEntity> rows = jdbc.query(
                "SELECT * FROM account WHERE platform=? AND is_active=1", MAPPER, platform);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /**
     * 新建账号。新账号默认不激活，profile 后缀用 {@code -a<id>} 与旧 profile 隔离。
     */
    public AccountEntity create(String platform, String name, String cookieValue, String remark) {
        requirePlatform(platform);
        String cleanName = name == null ? "" : name.trim();
        if (cleanName.isEmpty()) {
            throw new IllegalArgumentException("账号名称不能为空");
        }
        Integer dup = jdbc.queryForObject(
                "SELECT COUNT(*) FROM account WHERE platform=? AND name=?", Integer.class, platform, cleanName);
        if (dup != null && dup > 0) {
            throw new IllegalArgumentException("该平台已存在同名账号：" + cleanName);
        }

        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO account(platform,name,cookie_value,remark,is_active,profile_dir,status,"
                            + "created_at,updated_at) VALUES(?,?,?,?,0,'','unknown',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, platform);
            ps.setString(2, cleanName);
            ps.setString(3, nullToEmpty(cookieValue));
            ps.setString(4, nullToEmpty(remark));
            return ps;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("新建账号失败：数据库未返回主键");
        }
        long id = key.longValue();
        jdbc.update("UPDATE account SET profile_dir=? WHERE id=?", "-a" + id, id);
        log.info("[{}] 新建账号 {}（id={}, profile 后缀=-a{}）", platform, cleanName, id, id);
        return get(id);
    }

    public boolean update(Long id, String name, String remark) {
        AccountEntity a = get(id);
        if (a == null) {
            return false;
        }
        String cleanName = name == null || name.isBlank() ? a.getName() : name.trim();
        jdbc.update("UPDATE account SET name=?, remark=?, updated_at=CURRENT_TIMESTAMP WHERE id=?",
                cleanName, remark == null ? a.getRemark() : remark, id);
        return true;
    }

    /** 删除账号：激活中的账号不能删（要先切到别的号），最后一个账号也不能删 */
    public boolean delete(Long id) {
        AccountEntity a = get(id);
        if (a == null || a.isActive()) {
            return false;
        }
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM account WHERE platform=?", Integer.class, a.getPlatform());
        if (count != null && count <= 1) {
            return false;
        }
        return jdbc.update("DELETE FROM account WHERE id=?", id) > 0;
    }

    /** 切换激活账号。数据库层用部分唯一索引保证同平台只有一个 active。 */
    @Transactional
    public boolean activate(Long id) {
        AccountEntity a = get(id);
        if (a == null) {
            return false;
        }
        jdbc.update("UPDATE account SET is_active=0 WHERE platform=?", a.getPlatform());
        jdbc.update("UPDATE account SET is_active=1, last_used_at=?, updated_at=CURRENT_TIMESTAMP WHERE id=?",
                System.currentTimeMillis(), id);
        log.info("[{}] 已切换账号：{}（id={}）", a.getPlatform(), a.getName(), id);
        return true;
    }

    /** 保存 Cookie 到当前激活账号（CookieService 的委托入口） */
    public boolean saveCookie(String platform, String cookieValue, String remark) {
        AccountEntity a = getActive(platform);
        if (a == null) {
            return false;
        }
        return jdbc.update("UPDATE account SET cookie_value=?, remark=?, updated_at=CURRENT_TIMESTAMP WHERE id=?",
                nullToEmpty(cookieValue), nullToEmpty(remark), a.getId()) > 0;
    }

    /** 清空当前激活账号的 Cookie */
    public boolean clearCookie(String platform, String remark) {
        AccountEntity a = getActive(platform);
        if (a == null) {
            return false;
        }
        return jdbc.update("UPDATE account SET cookie_value='', remark=?, updated_at=CURRENT_TIMESTAMP WHERE id=?",
                nullToEmpty(remark), a.getId()) > 0;
    }

    public void markStatus(Long id, String status) {
        if (id != null) {
            jdbc.update("UPDATE account SET status=?, updated_at=CURRENT_TIMESTAMP WHERE id=?", status, id);
        }
    }

    public void markBan(Long id, long until, String reason) {
        if (id != null) {
            jdbc.update("UPDATE account SET ban_until=?, ban_reason=?, updated_at=CURRENT_TIMESTAMP WHERE id=?",
                    until, nullToEmpty(reason), id);
        }
    }

    public void touch(Long id) {
        if (id != null) {
            jdbc.update("UPDATE account SET last_used_at=? WHERE id=?", System.currentTimeMillis(), id);
        }
    }

    public int countAll() {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM account", Integer.class);
        return n == null ? 0 : n;
    }

    /** 默认账号沿用旧 profile，状态 key 也沿用旧的 platform，保证升级后状态不丢 */
    public static boolean isDefaultProfile(AccountEntity account) {
        return account == null || account.getProfileDir() == null || account.getProfileDir().isBlank();
    }

    private static void requirePlatform(String platform) {
        if (platform == null || !PLATFORMS.contains(platform)) {
            throw new IllegalArgumentException("不支持的平台: " + platform);
        }
    }
}
