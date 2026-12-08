package com.offerpilot.application.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.offerpilot.application.entity.ZhilianConfigEntity;
import com.offerpilot.application.entity.ZhilianOptionEntity;
import com.offerpilot.application.entity.ZhilianJobDataEntity;
import com.offerpilot.application.mapper.ZhilianConfigMapper;
import com.offerpilot.application.mapper.ZhilianOptionMapper;
import com.offerpilot.application.mapper.ZhilianJobDataMapper;
import com.offerpilot.worker.zhilian.ZhilianConfig;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import jakarta.annotation.PostConstruct;
import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.Statement;
import java.util.*;
import java.util.stream.Collectors;

@Service
@Slf4j
@RequiredArgsConstructor
public class ZhilianService {
    private final ZhilianConfigMapper zhilianConfigMapper;
    private final ZhilianOptionMapper zhilianOptionMapper;
    private final ZhilianJobDataMapper zhilianJobDataMapper;
    private final DataSource dataSource;
    /** 当前激活账号：日额度、投递记录归属都要按它区分（同一平台可以存多个智联号） */
    private final AccountScope accountScope;

    /** 日额度统计用的 JdbcTemplate（懒建，见 {@link #quotaJdbc()}） */
    private volatile org.springframework.jdbc.core.JdbcTemplate quotaJdbc;

    private static final String PLATFORM = "zhilian";

    /**
     * 区县级城市名 → 父级地级市码（智联：保定 = 570）。
     *
     * <p><b>2026-11-29 实测依据：</b>智联的城市筛选只到地级市。容城县的码
     * {@code 130629} 请求搜索页返回空结果页（26.8KB，与无意义码一致），
     * 而保定 {@code jl=570} 的结果里容城出现 80 次 —— 雄安三县的岗位都归档在保定下面。
     * 所以"只投容城"必须按保定搜 + 按地域字段过滤。</p>
     *
     * <p>按用户要求收窄为只有容城县。</p>
     */
    private static final java.util.Map<String, String> DISTRICT_TO_PARENT_CITY = java.util.Map.of(
            "容城县", "570");

    /**
     * 智联的区县城市码 → 名称。
     *
     * <p>前端保存的是<b>城市码</b>（多选时逗号分隔），不是名称，所以必须按码反向查一次，
     * 否则从界面上选"容城县"存进库的是 {@code 130629}，只按名称匹配就静默失效了。</p>
     */
    private static final java.util.Map<String, String> DISTRICT_CODE_TO_NAME = java.util.Map.of(
            "130629", "容城县");

    /** 获取第一条配置（通常只有一条） */
    public ZhilianConfigEntity getFirstConfig() {
        QueryWrapper<ZhilianConfigEntity> wrapper = new QueryWrapper<>();
        wrapper.last("LIMIT 1");
        return zhilianConfigMapper.selectOne(wrapper);
    }

    /** 从专表构建 ZhilianConfig */
    public ZhilianConfig loadZhilianConfig() {
        ZhilianConfigEntity entity = getFirstConfig();
        ZhilianConfig config = new ZhilianConfig();
        if (entity == null) {
            log.warn("zhilian_config 表为空，使用默认空配置");
            config.setKeywords(new ArrayList<>());
            config.setCityCode("0");
            config.setSalary("0");
            return config;
        }

        // 关键词解析：支持逗号或括号列表
        config.setKeywords(parseListString(entity.getKeywords()));

        // 城市：中文名映射到代码；缺省或“不限”映射为 0
        String city = safeTrim(entity.getCityCode());
        if (city == null || city.isEmpty() || "不限".equals(city)) {
            config.setCityCode("0");
        } else if (city.chars().allMatch(ch -> Character.isDigit(ch) || ch == ',' || ch == '，')) {
            // 多城市：逗号分隔的城市码原样保留，由容器的 resolveCityCodes() 拆成多轮；
            // 这里如果按"城市名"去查表会查不到，然后被回退成 0（全国），多选就白选了
            config.setCityCode(city.replace('，', ',').replace(" ", ""));
        } else if (city.chars().allMatch(Character::isDigit)) {
            config.setCityCode(city);
        } else {
            String code = getCodeByTypeAndName("city", city);
            if (code == null) {
                log.warn("智联配置中的城市 {} 未在 zhilian_option 表中找到，回退为 0", city);
                config.setCityCode("0");
            } else {
                config.setCityCode(code);
            }
        }

        // 区县级城市（目前只有容城县）→ 搜索用保定(570) + 地域过滤。
        // 智联的城市筛选同样只到地级市：容城的码直接请求搜索页返回的是空结果页，
        // 而保定 jl=570 的结果里容城出现 80 次。
        //
        // 注意前端存的是**城市码**（"130629" 这种）而不是名称，所以这里按码判一次 ——
        // 只按名称查会漏掉通过界面选择的情况，过滤就静默失效了。
        //
        // 关键：cityCode 是多城市逗号串（例如「530,765,653,801,130629」），
        // 必须逐个 token 判。旧写法把整串喂给 DISTRICT_CODE_TO_NAME 查表，
        // 多选时永远 miss，容城会被静默丢掉，用户会以为"选了但没生效"。
        List<String> zlAreaFilter = new ArrayList<>();
        List<String> zlResolved = new ArrayList<>();
        for (String raw : config.getCityCode() == null ? new ArrayList<String>()
                : java.util.Arrays.asList(config.getCityCode().replace('，', ',').split(","))) {
            String token = raw == null ? "" : raw.trim();
            if (token.isEmpty()) {
                continue;
            }
            String district = DISTRICT_CODE_TO_NAME.get(token);
            if (district == null && DISTRICT_TO_PARENT_CITY.containsKey(token)) {
                district = token;
            }
            String parent = district == null ? null : DISTRICT_TO_PARENT_CITY.get(district);
            if (parent != null) {
                // 区县：搜索用父城市码 + 区县名进白名单
                if (!zlResolved.contains(parent)) {
                    zlResolved.add(parent);
                }
                zlAreaFilter.add(district);
            } else if (!zlResolved.contains(token)) {
                zlResolved.add(token);
            }
        }
        if (!zlResolved.isEmpty()) {
            config.setCityCode(String.join(",", zlResolved));
        }
        if (!zlAreaFilter.isEmpty()) {
            config.setAreaFilter(new ArrayList<>(new java.util.LinkedHashSet<>(zlAreaFilter)));
            // scope：地域白名单只对父城市生效，否则「北京+容城县」多选时北京结果会被判掉
            List<String> zlScope = new ArrayList<>();
            for (String d : zlAreaFilter) {
                String p = DISTRICT_TO_PARENT_CITY.get(d);
                if (p != null && !zlScope.contains(p)) {
                    zlScope.add(p);
                }
            }
            config.setAreaFilterScope(zlScope);
            log.info("智联城市含区县 {}，搜索改用父城市 {}，并启用地域过滤 {}",
                    zlAreaFilter, config.getCityCode(), config.getAreaFilter());
        }

        // 薪资：缺省或“不限”映射为 0，其它保持原值
        String salary = safeTrim(entity.getSalary());
        if (salary == null || salary.isEmpty() || "不限".equals(salary)) {
            config.setSalary("0");
        } else {
            config.setSalary(salary);
        }

        // 新增筛选：工作年限 / 学历 / 公司人数 / 发布者活跃度（"不限"或空 → null，表示不过滤）
        config.setExperience(normalizeFilter(entity.getExperience()));
        config.setDegree(normalizeFilter(entity.getDegree()));
        config.setCompanySize(normalizeFilter(entity.getCompanySize()));
        config.setActivity(normalizeFilter(entity.getActivity()));

        // 黑名单：换行 / 中英文逗号都当分隔符
        java.util.List<String> black = new ArrayList<>();
        String rawBlack = entity.getBlacklist();
        if (rawBlack != null) {
            for (String part : rawBlack.split("[\\n\\r,，;；]")) {
                String t = part.trim();
                if (!t.isEmpty()) {
                    black.add(t);
                }
            }
        }
        config.setBlacklist(black);
        return config;
    }

    /** "不限"、"-"、空 统一转成 null，其余原样返回 */
    private String normalizeFilter(String v) {
        String t = safeTrim(v);
        if (t == null || t.isEmpty() || "不限".equals(t) || "-".equals(t)) {
            return null;
        }
        return t;
    }

    public List<String> parseListString(String raw) {
        if (raw == null || raw.trim().isEmpty()) return new ArrayList<>();
        String s = raw.trim().replace('，', ',');
        if (s.startsWith("[") && s.endsWith("]")) s = s.substring(1, s.length() - 1);
        if (s.trim().isEmpty()) return new ArrayList<>();
        return java.util.Arrays.stream(s.split(","))
                .map(String::trim)
                .map(this::stripWrapperQuotes)
                .filter(str -> !str.isEmpty())
                .collect(Collectors.toList());
    }

    private String safeTrim(String s) { return s == null ? null : s.trim(); }

    private String stripWrapperQuotes(String value) {
        if (value == null || value.length() < 2) return value;
        char first = value.charAt(0);
        char last = value.charAt(value.length() - 1);
        if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
            return value.substring(1, value.length() - 1).trim();
        }
        return value;
    }

    /**
     * 选择性更新：若传入 ID 则按 ID 更新；否则更新第一条记录（不存在则插入）
     */
    public ZhilianConfigEntity updateConfig(ZhilianConfigEntity config) {
        if (config == null) return null;
        if (config.getId() != null) {
            zhilianConfigMapper.updateById(config);
            return zhilianConfigMapper.selectById(config.getId());
        }
        return saveOrUpdateFirstSelective(config);
    }

    /**
     * 保存或选择性更新第一条记录（仅覆盖非空字段）
     */
    public ZhilianConfigEntity saveOrUpdateFirstSelective(ZhilianConfigEntity incoming) {
        ZhilianConfigEntity first = getFirstConfig();
        java.time.LocalDateTime now = java.time.LocalDateTime.now();
        if (first == null) {
            ZhilianConfigEntity toInsert = new ZhilianConfigEntity();
            toInsert.setKeywords(incoming.getKeywords());
            toInsert.setCityCode(incoming.getCityCode());
            toInsert.setSalary(incoming.getSalary());
            // 首次插入同样要带上筛选与黑名单，否则新库里这些配置第一次保存就是丢的
            toInsert.setExperience(incoming.getExperience());
            toInsert.setDegree(incoming.getDegree());
            toInsert.setCompanySize(incoming.getCompanySize());
            toInsert.setActivity(incoming.getActivity());
            toInsert.setBlacklist(incoming.getBlacklist());
            toInsert.setCreatedAt(now);
            toInsert.setUpdatedAt(now);
            zhilianConfigMapper.insert(toInsert);
            return getFirstConfig();
        } else {
            ZhilianConfigEntity toUpdate = new ZhilianConfigEntity();
            toUpdate.setId(first.getId());
            if (incoming.getKeywords() != null) toUpdate.setKeywords(incoming.getKeywords());
            if (incoming.getCityCode() != null) toUpdate.setCityCode(incoming.getCityCode());
            if (incoming.getSalary() != null) toUpdate.setSalary(incoming.getSalary());
            // 新增筛选项 / 黑名单：只判断 null，不判断空串。
            // 空串代表用户主动清空了该条件（需要真正写库才能取消筛选），
            // null 代表请求里没带这个字段（保持库里原值）。
            if (incoming.getExperience() != null) toUpdate.setExperience(incoming.getExperience());
            if (incoming.getDegree() != null) toUpdate.setDegree(incoming.getDegree());
            if (incoming.getCompanySize() != null) toUpdate.setCompanySize(incoming.getCompanySize());
            if (incoming.getActivity() != null) toUpdate.setActivity(incoming.getActivity());
            if (incoming.getBlacklist() != null) toUpdate.setBlacklist(incoming.getBlacklist());
            toUpdate.setCreatedAt(first.getCreatedAt());
            toUpdate.setUpdatedAt(now);
            zhilianConfigMapper.updateById(toUpdate);
            return zhilianConfigMapper.selectById(first.getId());
        }
    }

    // ========== Option 辅助 ==========

    public List<ZhilianOptionEntity> getOptionsByType(String type) {
        return zhilianOptionMapper.selectList(
                new QueryWrapper<ZhilianOptionEntity>()
                        .eq("type", type)
                        .orderByAsc("sort_order")
        );
    }

    public ZhilianOptionEntity getOptionByTypeAndCode(String type, String code) {
        return zhilianOptionMapper.selectOne(
                new QueryWrapper<ZhilianOptionEntity>()
                        .eq("type", type)
                        .eq("code", code)
                        .last("LIMIT 1")
        );
    }

    public String getCodeByTypeAndName(String type, String name) {
        ZhilianOptionEntity e = zhilianOptionMapper.selectOne(
                new QueryWrapper<ZhilianOptionEntity>()
                        .eq("type", type)
                        .eq("name", name)
                        .last("LIMIT 1")
        );
        return e == null ? null : e.getCode();
    }

    public String getNameByTypeAndCode(String type, String code) {
        ZhilianOptionEntity e = getOptionByTypeAndCode(type, code);
        return e == null ? null : e.getName();
    }

    // ==================== 数据表初始化与数据操作 ====================

    @PostConstruct
    public void ensureZhilianDataTableExists() {
        String createSql = "CREATE TABLE IF NOT EXISTS zhilian_data (" +
                " id INTEGER PRIMARY KEY AUTOINCREMENT," +
                " job_id VARCHAR(64)," +
                " job_title VARCHAR(200)," +
                " job_link VARCHAR(300)," +
                " salary VARCHAR(100)," +
                " location VARCHAR(100)," +
                " experience VARCHAR(100)," +
                " degree VARCHAR(100)," +
                " company_name VARCHAR(200)," +
                " delivery_status VARCHAR(20) DEFAULT '未投递'," +
                " create_time DATETIME," +
                " update_time DATETIME," +
                " account_key TEXT" +
                ")";
        // 配置表兜底建表：列必须与 ZhilianConfigEntity 一致。
        // 注意 city_code 与 salary 是智联自己的列名（不是 city/salary_code）。
        String createConfigSql = "CREATE TABLE IF NOT EXISTS zhilian_config (" +
                " id            INTEGER PRIMARY KEY AUTOINCREMENT," +
                " keywords      VARCHAR(500)," +
                " city_code     VARCHAR(200)," +
                " salary        VARCHAR(50)," +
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
            // 兼容旧库：智联新增的四个筛选列 + 黑名单列。
            // 这一段原来完全缺失 —— 老库升级后 /api/zhilian/config 会直接
            // "no such column: experience"，整个智联页面打不开。
            SqliteSchemaSupport.ensureColumns(conn, "zhilian_config",
                    SqliteSchemaSupport.columnsOf("TEXT",
                            "experience", "degree", "company_size", "activity", "blacklist"));
            // 日额度改成按账号之后，投递记录要能区分"是哪个号投的"。
            // 老库补列时留空，空值按默认账号算（口径见 countDeliveredToday）。
            SqliteSchemaSupport.ensureColumns(conn, "zhilian_data",
                    SqliteSchemaSupport.columnsOf("TEXT", "account_key"));
            log.info("确保 zhilian_data / zhilian_config 表已存在");
        } catch (Exception e) {
            log.warn("创建 zhilian_data 表失败: {}", e.getMessage());
        }
    }

    public boolean existsByJobId(String jobId) {
        if (jobId == null || jobId.trim().isEmpty()) return false;
        QueryWrapper<ZhilianJobDataEntity> w = new QueryWrapper<>();
        w.eq("job_id", jobId).last("LIMIT 1");
        Long c = zhilianJobDataMapper.selectCount(w);
        return c != null && c > 0;
    }

    public boolean existsByTitleAndCompany(String jobTitle, String companyName) {
        if (jobTitle == null || companyName == null) return false;
        QueryWrapper<ZhilianJobDataEntity> w = new QueryWrapper<>();
        w.eq("job_title", jobTitle).eq("company_name", companyName).last("LIMIT 1");
        Long c = zhilianJobDataMapper.selectCount(w);
        return c != null && c > 0;
    }

    /**
     * 一次性取出所有<b>已投递</b>岗位的「标题 + 公司」，供 worker 在内存里做去重。
     *
     * <p><b>为什么批量取而不是逐条查（2026-11-29）：</b>
     * 智联每屏 20 条，一次运行要扫上百条。逐条 {@code existsByTitleAndCompany} 就是上百次 SQL，
     * 而这里一次查询就能拿到全部（库里 1015 行，毫秒级）。
     * worker 侧拿到集合后，卡片层直接 {@code contains} 判断，零额外 IO。</p>
     *
     * <p><b>为什么只取"已投递"：</b>"未投递"的记录是采集了但没投出去的
     * （被过滤 / 点投递失败），这类岗位下次还应该允许重新尝试；
     * 只有"已投递"才代表"这个岗位已经处理完，不必再看"。</p>
     *
     * <p><b>返回值里公司名已经清洗过</b>（去掉换行与首尾空白）——
     * 库里的 {@code company_name} 实际存的是 {@code "\n        公司名\n      "}，
     * 不洗的话拿卡片文本去匹配永远对不上。键格式为 {@code 标题\u0001公司}，
     * 用不可见字符分隔，避免"标题含公司名"这类串味。</p>
     */
    public List<String> listDeliveredTitleCompanyKeys() {
        List<String> keys = new ArrayList<>();
        try {
            QueryWrapper<ZhilianJobDataEntity> w = new QueryWrapper<>();
            w.eq("delivery_status", "已投递");
            List<ZhilianJobDataEntity> rows = zhilianJobDataMapper.selectList(w);
            if (rows == null) return keys;
            for (ZhilianJobDataEntity e : rows) {
                String t = normalizeKeyPart(e.getJobTitle());
                String c = normalizeKeyPart(e.getCompanyName());
                if (t.isEmpty() || c.isEmpty()) continue;
                keys.add(t + "\u0001" + c);
            }
        } catch (Exception e) {
            log.warn("读取已投递岗位列表失败（本次不做去重，仅为性能优化）：{}", e.getMessage());
        }
        return keys;
    }

    /** 去掉所有空白字符 —— 库里存的标题/公司名可能带换行缩进，保留空白会导致匹配失败 */
    private String normalizeKeyPart(String s) {
        return s == null ? "" : s.replaceAll("\\s+", "");
    }

    public void insertJob(ZhilianJobDataEntity entity) {
        if (entity == null) return;
        LocalDateTime now = LocalDateTime.now();
        entity.setCreateTime(now);
        entity.setUpdateTime(now);
        if (entity.getDeliveryStatus() == null) entity.setDeliveryStatus("未投递");
        zhilianJobDataMapper.insert(entity);
    }

    public void markDeliveredByJobId(String jobId) {
        if (jobId == null || jobId.trim().isEmpty()) return;
        ZhilianJobDataEntity upd = new ZhilianJobDataEntity();
        upd.setDeliveryStatus("已投递");
        upd.setAccountKey(currentAccountKey());
        upd.setUpdateTime(LocalDateTime.now());
        com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<ZhilianJobDataEntity> uw =
                new com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<>();
        uw.eq("job_id", jobId);
        zhilianJobDataMapper.update(upd, uw);
    }

    public void markDeliveredByTitleAndCompany(String jobTitle, String companyName) {
        if (jobTitle == null || companyName == null) return;
        ZhilianJobDataEntity upd = new ZhilianJobDataEntity();
        upd.setDeliveryStatus("已投递");
        upd.setAccountKey(currentAccountKey());
        upd.setUpdateTime(LocalDateTime.now());
        com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<ZhilianJobDataEntity> uw =
                new com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<>();
        uw.eq("job_title", jobTitle).eq("company_name", companyName);
        zhilianJobDataMapper.update(upd, uw);
    }

    /**
     * 统计今天（本地时间 00:00 起）<b>当前账号</b>已投递的岗位数。
     *
     * <p><b>口径：只算"方向对口、真正投递成功"的数量。</b>
     * 查 {@code zhilian_data.delivery_status = '已投递'} 且 {@code update_time} 落在今天 ——
     * 被过滤掉的岗位（方向无关 / 薪资不相交 / 黑名单 / 已投递）压根不会写这个状态，
     * 所以不占用当日额度。</p>
     *
     * <p><b>为什么查库而不是内存计数：</b>日配额必须扛得住进程重启。
     * 内存计数一重启就归零，关掉程序重开等于把配额重置 ——
     * 11-28 一天里进程重启了 15 次，靠内存计数等于没有上限。
     * {@link #markDeliveredByJobId} / {@link #markDeliveredByTitleAndCompany}
     * 每次投递成功都会写 {@code update_time = now()}，按它落今天统计就是真实当日投递量。</p>
     *
     * <p><b>为什么必须按账号隔离（2026-12-08 修正）：</b>100 次/天是智联给<b>单个账号</b>
     * 的配额。原来只按平台统计，A 号投的会算进 B 号的额度 —— 换号后新号一启动就"已满"，
     * 一天里实际能投的总量被两个号摊薄。现在按 {@code account_key} 过滤，换号即重新起算。</p>
     *
     * <p>存量的空 {@code account_key} 归默认账号（升级前的记录没有账号信息，无从回溯）。</p>
     */
    public long countDeliveredToday() {
        try {
            // 与 Boss 侧保持同一写法：区间比较（update_time 是 ISO 文本，字典序即时间序），
            // 不用 substr(update_time,1,10)=日期 —— 后者一旦将来补索引就用不上了。
            String startOfDay = LocalDate.now().atStartOfDay().toString();
            String key = currentAccountKey();
            StringBuilder sql = new StringBuilder(
                    "SELECT COUNT(*) FROM zhilian_data WHERE delivery_status = '已投递'"
                            + " AND update_time >= ?");
            List<Object> args = new ArrayList<>();
            args.add(startOfDay);
            if (accountScope == null || accountScope.isDefaultScope(PLATFORM)) {
                // 默认账号：升级前的存量行没有 account_key，归它
                sql.append(" AND (account_key IS NULL OR account_key = ?)");
            } else {
                sql.append(" AND account_key = ?");
            }
            args.add(key);
            Long count = quotaJdbc().queryForObject(sql.toString(), Long.class, args.toArray());
            return count == null ? 0L : count;
        } catch (Exception e) {
            log.warn("统计智联今日投递数失败（按 0 处理，不阻断投递）：{}", e.getMessage());
            return 0L;
        }
    }

    /** 日额度统计用的 JdbcTemplate（懒建；用 SQL 拼括号条件，口径一眼可见且可在单测里跑真实 SQLite） */
    private org.springframework.jdbc.core.JdbcTemplate quotaJdbc() {
        org.springframework.jdbc.core.JdbcTemplate jdbc = quotaJdbc;
        if (jdbc == null) {
            jdbc = new org.springframework.jdbc.core.JdbcTemplate(dataSource);
            quotaJdbc = jdbc;
        }
        return jdbc;
    }

    /** 当前激活账号的作用域 key；没有 Spring 上下文（单测）时退化为平台名 */
    private String currentAccountKey() {
        return accountScope == null ? PLATFORM : accountScope.key(PLATFORM);
    }
}
