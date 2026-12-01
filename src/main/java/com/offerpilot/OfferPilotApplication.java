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
    public static void main(String[] args) {
        migrateLegacyDatabase();
        SpringApplication.run(OfferPilotApplication.class, args);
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
     *   <li>两者都不存在 → 交给 Spring 建空库，这是全新安装的正常路径。</li>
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
