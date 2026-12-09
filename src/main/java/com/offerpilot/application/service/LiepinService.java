package com.offerpilot.application.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.offerpilot.application.entity.LiepinEntity;
import com.offerpilot.application.entity.LiepinConfigEntity;
import com.offerpilot.application.entity.LiepinOptionEntity;
import com.offerpilot.application.mapper.LiepinConfigMapper;
import com.offerpilot.application.mapper.LiepinOptionMapper;
import com.offerpilot.application.mapper.LiepinMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.*;
import jakarta.annotation.PostConstruct;
import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.Statement;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.stream.Collectors;

/**
 * 猎聘数据服务
 * 统一管理所有猎聘相关的数据访问和配置加载
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class LiepinService {

    private final LiepinConfigMapper liepinConfigMapper;
    private final LiepinOptionMapper liepinOptionMapper;
    // 记录持久化相关依赖（整合自 LiepinRecordService）
    private final LiepinMapper liepinMapper;
    private final DataSource dataSource;

    // ==================== 记录表初始化与快照保存 ====================

    @PostConstruct
    public void ensureTableExists() {
        String createSql = "CREATE TABLE IF NOT EXISTS liepin_data (" +
                " job_id            BIGINT PRIMARY KEY," +
                " job_title         VARCHAR(200)," +
                " job_link          VARCHAR(300)," +
                " job_salary_text   VARCHAR(100)," +
                " job_area          VARCHAR(100)," +
                " job_edu_req       VARCHAR(50)," +
                " job_exp_req       VARCHAR(50)," +
                " job_publish_time  VARCHAR(50)," +
                " comp_id           BIGINT," +
                " comp_name         VARCHAR(200)," +
                " comp_industry     VARCHAR(100)," +
                " comp_scale        VARCHAR(50)," +
                " hr_id             VARCHAR(64)," +
                " hr_name           VARCHAR(50)," +
                " hr_title          VARCHAR(100)," +
                " hr_im_id          VARCHAR(64)," +
                " hr_active         VARCHAR(50)," +
                " delivered         INTEGER DEFAULT 0," +
                " create_time       DATETIME," +
                " update_time       DATETIME" +
                ")";
        // 配置表兜底建表：老库/精简库里可能整个 liepin_config 都没有，
        // 而 MyBatis-Plus 的查询会把实体全部列都拼进 SQL，表缺列会直接 500。
        // 建表语句必须与 LiepinConfigEntity 的字段一一对应，否则补列逻辑也救不回来。
        String createConfigSql = "CREATE TABLE IF NOT EXISTS liepin_config (" +
                " id            INTEGER PRIMARY KEY AUTOINCREMENT," +
                " keywords      VARCHAR(500)," +
                " city          VARCHAR(200)," +
                " salary_code   VARCHAR(200)," +
                " experience    TEXT," +
                " degree        TEXT," +
                " company_size  TEXT," +
                " activity      TEXT," +
                " blacklist     TEXT," +
                " created_at    DATETIME DEFAULT CURRENT_TIMESTAMP," +
                " updated_at    DATETIME DEFAULT CURRENT_TIMESTAMP" +
                ")";
        try (Connection conn = dataSource.getConnection(); Statement stmt = conn.createStatement()) {
            stmt.execute(createSql);
            stmt.execute(createConfigSql);
            // 兼容旧库：尝试添加 delivered 列（如已存在则忽略错误）
            try {
                stmt.execute("ALTER TABLE liepin_data ADD COLUMN delivered INTEGER DEFAULT 0");
            } catch (Exception e) { log.debug("忽略异常（已降级）: {}", e.getMessage()); }
            // 兼容旧库：配置表按需补列（新增筛选项 + 黑名单）。
            // 原来这里只补了 blacklist 一列，experience/degree/companySize/activity
            // 在老库里根本不存在 —— 升级后一打开猎聘配置页就是 500。
            SqliteSchemaSupport.ensureColumns(conn, "liepin_config",
                    SqliteSchemaSupport.columnsOf("TEXT",
                            "experience", "degree", "company_size", "activity", "blacklist"));
            // 兼容旧库：2026-12-09 起 hr_active 参与本地活跃度判定，老库需要补列。
            SqliteSchemaSupport.ensureColumns(conn, "liepin_data",
                    SqliteSchemaSupport.columnsOf("TEXT", "hr_active"));
            // 兼容旧库：尝试移除无数据列（SQLite 3.35+ 支持；不支持则忽略错误）
            try { stmt.execute("ALTER TABLE liepin_data DROP COLUMN job_function"); } catch (Exception e) { log.debug("忽略异常（已降级）: {}", e.getMessage()); }
            try { stmt.execute("ALTER TABLE liepin_data DROP COLUMN job_city"); } catch (Exception e) { log.debug("忽略异常（已降级）: {}", e.getMessage()); }
            try { stmt.execute("ALTER TABLE liepin_data DROP COLUMN comp_full_name"); } catch (Exception e) { log.debug("忽略异常（已降级）: {}", e.getMessage()); }
            try { stmt.execute("ALTER TABLE liepin_data DROP COLUMN comp_kind"); } catch (Exception e) { log.debug("忽略异常（已降级）: {}", e.getMessage()); }
            // 数据一致性迁移（2026-12-09）：旧数据里 create_time/update_time 有一批被
            // SQLite JDBC 的 setTimestamp 存成了毫秒数字（如 1796807179322），与 MyBatis
            // 写的 ISO 字符串混用。这里统一转成 ISO 字符串（本地时间），只处理数值型，幂等——
            // 迁移过的记录 typeof 变成 'text'，不会再命中。
            migrateNumericTimestamps(stmt);
            log.info("确保 liepin_data / liepin_config 表已存在");
        } catch (Exception e) {
            log.warn("创建 liepin_data 表失败: {}", e.getMessage());
        }
    }

    /**
     * 把 liepin_data 里被存成毫秒数字的 create_time / update_time 转成 ISO 字符串。
     *
     * <p>历史原因：批量插入走 JDBC 的 {@code setTimestamp}，SQLite JDBC 会把它写成毫秒整数
     * （如 1796807179322）；而 MyBatis 单条插入写的是 {@code LocalDateTime.toString()} 文本。
     * 同一列两种格式混用，按日期做 SQL 过滤（{@code substr(create_time,1,10)=?}）时会漏掉数字格式的行。</p>
     *
     * <p>幂等：只处理 typeof 为 integer/real 的行，转完变成 text，下次不会再命中。</p>
     */
    private void migrateNumericTimestamps(java.sql.Statement stmt) {
        for (String col : new String[]{"create_time", "update_time"}) {
            try {
                int n = stmt.executeUpdate(
                        "UPDATE liepin_data SET " + col + " = strftime('%Y-%m-%dT%H:%M:%f', "
                                // 必须除 1000.0（浮点）：整数除法会把毫秒截成 .000，
                                // 与 MyBatis 写入的 LocalDateTime.toString()（带毫秒）对不上。
                                + col + " / 1000.0, 'unixepoch', 'localtime')"
                                + " WHERE " + col + " IS NOT NULL"
                                + " AND typeof(" + col + ") IN ('integer','real')");
                if (n > 0) {
                    log.info("[猎聘] {} 时间格式迁移完成：{} 条毫秒数字转为 ISO 字符串", col, n);
                }
            } catch (Exception e) {
                log.warn("[猎聘] {} 时间格式迁移失败（已跳过）：{}", col, e.getMessage());
            }
        }
    }

    /**
     * 保存或更新一条岗位快照（以 job_id 作为主键）
     */
    public void saveOrUpdateSnapshot(LiepinEntity entity) {
        if (entity == null || entity.getJobId() == null) {
            return;
        }
        try {
            LiepinEntity existing = liepinMapper.selectById(entity.getJobId());
            LocalDateTime now = LocalDateTime.now();
            if (existing == null) {
                entity.setCreateTime(now);
                entity.setUpdateTime(now);
                if (entity.getDelivered() == null) entity.setDelivered(0);
                liepinMapper.insert(entity);
            } else {
                // 保留 create_time，更新其他字段与 update_time
                entity.setCreateTime(existing.getCreateTime());
                entity.setUpdateTime(now);
                if (entity.getDelivered() == null) entity.setDelivered(existing.getDelivered());
                liepinMapper.updateById(entity);
            }
        } catch (Exception e) {
            log.warn("保存猎聘岗位快照失败 job_id={}: {}", entity.getJobId(), e.getMessage());
        }
    }

    /**
     * 仅在不存在时插入岗位快照（默认 delivered=0）；存在则跳过
     */
    public void insertSnapshotIfNotExists(LiepinEntity entity) {
        if (entity == null || entity.getJobId() == null) {
            return;
        }
        try {
            LiepinEntity existing = liepinMapper.selectById(entity.getJobId());
            if (existing == null) {
                LocalDateTime now = LocalDateTime.now();
                entity.setCreateTime(now);
                entity.setUpdateTime(now);
                if (entity.getDelivered() == null) entity.setDelivered(0);
                liepinMapper.insert(entity);
            } else {
                // already exists, skip
            }
        } catch (Exception e) {
            log.warn("插入猎聘岗位快照失败 job_id={}: {}", entity.getJobId(), e.getMessage());
        }
    }

    /**
     * 取出所有「已投递」岗位的 jobId，用于本轮投递前的去重。
     *
     * <p><b>为什么需要（2026-12-01）：</b>实测同一个岗位在一天内被判定了 121 次
     * （「某杭州在线社交/媒体公司·业务交付工程师」），因为每轮都重新导航、重新抓同一批
     * 搜索结果，而这一批里绝大多数是早就投过的老岗位。每判一个都要走完
     * 地域/黑名单/学历/薪资/方向全套逻辑，纯属浪费。
     *
     * <p>智联在 11-29 已经用「标题+公司」的文本键做过同样的事，猎聘一直没补。
     * 猎聘这边能拿到稳定的 {@code job_id}，所以直接用 ID 去重，比文本匹配更准确、
     * 也不会因为标题里的空格/符号差异而漏判。
     *
     * @return 已投递岗位的 jobId 集合；查询失败时返回空集合（退化为不去重，不影响投递）
     */
    public java.util.Set<Long> listDeliveredJobIds() {
        java.util.Set<Long> ids = new java.util.HashSet<>();
        try {
            // 只查 job_id 一列：一万多行也只传输一个 Long，比整行实体轻得多
            QueryWrapper<LiepinEntity> w = new QueryWrapper<>();
            w.select("job_id").eq("delivered", 1);
            List<LiepinEntity> rows = liepinMapper.selectList(w);
            if (rows == null) {
                return ids;
            }
            for (LiepinEntity e : rows) {
                if (e.getJobId() != null) {
                    ids.add(e.getJobId());
                }
            }
        } catch (Exception e) {
            // 纯性能优化，失败就当没去重，绝不因此中断投递
            log.warn("读取猎聘已投递 jobId 失败（本次不做去重）：{}", e.getMessage());
        }
        return ids;
    }

    /**
     * 标记岗位为已投递（delivered=1），如存在该记录
     */
    public void markDelivered(Long jobId) {
        if (jobId == null) return;
        try {
            LiepinEntity existing = liepinMapper.selectById(jobId);
            if (existing != null) {
                LiepinEntity update = new LiepinEntity();
                update.setJobId(jobId);
                update.setDelivered(1);
                update.setCreateTime(existing.getCreateTime());
                update.setUpdateTime(LocalDateTime.now());
                liepinMapper.updateById(update);
            }
        } catch (Exception e) {
            log.warn("更新投递状态失败 job_id={}: {}", jobId, e.getMessage());
        }
    }

    /**
     * 批量插入岗位快照（仅不存在时），减少单次网络响应后的数据库操作时间
     */
    public void insertSnapshotsIfNotExistsBatch(java.util.List<LiepinEntity> entities) {
        if (entities == null || entities.isEmpty()) return;

        // 收集待处理的 jobId
        java.util.Set<Long> ids = new java.util.HashSet<>();
        for (LiepinEntity e : entities) {
            if (e != null && e.getJobId() != null) ids.add(e.getJobId());
        }
        if (ids.isEmpty()) return;

        // 批量查询已存在的记录
        java.util.List<Long> idList = new java.util.ArrayList<>(ids);
        java.util.List<LiepinEntity> existing = liepinMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<LiepinEntity>()
                        .in("job_id", idList)
        );
        java.util.Set<Long> existingIds = new java.util.HashSet<>();
        if (existing != null) {
            for (LiepinEntity e : existing) {
                if (e != null && e.getJobId() != null) existingIds.add(e.getJobId());
            }
        }

        // 过滤出需要插入的记录
        java.util.List<LiepinEntity> toInsert = new java.util.ArrayList<>();
        LocalDateTime now = LocalDateTime.now();
        for (LiepinEntity e : entities) {
            if (e == null || e.getJobId() == null) continue;
            if (existingIds.contains(e.getJobId())) continue;
            if (e.getCreateTime() == null) e.setCreateTime(now);
            e.setUpdateTime(now);
            if (e.getDelivered() == null) e.setDelivered(0);
            toInsert.add(e);
        }
        if (toInsert.isEmpty()) return;

        // 使用JDBC批量插入以提升性能
        String sql = "INSERT INTO liepin_data (" +
                "job_id, job_title, job_link, job_salary_text, job_area, job_edu_req, job_exp_req, job_publish_time, " +
                "comp_id, comp_name, comp_industry, comp_scale, " +
                "hr_id, hr_name, hr_title, hr_im_id, delivered, create_time, update_time) " +
                "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)";
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            conn.setAutoCommit(false);
            for (LiepinEntity e : toInsert) {
                // 1 job_id
                if (e.getJobId() == null) ps.setNull(1, Types.BIGINT); else ps.setLong(1, e.getJobId());
                // 2 job_title
                if (e.getJobTitle() == null) ps.setNull(2, Types.VARCHAR); else ps.setString(2, e.getJobTitle());
                // 3 job_link
                if (e.getJobLink() == null) ps.setNull(3, Types.VARCHAR); else ps.setString(3, e.getJobLink());
                // 4 job_salary_text
                if (e.getJobSalaryText() == null) ps.setNull(4, Types.VARCHAR); else ps.setString(4, e.getJobSalaryText());
                // 5 job_area
                if (e.getJobArea() == null) ps.setNull(5, Types.VARCHAR); else ps.setString(5, e.getJobArea());
                // 6 job_edu_req
                if (e.getJobEduReq() == null) ps.setNull(6, Types.VARCHAR); else ps.setString(6, e.getJobEduReq());
                // 7 job_exp_req
                if (e.getJobExpReq() == null) ps.setNull(7, Types.VARCHAR); else ps.setString(7, e.getJobExpReq());
                // 8 job_publish_time
                if (e.getJobPublishTime() == null) ps.setNull(8, Types.VARCHAR); else ps.setString(8, e.getJobPublishTime());
                // 9 comp_id
                if (e.getCompId() == null) ps.setNull(9, Types.BIGINT); else ps.setLong(9, e.getCompId());
                // 10 comp_name
                if (e.getCompName() == null) ps.setNull(10, Types.VARCHAR); else ps.setString(10, e.getCompName());
                // 11 comp_industry
                if (e.getCompIndustry() == null) ps.setNull(11, Types.VARCHAR); else ps.setString(11, e.getCompIndustry());
                // 12 comp_scale
                if (e.getCompScale() == null) ps.setNull(12, Types.VARCHAR); else ps.setString(12, e.getCompScale());
                // 13 hr_id
                if (e.getHrId() == null) ps.setNull(13, Types.VARCHAR); else ps.setString(13, e.getHrId());
                // 14 hr_name
                if (e.getHrName() == null) ps.setNull(14, Types.VARCHAR); else ps.setString(14, e.getHrName());
                // 15 hr_title
                if (e.getHrTitle() == null) ps.setNull(15, Types.VARCHAR); else ps.setString(15, e.getHrTitle());
                // 16 hr_im_id
                if (e.getHrImId() == null) ps.setNull(16, Types.VARCHAR); else ps.setString(16, e.getHrImId());
                // 17 delivered
                if (e.getDelivered() == null) ps.setNull(17, Types.INTEGER); else ps.setInt(17, e.getDelivered());
                // 18 create_time
                // 统一写 ISO 字符串（LocalDateTime.toString()），与单条插入路径（MyBatis）保持一致的存储格式。
                // 原来这里是 setTimestamp，SQLite JDBC 会存成毫秒数字（1796807179322），
                // 导致同一列里数字和字符串两种格式混用，按日期做 SQL 过滤/统计时会漏掉数字格式的记录。
                if (e.getCreateTime() == null) ps.setNull(18, Types.VARCHAR); else ps.setString(18, e.getCreateTime().toString());
                // 19 update_time
                if (e.getUpdateTime() == null) ps.setNull(19, Types.VARCHAR); else ps.setString(19, e.getUpdateTime().toString());

                ps.addBatch();
            }
            ps.executeBatch();
            conn.commit();
        } catch (Exception e) {
            log.warn("批量插入猎聘岗位快照失败: {}", e.getMessage());
        }
    }

    // ==================== Config相关方法 ====================

    /**
     * 获取第一条配置记录（通常只有一条）
     */
    public LiepinConfigEntity getFirstConfig() {
        QueryWrapper<LiepinConfigEntity> wrapper = new QueryWrapper<>();
        wrapper.orderByAsc("id");
        wrapper.last("LIMIT 1");
        return liepinConfigMapper.selectOne(wrapper);
    }

    /**
     * 更新配置
     */
    public LiepinConfigEntity updateConfig(LiepinConfigEntity config) {
        config.setUpdatedAt(LocalDateTime.now());
        liepinConfigMapper.updateById(config);
        return config;
    }

    /**
     * 保存或更新第一条配置（选择性更新）
     * 如果数据库中没有记录，则插入新记录；否则更新第一条记录
     */
    public LiepinConfigEntity saveOrUpdateFirstSelective(LiepinConfigEntity config) {
        LiepinConfigEntity existing = getFirstConfig();
        if (existing == null) {
            // 不存在记录，插入新配置
            config.setCreatedAt(LocalDateTime.now());
            config.setUpdatedAt(LocalDateTime.now());
            liepinConfigMapper.insert(config);
            return config;
        }
        // 存在记录，选择性更新非null字段
        config.setId(existing.getId());
        if (config.getKeywords() != null) {
            existing.setKeywords(config.getKeywords());
        }
        if (config.getCity() != null) {
            existing.setCity(config.getCity());
        }
        if (config.getSalaryCode() != null) {
            existing.setSalaryCode(config.getSalaryCode());
        }
        // 新增筛选项与黑名单：漏掉这几行的直接后果是"页面上选了筛选条件、点保存、
        // 刷新后又变回空"——因为 updateById 只写进 existing 里被赋过值的字段。
        // 这里用 null 判断而不是非空判断：前端清空选项时传的是空串（非 null），
        // 必须能落库才能真正取消筛选；字段整个没传（null）时才保持原值。
        if (config.getExperience() != null) {
            existing.setExperience(config.getExperience());
        }
        if (config.getDegree() != null) {
            existing.setDegree(config.getDegree());
        }
        if (config.getCompanySize() != null) {
            existing.setCompanySize(config.getCompanySize());
        }
        if (config.getActivity() != null) {
            existing.setActivity(config.getActivity());
        }
        if (config.getBlacklist() != null) {
            existing.setBlacklist(config.getBlacklist());
        }
        if (config.getSendResume() != null) {
            existing.setSendResume(config.getSendResume());
        }
        existing.setUpdatedAt(LocalDateTime.now());
        liepinConfigMapper.updateById(existing);
        return existing;
    }

    // ==================== Option相关方法 ====================

    /**
     * 根据类型获取选项列表
     */
    public List<LiepinOptionEntity> getOptionsByType(String type) {
        QueryWrapper<LiepinOptionEntity> wrapper = new QueryWrapper<>();
        wrapper.eq("type", type);
        wrapper.orderByAsc("sort_order", "id");
        return liepinOptionMapper.selectList(wrapper);
    }

    /**
     * 根据类型和代码获取选项
     */
    public LiepinOptionEntity getOptionByTypeAndCode(String type, String code) {
        QueryWrapper<LiepinOptionEntity> wrapper = new QueryWrapper<>();
        wrapper.eq("type", type);
        wrapper.eq("code", code);
        return liepinOptionMapper.selectOne(wrapper);
    }

    /**
     * 根据类型和名称获取代码
     */
    public String getCodeByTypeAndName(String type, String name) {
        QueryWrapper<LiepinOptionEntity> wrapper = new QueryWrapper<>();
        wrapper.eq("type", type);
        wrapper.eq("name", name);
        LiepinOptionEntity entity = liepinOptionMapper.selectOne(wrapper);
        return entity != null ? entity.getCode() : "";
    }

    /**
     * 根据类型和代码获取名称
     */
    public String getNameByTypeAndCode(String type, String code) {
        LiepinOptionEntity entity = getOptionByTypeAndCode(type, code);
        return entity != null ? entity.getName() : code;
    }

    /**
     * 规范化城市为名称
     * 如果传入的是代码，则查找对应的名称；否则直接返回
     */
    public String normalizeCityToName(String cityCodeOrName) {
        if (cityCodeOrName == null || cityCodeOrName.isEmpty()) {
            return "";
        }
        // 尝试作为代码查找
        LiepinOptionEntity entity = getOptionByTypeAndCode("city", cityCodeOrName);
        if (entity != null) {
            return entity.getName();
        }
        // 如果找不到，直接返回原值（可能是手动输入的城市名）
        return cityCodeOrName;
    }

    /**
     * 规范化城市为名称列表，支持多选（逗号 / 中文逗号 / 括号列表）。
     * 传入代码转成名称，传入名称原样保留，未知值也原样保留（手填城市码场景）。
     */
    public String normalizeCitiesToNames(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return "";
        }
        String s = raw.trim().replace('，', ',');
        if (s.startsWith("[") && s.endsWith("]")) {
            s = s.substring(1, s.length() - 1);
        }
        java.util.List<String> names = new java.util.ArrayList<>();
        for (String part : s.split(",")) {
            String token = part.trim().replaceAll("^\"|\"$", "");
            if (token.isEmpty()) {
                continue;
            }
            String name = normalizeCityToName(token);
            if (!names.contains(name)) {
                names.add(name);
            }
        }
        return String.join(",", names);
    }
}
