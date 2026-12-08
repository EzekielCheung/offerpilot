package com.offerpilot.application.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.sqlite.SQLiteDataSource;

import java.nio.file.Path;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 日投递额度必须<b>按账号</b>统计。
 *
 * <p><b>这条测试守的是什么：</b>上限（Boss 150 / 智联 100）是站点给<b>单个账号</b>的配额。
 * 之前按平台统计，A 号投的会算进 B 号的额度 —— 换号后新号一开跑就判"今日已满"，
 * 明明一次都没投就被硬停。这里用真实 SQLite 跑一遍：
 * 默认账号要认下升级前的空 {@code account_key}，而切换到新账号后必须从 0 重新起算。</p>
 */
class AccountScopedDailyQuotaTest {

    @TempDir
    Path directory;

    private JdbcTemplate jdbc;
    private SQLiteDataSource dataSource;
    private AccountService accountService;
    private AccountScope accountScope;

    @BeforeEach
    void setUp() throws Exception {
        dataSource = new SQLiteDataSource();
        dataSource.setUrl("jdbc:sqlite:" + directory.resolve("quota.db"));
        jdbc = new JdbcTemplate(dataSource);

        // 与真实库同形：两张岗位表都没有账号信息（account_key 是后加的列）
        jdbc.execute("CREATE TABLE boss_data (id INTEGER PRIMARY KEY AUTOINCREMENT, encrypt_id TEXT, "
                + "delivery_status TEXT, updated_at TEXT, account_key TEXT)");
        jdbc.execute("CREATE TABLE zhilian_data (id INTEGER PRIMARY KEY AUTOINCREMENT, job_id TEXT, "
                + "delivery_status TEXT, update_time TEXT, account_key TEXT)");
        jdbc.execute("CREATE TABLE cookie (id INTEGER PRIMARY KEY AUTOINCREMENT, platform TEXT, "
                + "cookie_value TEXT, remark TEXT, created_at DATETIME, updated_at DATETIME)");

        accountService = new AccountService(jdbc);
        accountService.init();
        accountScope = new AccountScope(accountService);
    }

    @Test
    @DisplayName("Boss：默认账号把存量空 account_key 一起算上，切到新号后从 0 重新起算")
    void bossQuotaIsPerAccount() {
        String today = LocalDate.now() + "T10:00:00";
        String yesterday = LocalDate.now().minusDays(1) + "T22:00:00";

        // 升级前的存量行（account_key 为空）+ 默认账号今天投的
        insertBoss(today, "已投递", null);
        insertBoss(today, "已投递", null);
        insertBoss(today, "已投递", "boss");
        // 重复沟通不占额度（既有口径），昨天的也不占
        insertBoss(today, "重复沟通", "boss");
        insertBoss(yesterday, "已投递", "boss");

        BossService bossService = new BossService(null, null, null, null, null, dataSource, accountScope);
        assertEquals(3L, bossService.countDeliveredToday(), "默认账号 = 存量 2 条 + 自己今天 1 条");

        // 新建并激活备用号：它的额度必须是干净的
        var backup = accountService.create("boss", "备用号", "", "");
        accountService.activate(backup.getId());
        assertEquals(0L, bossService.countDeliveredToday(), "换号后不该继承默认账号当天已投的数量");

        insertBoss(today, "已投递", "boss#" + backup.getId());
        assertEquals(1L, bossService.countDeliveredToday(), "新号只统计自己投的");

        // 切回默认账号，存量仍然归它（数据不能因为换号而"消失"）
        accountService.activate(accountService.list("boss").stream()
                .filter(AccountService::isDefaultProfile).findFirst().orElseThrow().getId());
        assertEquals(3L, bossService.countDeliveredToday());
    }

    @Test
    @DisplayName("智联：两个账号各算各的，总量不再被对方吃掉")
    void zhilianQuotaIsPerAccount() {
        String today = LocalDate.now() + "T10:00:00";

        var main = accountService.getActive("zhilian");
        var second = accountService.create("zhilian", "副号B", "", "");
        for (int i = 0; i < 100; i++) {
            insertZhilian(today, "已投递", "zhilian#" + second.getId());
        }

        ZhilianService zhilianService = new ZhilianService(null, null, null, dataSource, accountScope);
        assertEquals(0L, zhilianService.countDeliveredToday(), "副号投满 100 不影响主号");

        accountService.activate(second.getId());
        assertEquals(100L, zhilianService.countDeliveredToday(), "切到副号看到的是它自己的 100");

        accountService.activate(main.getId());
        insertZhilian(today, "已投递", null);
        assertEquals(1L, zhilianService.countDeliveredToday(), "主号只算自己的（含存量空值行）");
    }

    private void insertBoss(String updatedAt, String status, String accountKey) {
        jdbc.update("INSERT INTO boss_data(encrypt_id, delivery_status, updated_at, account_key)"
                + " VALUES(?,?,?,?)", "e" + System.nanoTime(), status, updatedAt, accountKey);
    }

    private void insertZhilian(String updateTime, String status, String accountKey) {
        jdbc.update("INSERT INTO zhilian_data(job_id, delivery_status, update_time, account_key)"
                + " VALUES(?,?,?,?)", "j" + System.nanoTime(), status, updateTime, accountKey);
    }
}
