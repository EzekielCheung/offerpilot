package com.offerpilot.application.service;

import com.offerpilot.application.entity.AccountEntity;
import com.offerpilot.worker.service.StartCooldown;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * 多账号存储：旧 Cookie 迁移、激活切换、状态隔离。
 *
 * <p>同样用临时文件 SQLite 跑真实 SQL，验证的是 DDL、部分唯一索引和作用域 key，
 * mock 掉 JdbcTemplate 就测不出"两个账号的封禁串到一起"这类问题。</p>
 */
class AccountServiceTest {

    private JdbcTemplate jdbc;
    private AccountService accountService;
    private java.io.File dbFile;

    @BeforeEach
    void setUp() throws Exception {
        dbFile = java.io.File.createTempFile("offerpilot-account-test", ".db");
        dbFile.deleteOnExit();
        DriverManagerDataSource ds = new DriverManagerDataSource();
        ds.setDriverClassName("org.sqlite.JDBC");
        ds.setUrl("jdbc:sqlite:" + dbFile.getAbsolutePath());
        jdbc = new JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE config (id INTEGER PRIMARY KEY AUTOINCREMENT, "
                + "config_key TEXT, config_value TEXT)");
        jdbc.execute("CREATE TABLE cookie (id INTEGER PRIMARY KEY AUTOINCREMENT, platform VARCHAR(50), "
                + "cookie_value TEXT, remark TEXT, created_at DATETIME, updated_at DATETIME)");
        jdbc.execute("CREATE UNIQUE INDEX idx_cookie_platform ON cookie(platform)");
        jdbc.update("INSERT INTO cookie(platform,cookie_value,remark) VALUES('boss','[{\"name\":\"bst\"}]','旧登录态')");
        accountService = new AccountService(jdbc);
        accountService.init();
    }

    @Test
    @DisplayName("旧 Cookie 迁移成默认账号并沿用空 profile 后缀")
    void migratesLegacyCookie() {
        AccountEntity boss = accountService.getActive("boss");
        assertNotNull(boss);
        assertEquals(AccountService.DEFAULT_NAME, boss.getName());
        assertEquals("[{\"name\":\"bst\"}]", boss.getCookieValue());
        assertTrue(AccountService.isDefaultProfile(boss));

        // 没有旧 cookie 的平台也要有一个可用默认账号
        for (String platform : List.of("liepin", "zhilian")) {
            assertNotNull(accountService.getActive(platform), platform);
        }
    }

    @Test
    @DisplayName("新建账号后用独立 profile，激活时同平台只留一个 active")
    void createAndActivate() {
        AccountEntity second = accountService.create("boss", "副号", "", "测试");
        assertFalse(second.isActive());
        assertFalse(AccountService.isDefaultProfile(second));
        assertEquals("-a" + second.getId(), second.getProfileDir());

        assertTrue(accountService.activate(second.getId()));
        assertEquals(second.getId(), accountService.getActive("boss").getId());
        Integer activeCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM account WHERE platform='boss' AND is_active=1", Integer.class);
        assertEquals(1, activeCount);
    }

    @Test
    @DisplayName("Cookie 读写只落在当前激活账号上")
    void cookieTargetsActiveAccountOnly() {
        long defaultId = accountService.getActive("boss").getId();
        AccountEntity second = accountService.create("boss", "副号", "", "");
        accountService.activate(second.getId());

        assertTrue(accountService.saveCookie("boss", "[new]", "切号后保存"));
        assertEquals("[new]", accountService.get(second.getId()).getCookieValue());
        assertEquals("[{\"name\":\"bst\"}]", accountService.get(defaultId).getCookieValue());

        assertTrue(accountService.clearCookie("boss", "logout"));
        assertEquals("", accountService.get(second.getId()).getCookieValue());
    }

    @Test
    @DisplayName("激活账号和最后一个账号不能删除")
    void deleteGuards() {
        long defaultId = accountService.getActive("boss").getId();
        AccountEntity second = accountService.create("boss", "副号", "", "");

        assertFalse(accountService.delete(defaultId), "激活中的账号不能删");
        assertTrue(accountService.delete(second.getId()));

        // 把默认账号切成非激活再建一个新号，此时删掉新号后不能删最后一个
        AccountEntity third = accountService.create("boss", "第三个", "", "");
        accountService.activate(third.getId());
        accountService.activate(defaultId);
        assertTrue(accountService.delete(third.getId()));
        assertFalse(accountService.delete(defaultId), "最后一个账号不能删");
    }

    @Test
    @DisplayName("运行状态与封禁按账号隔离，默认账号沿用旧 key")
    void stateIsolationBetweenAccounts() {
        AccountScope scope = new AccountScope(accountService);
        PlatformStateStore store = new PlatformStateStore(jdbc, mock(ConfigService.class), scope);
        store.init();

        long defaultId = accountService.getActive("boss").getId();
        store.saveRunState("boss", "finished", 1L, 2L, "默认号跑完");
        assertEquals("默认号跑完", store.readRunState("boss").reason);

        AccountEntity second = accountService.create("boss", "副号", "", "");
        accountService.activate(second.getId());
        assertNull(store.readRunState("boss"), "新账号不应读到默认账号的运行状态");

        store.saveBan("boss", 9999L, "副号被封");
        assertEquals(9999L, store.readBan("boss").untilTs);
        assertEquals("副号被封", store.readBan("boss").reason);

        accountService.activate(defaultId);
        assertNull(store.readBan("boss"), "默认账号不应继承副号的封禁");
    }

    @Test
    @DisplayName("封禁冷却的内存镜像也按账号隔离，切号后立即可启动")
    void banCooldownMemoryIsAccountScoped() {
        long defaultId = accountService.getActive("boss").getId();
        AccountScope scope = new AccountScope(accountService);
        PlatformStateStore store = new PlatformStateStore(jdbc, mock(ConfigService.class), scope);
        store.init();
        StartCooldown cooldown = new StartCooldown(mock(ConfigService.class), store, accountService, scope);

        cooldown.markBanned("boss", 3_600_000L, "A 号被封");
        assertTrue(cooldown.banRemainingMs("boss") > 0);

        AccountEntity second = accountService.create("boss", "副号", "", "");
        accountService.activate(second.getId());
        assertEquals(0L, cooldown.banRemainingMs("boss"), "B 号不应继承 A 号的内存封禁镜像");

        accountService.activate(defaultId);
        assertTrue(cooldown.banRemainingMs("boss") > 0, "切回 A 号封禁仍然生效");
    }
}
