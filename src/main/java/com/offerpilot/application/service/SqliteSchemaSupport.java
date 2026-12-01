package com.offerpilot.application.service;

import lombok.extern.slf4j.Slf4j;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * SQLite 轻量级列迁移工具。
 * <p>
 * 背景：项目用 MyBatis-Plus 做全字段查询（selectList/selectById 会拼出实体里的所有列）。
 * 一旦实体新增了字段而老库的表里没有对应列，SQL 会直接抛
 * "no such column: xxx"，整个配置接口 500，前端页面白屏——
 * 而且报错点离真正原因（缺一次 ALTER TABLE）很远，很难查。
 * <p>
 * 之前每个 Service 各写一段 try { ALTER TABLE ... } catch (Exception ignored) {}，
 * 结果就是：加了 5 个字段只补了 1 个列（猎聘），智联一个都没补。
 * 这里统一成"先读 PRAGMA table_info，缺什么补什么"，新增字段只改一处清单即可。
 */
@Slf4j
public final class SqliteSchemaSupport {

    private SqliteSchemaSupport() {
    }

    /**
     * 按需给表补列（幂等）。
     *
     * @param conn    数据库连接
     * @param table   表名（仅允许小写字母/数字/下划线）
     * @param columns 列名 → 列定义，例如 "experience" → "TEXT"
     * @return 实际新增的列名集合（已存在的不计入）
     */
    public static Set<String> ensureColumns(Connection conn, String table, Map<String, String> columns) {
        Set<String> added = new LinkedHashSet<>();
        if (conn == null || table == null || columns == null || columns.isEmpty()) {
            return added;
        }
        // 表名/列名会拼进 DDL，必须做白名单校验，避免外部输入拼 SQL
        if (!table.matches("[a-z0-9_]+")) {
            log.warn("跳过迁移：非法表名 {}", table);
            return added;
        }

        Set<String> existing = existingColumns(conn, table);
        if (existing.isEmpty()) {
            // 表不存在或读取失败：由调用方的 CREATE TABLE 负责，这里不擅自建表
            log.debug("表 {} 不存在或无法读取列信息，跳过补列", table);
            return added;
        }

        for (Map.Entry<String, String> entry : columns.entrySet()) {
            String column = entry.getKey();
            String definition = entry.getValue();
            if (column == null || definition == null || !column.matches("[a-z0-9_]+")) {
                log.warn("跳过迁移：非法列定义 {} -> {}", column, definition);
                continue;
            }
            if (existing.contains(column.toLowerCase(Locale.ROOT))) {
                continue;
            }
            String ddl = "ALTER TABLE " + table + " ADD COLUMN " + column + " " + definition;
            try (Statement stmt = conn.createStatement()) {
                stmt.execute(ddl);
                added.add(column);
                log.info("数据库升级：{} 表新增列 {}", table, column);
            } catch (Exception e) {
                // 并发启动/列已存在等场景不致命，记录后继续
                log.warn("为 {} 表补列 {} 失败（不影响启动）: {}", table, column, e.getMessage());
            }
        }
        return added;
    }

    /** 读取表当前所有列名（小写） */
    private static Set<String> existingColumns(Connection conn, String table) {
        Set<String> columns = new LinkedHashSet<>();
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rs.next()) {
                String name = rs.getString("name");
                if (name != null && !name.isEmpty()) {
                    columns.add(name.toLowerCase(Locale.ROOT));
                }
            }
        } catch (Exception e) {
            log.debug("读取 {} 表结构失败: {}", table, e.getMessage());
        }
        return columns;
    }

    /** 便捷构造：按 "列名1,列名2" + 统一类型生成列定义 Map */
    public static Map<String, String> columnsOf(String type, String... names) {
        Map<String, String> map = new LinkedHashMap<>();
        for (String name : names) {
            if (name != null && !name.isBlank()) {
                map.put(name.trim(), type);
            }
        }
        return map;
    }
}