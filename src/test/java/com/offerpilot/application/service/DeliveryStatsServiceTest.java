package com.offerpilot.application.service;

import com.offerpilot.worker.service.BossJobService;
import com.offerpilot.worker.service.LiepinJobService;
import com.offerpilot.worker.service.LiveActivityStore;
import com.offerpilot.worker.service.TaskStateStore;
import com.offerpilot.worker.service.ZhilianJobService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.sqlite.SQLiteDataSource;

import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 仪表盘统计口径：三张表的投递时间写法不一致（ISO 文本 / epoch 毫秒），
 * 这条测试把两种写法都塞进去，确认"今日"不会把整数行漏掉。
 */
class DeliveryStatsServiceTest {

    @TempDir
    Path directory;

    @Test
    void countsTodayEvenWhenLiepinStoresEpochMillis() throws Exception {
        SQLiteDataSource dataSource = new SQLiteDataSource();
        dataSource.setUrl("jdbc:sqlite:" + directory.resolve("stats.db"));
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);

        ZoneId zone = ZoneId.systemDefault();
        LocalDate today = LocalDate.now();
        LocalDate yesterday = today.minusDays(1);
        long todayEight = today.atTime(LocalTime.of(8, 0)).atZone(zone).toInstant().toEpochMilli();
        long yesterdayNoon = yesterday.atTime(LocalTime.NOON).atZone(zone).toInstant().toEpochMilli();

        try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE boss_data (delivery_status TEXT, updated_at TEXT)");
            statement.execute("CREATE TABLE liepin_data (delivered INTEGER, update_time)");
            statement.execute("CREATE TABLE zhilian_data (delivery_status TEXT, update_time TEXT)");
        }
        try (var connection = dataSource.getConnection();
             PreparedStatement boss = connection.prepareStatement("INSERT INTO boss_data VALUES (?, ?)");
             PreparedStatement liepin = connection.prepareStatement("INSERT INTO liepin_data VALUES (?, ?)");
             PreparedStatement zhilian = connection.prepareStatement("INSERT INTO zhilian_data VALUES (?, ?)")) {
            insert(boss, "已投递", today + "T10:00:00");
            insert(boss, "已投递", yesterday + "T10:00:00");
            insert(boss, "未投递", today + "T11:00:00");

            insert(liepin, 1, today + "T09:00:00");      // 文本时间
            insert(liepin, 1, yesterdayNoon);            // 整数时间（历史行都是这种）
            insert(liepin, 1, todayEight);               // 整数时间，今天
            insert(liepin, 0, today + "T00:00:00");      // 未投递，不算

            insert(zhilian, "已投递", today + "T12:00:00");
            insert(zhilian, "已投递", yesterday + "T12:00:00");
        }

        BossJobService bossService = mock(BossJobService.class);
        LiepinJobService liepinService = mock(LiepinJobService.class);
        ZhilianJobService zhilianService = mock(ZhilianJobService.class);
        TaskStateStore taskStateStore = mock(TaskStateStore.class);
        when(bossService.isRunning()).thenReturn(true);
        when(liepinService.isRunning()).thenReturn(false);
        when(zhilianService.isRunning()).thenReturn(false);

        DeliveryStatsService service = new DeliveryStatsService(
                jdbc, taskStateStore, new LiveActivityStore(),
                bossService, liepinService, zhilianService);

        @SuppressWarnings("unchecked")
        var todayBucket = (java.util.Map<String, Object>) service.overview().get("today");
        @SuppressWarnings("unchecked")
        var todayByPlatform = (java.util.Map<String, Long>) todayBucket.get("byPlatform");
        @SuppressWarnings("unchecked")
        var totalBucket = (java.util.Map<String, Object>) service.overview().get("total");
        @SuppressWarnings("unchecked")
        var totalByPlatform = (java.util.Map<String, Long>) totalBucket.get("byPlatform");

        assertEquals(1L, todayByPlatform.get("boss"));
        assertEquals(2L, todayByPlatform.get("liepin"));
        assertEquals(1L, todayByPlatform.get("zhilian"));
        assertEquals(4L, todayBucket.get("total"));

        assertEquals(2L, totalByPlatform.get("boss"));
        assertEquals(3L, totalByPlatform.get("liepin"));
        assertEquals(2L, totalByPlatform.get("zhilian"));
        assertEquals(7L, totalBucket.get("total"));

        assertTrue((Boolean) service.overview().get("running"));
    }

    private void insert(PreparedStatement statement, Object value, Object time) throws Exception {
        statement.setObject(1, value);
        statement.setObject(2, time);
        statement.executeUpdate();
    }
}
