package com.offerpilot.application.service;

import com.offerpilot.application.entity.LocalFilterConfigEntity;
import com.offerpilot.application.mapper.LocalFilterConfigMapper;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 本地判定配置服务（三个平台共用一套配置）。
 *
 * <p>配置只有一行（id=1）。启动时兜底建表并写入默认行，避免老库没有这张表导致 500。</p>
 *
 * <p><b>与各平台 {@code xxx_config} 的关系：</b>平台配置表仍然保留，
 * 但其中的 degree/experience/company_size/activity 等筛选字段<b>不再下发到站点</b>，
 * 也不再参与投递判定——判定统一走这里。平台配置表只保留"搜索必需"的部分
 * （关键词、城市、以及平台特有的参数如 Boss 的 jobType）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LocalFilterService {

    /** 单行配置固定主键 */
    public static final long SINGLETON_ID = 1L;

    /**
     * 默认投递方向（用户可在「本地判定」页编辑）。
     * <p>语义变了：方向闸门现在是<b>白名单</b>——标题命中其中之一才投，
     * 不再是"命中内置排除词就跳过"（排除交给黑名单）。</p>
     */
    public static final String DEFAULT_DIRECTIONS = "Agent,智能体,大模型,LLM,RAG,AI应用";

    private final LocalFilterConfigMapper mapper;
    /** 仅用于首次从猎聘配置继承时直接查库，避免与 LiepinService 循环依赖 */
    private final javax.sql.DataSource dataSource;

    @PostConstruct
    public void ensureTableExists() {
        try {
            mapper.ensureTable();
            log.info("[本地判定] 配置表检查完成");
        } catch (Exception e) {
            log.warn("[本地判定] 建表失败（可能表已存在）: {}", e.getMessage());
        }
        // 老库补列：表已经存在时 CREATE TABLE IF NOT EXISTS 不会加新列，
        // 缺列会让 MyBatis-Plus 的全列查询直接 500。
        try {
            mapper.addRelevanceExcludeColumn();
        } catch (Exception ignored) {
            // 列已存在，忽略
        }
        try {
            mapper.addRelevanceIncludeColumn();
        } catch (Exception ignored) {
            // 列已存在，忽略
        }
        try {
            if (mapper.selectById(SINGLETON_ID) == null) {
                LocalFilterConfigEntity def = new LocalFilterConfigEntity();
                def.setId(SINGLETON_ID);
                def.setRelevance(1);
                def.setRelevanceInclude(DEFAULT_DIRECTIONS);
                def.setUpdatedAt(LocalDateTime.now());
                mapper.insert(def);
                log.info("[本地判定] 已写入默认配置行（全部不限，方向闸门开启）");
            }
        } catch (Exception e) {
            log.warn("[本地判定] 初始化默认配置失败: {}", e.getMessage());
        }
    }

    /** 首次读取时是否已尝试过从猎聘配置迁移（只试一次） */
    private volatile boolean migrationTried = false;

    /** 读取配置；表为空时返回一份全默认值（不落库，避免只读路径写库） */
    public LocalFilterConfigEntity get() {
        LocalFilterConfigEntity c = null;
        try {
            c = mapper.selectById(SINGLETON_ID);
        } catch (Exception e) {
            log.warn("[本地判定] 读取配置失败，使用默认值: {}", e.getMessage());
        }
        // 关键兜底：新建的统一配置如果还全是空，直接生效等于"全部不限"，
        // 一启动就会把站点返回的岗位全部投出去。这里从猎聘原有配置继承一次
        // （猎聘的筛选字段最完整），只返回不落库，用户在前端保存后即以页面为准。
        if (c != null && isEmptyFilter(c) && !migrationTried) {
            migrationTried = true;
            LocalFilterConfigEntity migrated = migrateFromLiepin();
            if (migrated != null) {
                log.info("[本地判定] 统一配置为空，已从猎聘配置继承：学历={}, 经验={}, 规模={}, 活跃={}",
                        migrated.getDegree(), migrated.getExperience(),
                        migrated.getCompanySize(), migrated.getActivity());
                return migrated;
            }
        }
        if (c != null) {
            return c;
        }
        LocalFilterConfigEntity def = new LocalFilterConfigEntity();
        def.setId(SINGLETON_ID);
        def.setRelevance(1);
        return def;
    }

    /** 所有筛选条件是否都为空（null 或空串） */
    private boolean isEmptyFilter(LocalFilterConfigEntity c) {
        return isBlank(c.getDegree()) && isBlank(c.getExperience())
                && isBlank(c.getCompanySize()) && isBlank(c.getActivity())
                && c.getSalaryMin() == null && c.getSalaryMax() == null;
    }

    private boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    /**
     * 从 liepin_config 继承一份筛选条件（只在统一配置还是空的时候用一次）。
     * <p>直接走 JDBC，避免与 LiepinService 产生循环依赖；表不存在时静默返回 null。</p>
     */
    private LocalFilterConfigEntity migrateFromLiepin() {
        String sql = "SELECT degree, experience, company_size, activity, salary_code FROM liepin_config LIMIT 1";
        try (java.sql.Connection conn = dataSource.getConnection();
             java.sql.Statement st = conn.createStatement();
             java.sql.ResultSet rs = st.executeQuery(sql)) {
            if (!rs.next()) {
                return null;
            }
            LocalFilterConfigEntity e = new LocalFilterConfigEntity();
            e.setId(SINGLETON_ID);
            e.setDegree(rs.getString("degree"));
            e.setExperience(rs.getString("experience"));
            e.setCompanySize(rs.getString("company_size"));
            e.setActivity(rs.getString("activity"));
            // 猎聘薪资是 "10$25" 这种 k/月格式，拆成 min/max
            String salary = rs.getString("salary_code");
            if (salary != null) {
                String[] parts = salary.split("[$,，]");
                if (parts.length >= 2) {
                    try {
                        e.setSalaryMin(Integer.parseInt(parts[0].replaceAll("[^0-9]", "")));
                        e.setSalaryMax(Integer.parseInt(parts[1].replaceAll("[^0-9]", "")));
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
            e.setRelevance(1);
            return e;
        } catch (Exception ex) {
            log.debug("[本地判定] 从猎聘配置继承失败（表可能尚未创建）: {}", ex.getMessage());
            return null;
        }
    }

    /** 保存配置（单行 upsert） */
    public LocalFilterConfigEntity save(LocalFilterConfigEntity entity) {
        if (entity == null) {
            throw new IllegalArgumentException("配置不能为空");
        }
        entity.setId(SINGLETON_ID);
        entity.setUpdatedAt(LocalDateTime.now());
        if (entity.getRelevance() == null) {
            entity.setRelevance(1);
        }
        LocalFilterConfigEntity existing = null;
        try {
            existing = mapper.selectById(SINGLETON_ID);
        } catch (Exception ignored) {
        }
        if (existing == null) {
            mapper.insert(entity);
        } else {
            mapper.updateById(entity);
        }
        log.info("[本地判定] 配置已保存: 学历={}, 经验={}, 规模={}, 薪资={}-{}, 活跃={}, 方向闸门={}",
                entity.getDegree(), entity.getExperience(), entity.getCompanySize(),
                entity.getSalaryMin(), entity.getSalaryMax(), entity.getActivity(), entity.getRelevance());
        return entity;
    }

    /**
     * 把逗号分隔的配置串拆成列表，「不限」与空串一律剔除。
     * <p>三个平台共用这一份解析，避免各写一遍导致 trim/去空档不一致。</p>
     */
    public static List<String> split(String value) {
        List<String> out = new ArrayList<>();
        if (value == null || value.trim().isEmpty()) {
            return out;
        }
        // 兼容前端：多选用逗号，自定义排除词支持换行（用户习惯一行一个）
        //
        // 2026-12-09 修正语义：「不限」不再被剔除。它代表"岗位标注了不限"这个
        // 具体取值 —— 勾了「经验不限」就是只投写着"经验不限"的岗位，
        // 而不是"这一项不限制"。想要全部，请把各档位全选上。
        // 配置留空（split 返回空列表）才是"这一项不筛"。
        for (String part : value.split("[,，\\r\\n]+")) {
            String v = part.trim();
            if (v.isEmpty()) {
                continue;
            }
            // 历史值兼容：老配置里规模写的是「5000-10000人」，
            // 2026-12-09 起统一成「5000-9999人」（与 Boss 档位一致），这里做一次归一化，
            // 老配置不用手工重勾也不会失效。
            if ("5000-10000人".equals(v)) {
                v = "5000-9999人";
            }
            out.add(v);
        }
        return out;
    }

}
