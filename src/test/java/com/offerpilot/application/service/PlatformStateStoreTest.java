package com.offerpilot.application.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 结构化状态存储：建表、读写、旧数据迁移。
 *
 * <p>用内存 SQLite 跑真实 SQL（不是 mock JdbcTemplate），因为这里要验证的正是
 * DDL 和 UPSERT 在 SQLite 方言下能不能跑通——mock 掉就测不出"老库升级"这类问题。</p>
 */
class PlatformStateStoreTest {

    private JdbcTemplate jdbc;
    private ConfigService configService;
    private PlatformStateStore store;

    private java.io.File dbFile;

    @BeforeEach
    void setUp() throws Exception {
        // 用临时文件库而不是 :memory:：DriverManagerDataSource 每次 getConnection
        // 都是新连接，内存库在最后一个连接关闭时就被销毁，跨连接读写会拿到空库。
        dbFile = java.io.File.createTempFile("offerpilot-state-test", ".db");
        dbFile.deleteOnExit();
        DriverManagerDataSource ds = new DriverManagerDataSource();
        ds.setDriverClassName("org.sqlite.JDBC");
        ds.setUrl("jdbc:sqlite:" + dbFile.getAbsolutePath());
        jdbc = new JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE config (id INTEGER PRIMARY KEY AUTOINCREMENT, "
                + "config_key TEXT, config_value TEXT)");
        configService = mock(ConfigService.class);
        store = new PlatformStateStore(jdbc, configService);
        store.init();
    }

    @Test
    @DisplayName("启动时建表，读写任务状态")
    void createTablesAndReadWriteRunState() {
        assertNull(store.readRunState("boss"));
        store.saveRunState("boss", "running", 1000L, 0L, "原因里有|竖线也原样保留");

        PlatformStateStore.RunState st = store.readRunState("boss");
        assertNotNull(st);
        assertEquals("running", st.state);
        assertEquals(1000L, st.startedAt);
        assertEquals(0L, st.finishedAt);
        assertEquals("原因里有|竖线也原样保留", st.reason);
    }

    @Test
    @DisplayName("再次写入是覆盖而非重复插入（UPSERT）")
    void upsertOverwrites() {
        store.saveRunState("boss", "running", 1000L, 0L, "");
        store.saveRunState("boss", "finished", 1000L, 2000L, "done");

        PlatformStateStore.RunState st = store.readRunState("boss");
        assertEquals("finished", st.state);
        assertEquals(2000L, st.finishedAt);
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM platform_run_state WHERE platform='boss'", Integer.class);
        assertEquals(1, count);
    }

    @Test
    @DisplayName("旧 config 管道字符串被迁移，且 reason 不再被截断/转义")
    void migratesLegacyConfig() {
        when(configService.getConfigValue("TASK_STATE_liepin"))
                .thenReturn("stopped|1111|2222|手动停止|原因带竖线");
        when(configService.getConfigValue("BAN_COOLDOWN_liepin"))
                .thenReturn("9999|账号被限制|原因");

        PlatformStateStore fresh = new PlatformStateStore(jdbc, configService);
        fresh.init();

        PlatformStateStore.RunState st = fresh.readRunState("liepin");
        assertNotNull(st);
        assertEquals("stopped", st.state);
        assertEquals(1111L, st.startedAt);
        assertEquals("手动停止|原因带竖线", st.reason);

        PlatformStateStore.BanState ban = fresh.readBan("liepin");
        assertNotNull(ban);
        assertEquals(9999L, ban.untilTs);
        assertEquals("账号被限制|原因", ban.reason);
    }

    @Test
    @DisplayName("新表已有数据时不被旧 config 覆盖")
    void migrationDoesNotOverwriteNewData() {
        store.saveRunState("boss", "finished", 1L, 2L, "新数据");
        when(configService.getConfigValue("TASK_STATE_boss"))
                .thenReturn("running|999|0|旧数据");

        PlatformStateStore fresh = new PlatformStateStore(jdbc, configService);
        fresh.init();

        assertEquals("新数据", fresh.readRunState("boss").reason);
    }

    @Test
    @DisplayName("封禁冷却清除后不再残留")
    void clearBan() {
        store.saveBan("zhilian", System.currentTimeMillis() + 60_000L, "403");
        assertNotNull(store.readBan("zhilian"));
        store.clearBan("zhilian");
        assertNull(store.readBan("zhilian"));
    }
}
