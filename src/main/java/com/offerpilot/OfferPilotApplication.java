package com.offerpilot;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * OfferPilot 应用程序启动类
 * 求职自动化控制台的主入口
 *
 * @author OfferPilot
 * @version 2.0.1
 */
@SpringBootApplication(scanBasePackages = "com.offerpilot")
@EnableScheduling
@EnableAsync
public class OfferPilotApplication {

    /** 运行库路径，与 application.yaml 的 jdbc:sqlite:./db/offerpilot.db 保持一致 */
    private static final String DB_PATH = "db/offerpilot.db";

    /** 空库模板在 classpath 里的位置（由 build.gradle.kts 的 processResources 从仓库根目录拷入） */
    private static final String TEMPLATE_RESOURCE = "defaults/offerpilot.db.template";

    /** 模板在磁盘上的位置：源码运行、便携版解压目录都可能有这一份 */
    private static final String TEMPLATE_FILE = "offerpilot.db.template";

    /** 启动备份目录与保留份数 */
    private static final String BACKUP_DIR = "db/backup";
    private static final int KEEP_BACKUPS = 7;

    public static void main(String[] args) {
        migrateLegacyDatabase();
        ensureDatabaseExists();
        backupDatabaseOnStartup();
        SpringApplication.run(OfferPilotApplication.class, args);
    }

    /**
     * 每次启动把运行库复制一份到 {@code db/backup/}，按天去重，保留最近 7 份。
     *
     * <p><b>为什么加（2026-12-04）：</b>库里 {@code boss_data} 最早的记录是 12-03 14:59，
     * 而 12-03 14:03 那次备份的库里 {@code boss_data} 是 <b>0 行</b> —— 说明 11-28~12-02
     * 期间的投递记录已经随着一次建库/重建彻底消失了。表现就是 Boss 客户端显示"已沟通 120 位"，
     * 库里只能查到 67 条，用户会以为是统计漏算。
     *
     * <p>SQLite 的库就是一个文件，误删、迁移覆盖、模板重建都会把它一次清空，而且没有任何提示。
     * 每天留一份增量前的快照，才可能事后把数据捞回来。
     *
     * <p>放在 Spring 启动<b>之前</b>执行：此时还没有任何连接和写入，复制出来的文件一定是完整的。
     */
    private static void backupDatabaseOnStartup() {
        File db = new File(DB_PATH);
        if (!db.exists() || db.length() == 0) {
            return;
        }
        try {
            Path dir = java.nio.file.Paths.get(BACKUP_DIR);
            Files.createDirectories(dir);

            String name = "offerpilot-" + java.time.LocalDate.now() + ".db";
            Path target = dir.resolve(name);
            // 同一天多次重启不重复备份：挡不住反复重启，但也不该让备份目录被同一天的副本塞满
            if (Files.exists(target)) {
                return;
            }

            Files.copy(db.toPath(), target, StandardCopyOption.REPLACE_EXISTING);
            // WAL 模式下最近的事务还留在 -wal 里，主库单独复制会丢掉最后一段写入
            for (String suffix : new String[]{"-wal", "-shm"}) {
                File side = new File(DB_PATH + suffix);
                if (side.exists()) {
                    Files.copy(side.toPath(), dir.resolve(name + suffix), StandardCopyOption.REPLACE_EXISTING);
                }
            }
            System.out.println("[数据库] 启动备份已生成：" + target);

            pruneOldBackups(dir);
        } catch (Exception e) {
            // 备份失败绝不该拦启动：最坏情况就是这次没备份
            System.out.println("[数据库] 启动备份失败（不影响启动）：" + e.getMessage());
        }
    }

    /** 只保留最近 {@link #KEEP_BACKUPS} 份，文件名是 offerpilot-yyyy-MM-dd.db，字典序即时间序 */
    private static void pruneOldBackups(Path dir) {
        try (var stream = Files.list(dir)) {
            var backups = stream
                    .filter(p -> p.getFileName().toString()
                            .matches("offerpilot-\\d{4}-\\d{2}-\\d{2}\\.db"))
                    .sorted(java.util.Comparator.reverseOrder())
                    .toList();
            for (int i = KEEP_BACKUPS; i < backups.size(); i++) {
                Files.deleteIfExists(backups.get(i));
            }
        } catch (Exception ignore) {
            // 清理失败只是多留几份，不影响使用
        }
    }

    /**
     * 没有数据库时自动建库。
     *
     * <p><b>为什么需要（2026-12-03）：</b>{@code db/} 整个目录被 {@code .gitignore} 排除，
     * 仓库里只有一个 {@code offerpilot.db.template}。之前"两者都不存在就交给 Spring"是错的：
     * SQLite 驱动确实会建出一个空文件，但项目是 {@code sql.init.mode=never}（带表结构的库文件
     * 直接分发，不跑建表脚本），于是程序能启动、一查库就 {@code no such table: boss_config}。
     * 用户看到的不是"没建库"，而是一片 500。</p>
     *
     * <p>所以这里在 Spring 起来之前先把库准备好，顺序是：
     * 内置模板（jar 里，任何工作目录都能用）→ 工作目录里的模板（源码 / 便携版）→
     * 实在都没有就只建空文件并明确警告，而不是让用户去猜为什么页面白屏。</p>
     */
    private static void ensureDatabaseExists() {
        File db = new File(DB_PATH);
        if (db.exists()) {
            return;
        }
        try {
            File parent = db.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                System.out.println("[数据库] 无法创建目录 " + parent.getAbsolutePath());
                return;
            }

            // 1. classpath 模板：打包后的 jar 里带着，跑在任何目录都能建库
            try (java.io.InputStream in = OfferPilotApplication.class.getClassLoader()
                    .getResourceAsStream(TEMPLATE_RESOURCE)) {
                if (in != null) {
                    Files.copy(in, db.toPath(), StandardCopyOption.REPLACE_EXISTING);
                    System.out.println("[数据库] 未找到 " + DB_PATH + "，已从内置模板创建（含完整表结构）");
                    return;
                }
            }

            // 2. 工作目录里的模板：源码运行 / 便携版解压后的目录
            File tpl = new File(TEMPLATE_FILE);
            if (tpl.exists()) {
                Files.copy(tpl.toPath(), db.toPath(), StandardCopyOption.REPLACE_EXISTING);
                System.out.println("[数据库] 未找到 " + DB_PATH + "，已从 " + TEMPLATE_FILE + " 创建");
                return;
            }

            System.out.println("[数据库] 警告：既没有 " + DB_PATH + " 也没有模板，"
                    + "将创建空库；若接口报 no such table，请把 " + TEMPLATE_FILE + " 放到程序目录");
        } catch (IOException e) {
            System.out.println("[数据库] 自动建库失败，程序仍会启动但可能缺少表结构：" + e.getMessage());
        }
    }

    /**
     * 把旧库 {@code db/getjobs.db} 迁移成新库 {@code db/offerpilot.db}。
     *
     * <p><b>为什么必须做（2026-12-01）：</b>数据库文件名从 {@code getjobs.db}
     * 改成 {@code offerpilot.db} 是为了清掉旧项目痕迹。但 SQLite 数据源连的是"不存在的文件
     * 就自动建一个空库"——如果直接改配置不管旧文件，用户打开程序会看到一个空数据库：
     * 配置、黑名单、Cookie（登录态）、投递记录<b>全部消失</b>，而且不会报任何错，
     * 看起来就像"数据丢了"。
     *
     * <p>迁移规则：
     * <ul>
     *   <li>新库已存在 → 什么都不做（绝不覆盖现网数据）；</li>
     *   <li>新库不存在、旧库存在 → 复制一份过去，<b>保留旧文件不删</b>
     *       （万一用户想回退版本，旧库还在）；</li>
     *   <li>两者都不存在 → 交给 {@link #ensureDatabaseExists()} 用模板建库。</li>
     * </ul>
     *
     * <p>SQLite 的 {@code -wal} / {@code -shm} 也要一起带走：WAL 模式下最近的事务
     * 可能还留在 wal 文件里，只复制主库文件会丢掉最后一段写入。
     *
     * <p>异常一律吞掉只打日志：迁移失败也不该让程序起不来，
     * 大不了用户自己手动复制一下文件。
     */
    private static void migrateLegacyDatabase() {
        try {
            File oldDb = new File("db/getjobs.db");
            File newDb = new File("db/offerpilot.db");

            if (newDb.exists() || !oldDb.exists()) {
                return;
            }

            Files.createDirectories(newDb.getParentFile().toPath());

            // 主库 + WAL + SHM 一起复制，保证事务完整
            String[] suffixes = {"", "-wal", "-shm"};
            int copied = 0;
            for (String suffix : suffixes) {
                File src = new File(oldDb.getAbsolutePath() + suffix);
                if (!src.exists()) {
                    continue;
                }
                Path dst = new File(newDb.getAbsolutePath() + suffix).toPath();
                Files.copy(src.toPath(), dst, StandardCopyOption.REPLACE_EXISTING);
                copied++;
            }

            System.out.println("[数据库迁移] 已将 db/getjobs.db 复制为 db/offerpilot.db（共 " + copied
                    + " 个文件，旧文件保留未删）");
        } catch (IOException e) {
            System.out.println("[数据库迁移] 复制旧库失败，程序将继续启动，但可能是空数据库："
                    + e.getMessage());
        } catch (Exception e) {
            System.out.println("[数据库迁移] 迁移异常（不影响启动）：" + e.getMessage());
        }
    }
}
