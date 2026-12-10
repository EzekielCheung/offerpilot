package com.offerpilot.application.init;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.sqlite.SQLiteDataSource;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class DefaultPageConfigInitializerTest {
    @TempDir Path directory;
    private JdbcTemplate jdbc;
    private DefaultPageConfigInitializer initializer;
    /** 默认配置里预置的黑名单条数（随 page-config.json 变化，不再硬编码） */
    private int seededBlacklistSize;

    @BeforeEach
    void setup() throws Exception {
        SQLiteDataSource source = new SQLiteDataSource();
        source.setUrl("jdbc:sqlite:" + directory.resolve("test.db"));
        jdbc = new JdbcTemplate(source);
        ObjectMapper mapper = new ObjectMapper();
        Map<String, List<Map<String, Object>>> defaults;
        try (var input = new ClassPathResource("defaults/page-config.json").getInputStream()) {
            defaults = mapper.readValue(input, new TypeReference<>() {});
        }
        seededBlacklistSize = defaults.getOrDefault("boss_blacklist", List.of()).size();
        for (var table : defaults.entrySet()) {
            String columns = String.join(",", table.getValue().getFirst().keySet());
            jdbc.execute("CREATE TABLE " + table.getKey() + " (id INTEGER PRIMARY KEY," + columns + ")");
        }
        jdbc.execute("CREATE TABLE cookie (value TEXT)");
        jdbc.update("INSERT INTO cookie VALUES ('existing-session')");
        initializer = new DefaultPageConfigInitializer(jdbc, mapper);
    }

    @Test
    void seedsFreshDatabaseWithoutSessionsAndDoesNotRepeatOnRestart() throws Exception {
        initializer.run();
        assertEquals("上海", jdbc.queryForObject("SELECT city_code FROM boss_config", String.class));
        assertTrue(jdbc.queryForObject("SELECT keywords FROM boss_config", String.class).contains("大模型"));
        assertEquals(seededBlacklistSize,
                jdbc.queryForObject("SELECT COUNT(*) FROM boss_blacklist", Integer.class));
        assertEquals("existing-session", jdbc.queryForObject("SELECT value FROM cookie", String.class));
        jdbc.update("UPDATE boss_config SET city_code='用户修改的城市'");
        jdbc.update("DELETE FROM boss_blacklist");
        initializer.run();
        assertEquals("用户修改的城市", jdbc.queryForObject("SELECT city_code FROM boss_config", String.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM boss_blacklist", Integer.class),
                "用户主动清空黑名单后，重启不能再把默认值灌回来");
    }

    /**
     * 升级库（已有页面配置）不能被默认值覆盖，也不该补灌默认黑名单。
     *
     * <p>2026-12-10 修：原用例往 {@code ai} 表插一行来模拟"老库有数据"，
     * 但 {@code ai} 早已不在默认配置的表范围内，判断"是否新库"看的是
     * boss_config / liepin_config / zhilian_config / boss_blacklist 这四张表。
     * 所以这里改成用 boss_config 里的一行来模拟。
     */
    @Test
    void upgradesPreserveExistingSettingsAndEmptyBlacklist() throws Exception {
        jdbc.update("INSERT INTO boss_config (city_code) VALUES ('用户自己的城市')");
        initializer.run();
        assertEquals("用户自己的城市", jdbc.queryForObject("SELECT city_code FROM boss_config", String.class),
                "升级库必须保留用户设置");
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM boss_config", Integer.class),
                "不能追加一条默认配置");
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM boss_blacklist", Integer.class),
                "升级库不补灌默认黑名单");
    }
}
