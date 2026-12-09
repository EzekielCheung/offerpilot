package com.offerpilot.application.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 任务游标持久化（2026-12-09）。
 *
 * <p>背景：搜索组合的轮转游标原本是 {@code static volatile int}，进程一重启就归零。
 * 实测一天启动 17 次，每次日志都是「从第 1 个开始」——144 个组合里只跑过前 8 个，
 * 后面的城市 × 关键词组合从来没被搜到过。配置改得再宽，也作用不到它们。</p>
 *
 * <p>这里把游标落到 SQLite 的 {@code task_cursor} 表，重启后从上次停下的位置继续。
 * 读写失败一律降级为默认值（0），不影响投递主流程。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TaskCursorService {

    private final DataSource dataSource;

    /** 表只建一次；失败也置 true，避免每个组合都重试一次建表 */
    private volatile boolean tableReady = false;

    private synchronized void ensureTable() {
        if (tableReady) {
            return;
        }
        try (Connection conn = dataSource.getConnection(); Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS task_cursor ("
                    + " name TEXT PRIMARY KEY,"
                    + " value INTEGER NOT NULL DEFAULT 0,"
                    + " updated_at TEXT)");
        } catch (Exception e) {
            log.warn("[游标] 建表失败（查询将降级为默认值）: {}", e.getMessage());
        } finally {
            tableReady = true;
        }
    }

    /**
     * 读取游标；表/行不存在或读失败时返回默认值。
     */
    public int get(String name, int defaultValue) {
        ensureTable();
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT value FROM task_cursor WHERE name = ?")) {
            ps.setString(1, name);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getInt(1);
                }
            }
        } catch (Exception e) {
            log.debug("[游标] 读取 {}({}) 失败，用默认值: {}", name, defaultValue, e.getMessage());
        }
        return defaultValue;
    }

    /**
     * 写入游标（存在则更新）。失败只记 debug，不让游标问题影响投递。
     */
    public void set(String name, int value) {
        ensureTable();
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "INSERT INTO task_cursor(name, value, updated_at)"
                             + " VALUES(?, ?, datetime('now','localtime'))"
                             + " ON CONFLICT(name) DO UPDATE SET"
                             + " value = excluded.value, updated_at = excluded.updated_at")) {
            ps.setString(1, name);
            ps.setInt(2, value);
            ps.executeUpdate();
        } catch (Exception e) {
            log.debug("[游标] 写入 {}={} 失败: {}", name, value, e.getMessage());
        }
    }
}
