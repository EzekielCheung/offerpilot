package com.offerpilot.application.service;

import com.offerpilot.worker.service.BossJobService;
import com.offerpilot.worker.service.LiepinJobService;
import com.offerpilot.worker.service.LiveActivityStore;
import com.offerpilot.worker.service.TaskStateStore;
import com.offerpilot.worker.service.ZhilianJobService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 首页仪表盘的数据来源：三个平台今天投了多少、累计多少、当前在不在跑、刚刚在干什么。
 *
 * <p><b>为什么不用各平台的 {@code /status}：</b>{@code getStatus()} 里有一次
 * {@code consumeInterruptedFlag()}（读一次就清掉），仪表盘每 5 秒轮询一次的话，
 * 会把"上次任务被进程重启打断"这个提示提前消费掉，平台页自己就再也看不到了。
 * 所以这里只读 {@link TaskStateStore} 的落库快照和各 service 的 {@code isRunning}。</p>
 *
 * <p><b>为什么"今日"要在 SQL 里按字符串前 10 位比：</b>三张表的投递时间写法不统一 ——
 * {@code boss_data.updated_at} / {@code zhilian_data.update_time} 是 ISO 文本，
 * {@code liepin_data.update_time} 大部分行是 **epoch 毫秒整数**（只有已投递的行写成了文本）。
 * 直接 {@code date(update_time)} 会把整数行全判成空值，所以猎聘那条额外按毫秒区间兜一遍。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DeliveryStatsService {

    /** 平台标识与展示名，顺序即前端展示顺序 */
    private static final String[][] PLATFORMS = {
            {"boss", "Boss直聘"},
            {"liepin", "猎聘"},
            {"zhilian", "智联招聘"},
    };

    private final JdbcTemplate jdbc;
    private final TaskStateStore taskStateStore;
    private final LiveActivityStore liveActivityStore;
    private final BossJobService bossJobService;
    private final LiepinJobService liepinJobService;
    private final ZhilianJobService zhilianJobService;

    /** 仪表盘全量快照 */
    public Map<String, Object> overview() {
        LocalDate today = LocalDate.now();
        String day = today.toString();
        ZoneId zone = ZoneId.systemDefault();
        long dayStart = today.atStartOfDay(zone).toInstant().toEpochMilli();
        long dayEnd = today.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli();

        Map<String, Long> todayByPlatform = new LinkedHashMap<>();
        Map<String, Long> totalByPlatform = new LinkedHashMap<>();

        // Boss 的成功状态有两种：首次投递写「已投递」，对已沟通过的 HR 再发一条写
        // 「重复沟通」（见 Boss#DELIVERY_STATUS_REPEAT）。两者都是真的发出去了，
        // 只统计前一种会让开了「允许重复沟通」的用户看到明显偏小的数字。
        // 注意日额度（BossService#countDeliveredToday）故意只认「已投递」，
        // 因为重复沟通不该吃掉 150 的额度 —— 这里是展示口径，不必和额度口径一致。
        todayByPlatform.put("boss", count(
                "SELECT COUNT(*) FROM boss_data WHERE delivery_status IN ('已投递', '重复沟通')"
                        + " AND substr(updated_at, 1, 10) = ?", day));
        // 猎聘：delivered=1，时间列可能是 ISO 文本，也可能是 epoch 毫秒
        todayByPlatform.put("liepin", count(
                "SELECT COUNT(*) FROM liepin_data WHERE delivered = 1 AND ("
                        + " substr(update_time, 1, 10) = ?"
                        + " OR (typeof(update_time) IN ('integer', 'real') AND update_time >= ? AND update_time < ?))",
                day, dayStart, dayEnd));
        todayByPlatform.put("zhilian", count(
                "SELECT COUNT(*) FROM zhilian_data WHERE delivery_status = '已投递'"
                        + " AND substr(update_time, 1, 10) = ?", day));

        totalByPlatform.put("boss", count(
                "SELECT COUNT(*) FROM boss_data WHERE delivery_status IN ('已投递', '重复沟通')"));
        totalByPlatform.put("liepin", count(
                "SELECT COUNT(*) FROM liepin_data WHERE delivered = 1"));
        totalByPlatform.put("zhilian", count(
                "SELECT COUNT(*) FROM zhilian_data WHERE delivery_status = '已投递'"));

        boolean anyRunning = false;
        Map<String, Object> platforms = new LinkedHashMap<>();
        for (String[] platform : PLATFORMS) {
            String id = platform[0];
            boolean running = isRunning(id);
            anyRunning = anyRunning || running;
            platforms.put(id, platformStatus(id, platform[1], running));
        }

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("today", bucket(todayByPlatform));
        response.put("total", bucket(totalByPlatform));
        response.put("platforms", platforms);
        response.put("running", anyRunning);
        response.put("timestamp", System.currentTimeMillis());
        return response;
    }

    /** {total: N, byPlatform: {boss: x, ...}} */
    private Map<String, Object> bucket(Map<String, Long> byPlatform) {
        long sum = 0L;
        for (Long value : byPlatform.values()) {
            sum += value == null ? 0L : value;
        }
        Map<String, Object> bucket = new LinkedHashMap<>();
        bucket.put("total", sum);
        bucket.put("byPlatform", byPlatform);
        return bucket;
    }

    /**
     * 单平台状态：是否在跑、上次怎么结束的、最后一条进度消息。
     * <p>时间戳统一给 epoch 毫秒，格式化交给前端（服务端时区和浏览器时区可能不同）。</p>
     */
    private Map<String, Object> platformStatus(String id, String name, boolean running) {
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("name", name);
        status.put("isRunning", running);
        TaskStateStore.RunState last = taskStateStore.lastRun(id);
        if (last != null) {
            status.put("lastRunState", last.state);
            status.put("lastRunStartedAt", last.startedAt);
            status.put("lastRunFinishedAt", last.finishedAt);
            status.put("lastRunReason", last.reason);
        }
        status.put("activity", liveActivityStore.snapshot(id));
        return status;
    }

    private boolean isRunning(String platform) {
        return switch (platform) {
            case "boss" -> bossJobService.isRunning();
            case "liepin" -> liepinJobService.isRunning();
            case "zhilian" -> zhilianJobService.isRunning();
            default -> false;
        };
    }

    /** 单条计数；表不存在或语句失败都按 0 处理，仪表盘不能因为统计把页面搞挂 */
    private long count(String sql, Object... args) {
        try {
            Long value = jdbc.query(sql, rs -> rs.next() ? rs.getLong(1) : 0L, args);
            return value == null ? 0L : value;
        } catch (Exception e) {
            log.debug("投递计数失败（按 0 处理）：{}", e.getMessage());
            return 0L;
        }
    }
}
