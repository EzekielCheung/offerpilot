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

    public static void main(String[] args) {
        migrateLegacyDatabase();
        ensureDatabaseExists();
        SpringApplication.run(OfferPilotApplication.class, args);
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
