package com.offerpilot.application.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.StringUtils;
import com.offerpilot.application.entity.BlacklistEntity;
import com.offerpilot.application.entity.BossConfigEntity;
import com.offerpilot.application.entity.BossIndustryEntity;
import com.offerpilot.application.entity.BossOptionEntity;
import com.offerpilot.application.mapper.BlacklistMapper;
import com.offerpilot.application.mapper.BossJobDataMapper;
import com.offerpilot.application.entity.BossJobDataEntity;
import com.offerpilot.application.mapper.BossConfigMapper;
import com.offerpilot.application.mapper.BossIndustryMapper;
import com.offerpilot.application.mapper.BossOptionMapper;
import com.offerpilot.worker.boss.BossConfig;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Boss数据服务
 * 统一管理所有Boss相关的数据访问和配置加载
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class BossService {

    private static final String NATIONWIDE_CITY_CODE = "100010000";

    /**
     * 区县级城市名 → 父级地级市码。
     *
     * <p><b>为什么需要这张表（2026-11-29 实测）：</b>Boss 的城市筛选只支持地级市。
     * 用容城县的行政区划码 {@code 130629} 直接请求岗位列表接口，返回 {@code total=0}，
     * 和乱填 {@code 999999} 的表现完全一致；{@code area} / {@code district} /
     * {@code businessDistrict} 这些参数逐个试过，{@code total} 恒为 300（参数被忽略）。
     * 唯一可用的是父级保定 {@code 101090200}（{@code total=285}）。</p>
     *
     * <p>而保定结果里本身就混着雄安三县 —— 实测 5 个关键词、每词 3 页，
     * 30 个唯一岗位中 12 个的地域是容城县/雄县（40%），地域字段写作
     * {@code 保定, 雄安新区, 容城县}。所以"投容城/雄安"的正确姿势是
     * <b>按保定搜 + 按地域字段过滤</b>，这张表就是把区县名映射回父城市码。</p>
     */
    /**
     * 区县级城市名 → 父级地级市码。
     *
     * <p><b>2026-11-29 实测依据：</b>Boss 的城市筛选只支持地级市。用容城县的行政区划码
     * {@code 130629} 直接请求岗位列表接口，返回 {@code total=0}，和乱填 {@code 999999}
     * 的表现完全一致；{@code area} / {@code district} / {@code businessDistrict} /
     * {@code multiCityBusinessDistrictCodeList} 这些参数逐个试过，{@code total} 恒为 300
     * （参数被忽略）。唯一可用的是父级保定 {@code 101090200}（{@code total=285}）。</p>
     *
     * <p>所以"只投容城"只能<b>按保定搜 + 按地域字段过滤</b>：卡片上的
     * {@code span.company-location} 写作"保定·容城县·雄安新区"，直接包含"容城县"，
     * 过滤够用。</p>
     *
     * <p><b>2026-11-29 按用户要求收窄为只有容城县</b>：雄安新区 / 雄县 / 安新县
     * 三个条目已移除，不再作为可选项。</p>
     */
    private static final java.util.Map<String, String> DISTRICT_TO_PARENT_CITY = java.util.Map.of(
            "容城县", "101090200");

    /**
     * 区县城市码 → 名称。
     * <p>前端保存的是<b>城市码</b>（多选时括号列表），只按名称匹配会漏掉从界面选择的情况。</p>
     */
    private static final java.util.Map<String, String> DISTRICT_CODE_TO_NAME = java.util.Map.of(
            "130629", "容城县");

    private final BossOptionMapper bossOptionMapper;
    private final BossIndustryMapper bossIndustryMapper;
    private final BossConfigMapper bossConfigMapper;
    private final BlacklistMapper blacklistMapper;
    private final BossJobDataMapper bossJobDataMapper;
    private final javax.sql.DataSource dataSource;
    /** 当前激活账号：日额度、投递记录归属都要按它区分（同一个软件可以存多个 Boss 号） */
    private final AccountScope accountScope;

    /** 日额度统计用的 JdbcTemplate（懒建，见 {@link #quotaJdbc()}） */
    private volatile org.springframework.jdbc.core.JdbcTemplate quotaJdbc;

    private static final String PLATFORM = "boss";

    /** 为旧数据库补充开关，不覆盖已有配置；新空库也会在首次启动时补齐。 */
    @jakarta.annotation.PostConstruct
    public void ensureRepeatChatColumn() {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            boolean tableExists = false;
            Set<String> names = new java.util.HashSet<>();
            try (ResultSet columns = statement.executeQuery("PRAGMA table_info('boss_config')")) {
                while (columns.next()) {
                    tableExists = true;
                    names.add(columns.getString("name"));
                }
            }
            if (tableExists && !names.contains("allow_repeat_chat")) {
                statement.executeUpdate("ALTER TABLE boss_config ADD COLUMN allow_repeat_chat INTEGER NOT NULL DEFAULT 0");
                log.info("已添加Boss重复沟通开关，默认关闭");
            }
            if (tableExists && !names.contains("repeat_chat_messages")) {
                statement.executeUpdate("ALTER TABLE boss_config ADD COLUMN repeat_chat_messages TEXT");
            }
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException("无法初始化Boss重复沟通配置", e);
        }
    }

    /**
     * boss_data 补 {@code account_key} 列：日投递额度改成「按账号」之后，
     * 统计今日投递量必须知道每一条是哪个号投的。
     *
     * <p><b>为什么老数据留空</b>：升级前的记录没有账号信息，也无从回溯（同一台机器上
     * 之前可能先后用过几个号）。空值统一按「默认账号」的额度算，对应
     * {@link AccountScope#isDefaultScope(String)} 为 true 的分支 ——
     * 老用户的默认账号不会因为加了这个列就突然变成「今天投了 0 个」。</p>
     */
    @jakarta.annotation.PostConstruct
    public void ensureBossDataAccountKeyColumn() {
        try (Connection connection = dataSource.getConnection()) {
            SqliteSchemaSupport.ensureColumns(connection, "boss_data", Map.of(
                    "account_key", "TEXT"
            ));
        } catch (Exception e) {
            // 表还没建（全新库由模板创建）也不该拦住启动
            log.warn("boss_data 补充 account_key 列失败（不影响启动）: {}", e.getMessage());
        }
    }

    /**
     * 黑名单表升级：老库只有 Boss 一家使用时没有 platform 列。
     * 补列时带 DEFAULT 'boss'，历史数据自动归属 Boss，无需回填。
     *
     * <p>同时要把唯一索引从 {@code (type, value)} 改成 {@code (platform, type, value)}。
     * 这一点很容易漏：老库里 {@code idx_blacklist_type_value} 是唯一索引，
     * 加上 platform 列之后它依然只约束「类型+值」两列——
     * 结果就是 Boss 拉黑过「销售」，猎聘想拉黑同一个词会被数据库直接拒掉，
     * 接口返回 500 且报错信息埋在 SQL 异常里，从页面上完全看不出原因。
     */
    @jakarta.annotation.PostConstruct
    public void ensureBlacklistPlatformColumn() {
        try (Connection connection = dataSource.getConnection()) {
            SqliteSchemaSupport.ensureColumns(connection, "boss_blacklist", Map.of(
                    "platform", "TEXT NOT NULL DEFAULT 'boss'"
            ));
        } catch (Exception e) {
            // 升级失败不能拦住启动：黑名单只是辅助功能，退化为只读旧数据
            log.warn("黑名单表补充 platform 列失败（不影响启动）: {}", e.getMessage());
        }

        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            // 先看旧索引是否还在；不在就说明已经迁移过，不必重复建
            boolean hasOldIndex = false;
            boolean hasNewIndex = false;
            try (ResultSet rs = statement.executeQuery(
                    "SELECT name FROM sqlite_master WHERE type='index' AND tbl_name='boss_blacklist'")) {
                while (rs.next()) {
                    String name = rs.getString("name");
                    if ("idx_blacklist_type_value".equals(name)) {
                        hasOldIndex = true;
                    }
                    if ("idx_blacklist_platform_type_value".equals(name)) {
                        hasNewIndex = true;
                    }
                }
            }
            if (hasOldIndex) {
                statement.executeUpdate("DROP INDEX IF EXISTS idx_blacklist_type_value");
                log.info("黑名单表升级：已移除不含 platform 的旧唯一索引");
            }
            if (!hasNewIndex) {
                statement.executeUpdate(
                        "CREATE UNIQUE INDEX IF NOT EXISTS idx_blacklist_platform_type_value "
                                + "ON boss_blacklist(platform, type, value)");
                log.info("黑名单表升级：已创建 (platform, type, value) 唯一索引");
            }
        } catch (Exception e) {
            log.warn("黑名单表索引升级失败（不影响启动）: {}", e.getMessage());
        }
    }

    // ==================== Option相关方法 ====================

    /**
     * 根据类型获取选项列表
     */
    public List<BossOptionEntity> getOptionsByType(String type) {
        // 确保数据库存在『不限』选项（code=0），并置顶显示
        // city 与 industry 都需要此默认项
        QueryWrapper<BossOptionEntity> checkWrapper = new QueryWrapper<>();
        checkWrapper.eq("type", type);
        checkWrapper.eq("code", com.offerpilot.worker.utils.Constant.UNLIMITED_CODE);
        Long count = bossOptionMapper.selectCount(checkWrapper);
        if (count == null || count == 0) {
            BossOptionEntity unlimited = new BossOptionEntity();
            unlimited.setType(type);
            unlimited.setName("不限");
            unlimited.setCode(com.offerpilot.worker.utils.Constant.UNLIMITED_CODE);
            // 置顶显示
            unlimited.setSortOrder(0);
            unlimited.setCreatedAt(java.time.LocalDateTime.now());
            unlimited.setUpdatedAt(java.time.LocalDateTime.now());
            bossOptionMapper.insert(unlimited);
        }

        // Boss 的“全国”是一个实际城市筛选项，不能复用“不限(0)”。
        // code=0 会被构建 URL 时忽略，随后 Boss 会按当前定位城市（常见为北京）搜索。
        if ("city".equals(type)) {
            QueryWrapper<BossOptionEntity> nationwideWrapper = new QueryWrapper<>();
            nationwideWrapper.eq("type", "city");
            nationwideWrapper.eq("code", NATIONWIDE_CITY_CODE);
            Long nationwideCount = bossOptionMapper.selectCount(nationwideWrapper);
            if (nationwideCount == null || nationwideCount == 0) {
                BossOptionEntity nationwide = new BossOptionEntity();
                nationwide.setType("city");
                nationwide.setName("全国");
                nationwide.setCode(NATIONWIDE_CITY_CODE);
                nationwide.setSortOrder(1);
                nationwide.setCreatedAt(LocalDateTime.now());
                nationwide.setUpdatedAt(LocalDateTime.now());
                bossOptionMapper.insert(nationwide);
            }
        }

        // 排序：city/industry 按 sort_order 优先，其次 id；其他类型维持原有 id 升序
        QueryWrapper<BossOptionEntity> wrapper = new QueryWrapper<>();
        wrapper.eq("type", type);
        if ("city".equals(type) || "industry".equals(type)) {
            // SQLite 下可用：ORDER BY sort_order IS NULL, sort_order ASC, id ASC
            wrapper.last("ORDER BY sort_order IS NULL, sort_order ASC, id ASC");
        } else {
            wrapper.orderByAsc("id");
        }
        return bossOptionMapper.selectList(wrapper);
    }

    /**
     * 获取所有选项
     */
    public List<BossOptionEntity> getAllOptions() {
        return bossOptionMapper.selectList(null);
    }

    /**
     * 根据类型和代码获取选项
     */
    public BossOptionEntity getOptionByTypeAndCode(String type, String code) {
        QueryWrapper<BossOptionEntity> wrapper = new QueryWrapper<>();
        wrapper.eq("type", type);
        wrapper.eq("code", code);
        return bossOptionMapper.selectOne(wrapper);
    }

    /**
     * 根据类型和名称获取代码
     * 如果找不到，返回默认值 "0"
     */
    public String getCodeByTypeAndName(String type, String name) {
        QueryWrapper<BossOptionEntity> wrapper = new QueryWrapper<>();
        wrapper.eq("type", type);
        wrapper.eq("name", name);
        BossOptionEntity entity = bossOptionMapper.selectOne(wrapper);
        return entity != null ? entity.getCode() : "0";
    }

    // ==================== City相关方法 ====================

    /**
     * 根据城市名称获取代码（从 boss_option 表中按 type=city 查询）
     * 如果找不到，返回默认值 "0"
     */
    public String getCityCodeByName(String name) {
        QueryWrapper<BossOptionEntity> wrapper = new QueryWrapper<>();
        wrapper.eq("type", "city");
        wrapper.eq("name", name);
        BossOptionEntity entity = bossOptionMapper.selectOne(wrapper);
        return entity != null ? entity.getCode() : "0";
    }

    // ==================== Industry相关方法 ====================

    /**
     * 获取所有行业
     */
    public List<BossIndustryEntity> getAllIndustries() {
        return bossIndustryMapper.selectList(null);
    }

    /**
     * 根据代码获取行业
     */
    public BossIndustryEntity getIndustryByCode(Integer code) {
        return bossIndustryMapper.selectById(code);
    }

    /**
     * 根据行业名称获取代码
     * 如果找不到，返回默认值 "0"
     */
    public String getIndustryCodeByName(String name) {
        QueryWrapper<BossIndustryEntity> wrapper = new QueryWrapper<>();
        wrapper.eq("name", name);
        BossIndustryEntity entity = bossIndustryMapper.selectOne(wrapper);
        return entity != null ? String.valueOf(entity.getCode()) : "0";
    }

    // ==================== BossConfig相关方法 ====================

    /**
     * 获取所有配置
     */
    public List<BossConfigEntity> getAllConfigs() {
        return bossConfigMapper.selectList(null);
    }

    /**
     * 根据ID获取配置
     */
    public BossConfigEntity getConfigById(Long id) {
        return bossConfigMapper.selectById(id);
    }

    /**
     * 获取第一条配置（通常只有一条）
     */
    public BossConfigEntity getFirstConfig() {
        QueryWrapper<BossConfigEntity> wrapper = new QueryWrapper<>();
        wrapper.last("LIMIT 1");
        return bossConfigMapper.selectOne(wrapper);
    }

    /**
     * 保存配置
     */
    public BossConfigEntity saveConfig(BossConfigEntity config) {
        config.setCreatedAt(LocalDateTime.now());
        config.setUpdatedAt(LocalDateTime.now());
        bossConfigMapper.insert(config);
        return config;
    }

    /**
     * 更新配置
     */
    public BossConfigEntity updateConfig(BossConfigEntity config) {
        config.setUpdatedAt(LocalDateTime.now());
        bossConfigMapper.updateById(config);
        return config;
    }

    /**
     * 保存或更新（优先更新第一条）配置，支持选择性更新（仅覆盖非空字段）。
     * - 若表中已有记录：合并非空字段并更新该记录
     * - 若表为空：插入新记录
     */
    public BossConfigEntity saveOrUpdateFirstSelective(BossConfigEntity partial) {
        BossConfigEntity existing = getFirstConfig();
        LocalDateTime now = LocalDateTime.now();

        if (existing == null) {
            // 表为空，插入新记录
            partial.setCreatedAt(now);
            partial.setUpdatedAt(now);
            bossConfigMapper.insert(partial);
            return partial;
        }

        // 选择性合并：仅当请求体字段非空时才覆盖
        if (partial.getSayHi() != null) existing.setSayHi(partial.getSayHi());
        if (partial.getDebugger() != null) existing.setDebugger(partial.getDebugger());
        if (partial.getFilterDeadHr() != null) existing.setFilterDeadHr(partial.getFilterDeadHr());
        if (partial.getSendImgResume() != null) existing.setSendImgResume(partial.getSendImgResume());
        if (partial.getAllowRepeatChat() != null) existing.setAllowRepeatChat(partial.getAllowRepeatChat());
        if (partial.getRepeatChatMessages() != null) existing.setRepeatChatMessages(partial.getRepeatChatMessages());
        if (partial.getWaitTime() != null) existing.setWaitTime(partial.getWaitTime());

        if (partial.getKeywords() != null) existing.setKeywords(partial.getKeywords());
        if (partial.getCityCode() != null) existing.setCityCode(partial.getCityCode());
        if (partial.getIndustry() != null) existing.setIndustry(partial.getIndustry());
        if (partial.getJobType() != null) existing.setJobType(partial.getJobType());
        if (partial.getExperience() != null) existing.setExperience(partial.getExperience());
        if (partial.getDegree() != null) existing.setDegree(partial.getDegree());
        if (partial.getSalary() != null) existing.setSalary(partial.getSalary());
        if (partial.getScale() != null) existing.setScale(partial.getScale());
        if (partial.getStage() != null) existing.setStage(partial.getStage());

        if (partial.getExpectedSalaryMin() != null) existing.setExpectedSalaryMin(partial.getExpectedSalaryMin());
        if (partial.getExpectedSalaryMax() != null) existing.setExpectedSalaryMax(partial.getExpectedSalaryMax());

        if (partial.getDeadStatus() != null) existing.setDeadStatus(partial.getDeadStatus());

        existing.setUpdatedAt(now);
        bossConfigMapper.updateById(existing);
        return existing;
    }

    /**
     * 删除配置
     */
    public boolean deleteConfig(Long id) {
        return bossConfigMapper.deleteById(id) > 0;
    }

    // ==================== 配置加载方法 ====================

    /**
     * 加载Boss配置
     * 从配置文件和数据库加载完整的Boss配置
     */
    public BossConfig loadBossConfig() {
        // 直接从数据库 boss_config 加载，并将括号列表解析为集合
        BossConfigEntity entity = getFirstConfig();
        BossConfig config = new BossConfig();

        if (entity == null) {
            log.warn("boss_config 表为空，使用默认空配置");
            return config;
        }

        // 文本与布尔/数值
        config.setSayHi(entity.getSayHi());
        config.setDebugger(entity.getDebugger() != null && entity.getDebugger() == 1);
        config.setFilterDeadHR(entity.getFilterDeadHr() != null && entity.getFilterDeadHr() == 1);
        config.setSendImgResume(entity.getSendImgResume() != null && entity.getSendImgResume() == 1);
        config.setAllowRepeatChat(Integer.valueOf(1).equals(entity.getAllowRepeatChat()));
        config.setRepeatChatMessages(entity.getRepeatChatMessages() != null
                ? entity.getRepeatChatMessages() : BossConfig.DEFAULT_REPEAT_CHAT_MESSAGES);
        config.setWaitTime(entity.getWaitTime() != null ? String.valueOf(entity.getWaitTime()) : null);

        // 关键词（允许逗号或括号列表），直接解析为列表
        config.setKeywords(parseListString(entity.getKeywords()));

        // 将中文名转换为代码，供 Worker 使用
        // 城市：单值或列表，统一转换为代码列表；为空或含「不限」时只跑一轮全国，
        // 否则 Worker 会拿 "0" 和真实城市各跑一遍（或一轮都不跑）
        List<String> cityCodes = toCodes("city", parseListString(entity.getCityCode()));
        if (cityCodes.isEmpty() || cityCodes.contains(com.offerpilot.worker.utils.Constant.UNLIMITED_CODE)) {
            cityCodes = java.util.List.of(com.offerpilot.worker.utils.Constant.UNLIMITED_CODE);
        }

        // 区县级城市（目前只有容城县）→ 搜索用父级城市码，另加地域过滤。
        // Boss 的城市筛选只到地级市：接口实测 city=130629（容城县行政区划码）返回 total=0，
        // 与乱填码表现一致；area/district/businessDistrict 参数也全部无效。
        // 所以只能"按保定搜 + 按地域字段过滤"。这里把区县从城市码列表里剥出来，
        // 换成父城市码，并把区县名交给 Worker 做投递前的地域白名单判断。
        List<String> areaFilter = new java.util.ArrayList<>();
        if (!cityCodes.contains(com.offerpilot.worker.utils.Constant.UNLIMITED_CODE)) {
            // 逐个 token 重建城市码列表，而不是"整表换成父城市码"。
            // 旧写法 cityCodes = mapped 有个致命问题：用户同时选「北京 + 容城县」时，
            // mapped 里只有保定的码，北京会被整条丢掉 —— 多选城市直接废了。
            // 正确做法是按原顺序逐个判定：是区县就换成它的父城市码并记进过滤白名单，
            // 不是区县就原样保留（"不限"已在上面单独处理）。
            List<String> tokens = parseListString(entity.getCityCode());
            List<String> resolved = new java.util.ArrayList<>();
            for (int i = 0; i < tokens.size() && i < cityCodes.size(); i++) {
                String token = tokens.get(i) == null ? "" : tokens.get(i).trim();
                String mapped = cityCodes.get(i);
                // 前端存的是城市码（"130629"），也可能直接存中文名，两种都要认，
                // 否则从界面上选完区县、过滤就静默失效了
                String district = DISTRICT_CODE_TO_NAME.getOrDefault(token, token);
                String parent = DISTRICT_TO_PARENT_CITY.get(district);
                if (parent != null) {
                    // 区县：搜索用父城市码，区县名进地域白名单
                    if (!resolved.contains(parent)) {
                        resolved.add(parent);
                    }
                    areaFilter.add(district);
                } else if (mapped != null && !resolved.contains(mapped)) {
                    resolved.add(mapped);
                }
            }
            if (!resolved.isEmpty()) {
                cityCodes = resolved;
            }
        }
        config.setCityCode(cityCodes);
        if (!areaFilter.isEmpty()) {
            // scope 必须写：地域白名单只对"区县所在的父城市"生效。
            // 不写的话用户「北京+容城县」多选时，北京的结果也会被"只允许容城县"判掉。
            java.util.List<String> scope = new java.util.ArrayList<>();
            for (String district : areaFilter) {
                String parent = DISTRICT_TO_PARENT_CITY.get(district);
                if (parent != null && !scope.contains(parent)) {
                    scope.add(parent);
                }
            }
            config.setAreaFilterScope(scope);
            config.setAreaFilter(new java.util.ArrayList<>(new java.util.LinkedHashSet<>(areaFilter)));
            log.info("Boss城市含区县，搜索改用父城市码 {}，并启用地域过滤 {}（仅限城市 {}）",
                    cityCodes, config.getAreaFilter(), config.getAreaFilterScope());
        }
        // 行业/经验/学历/规模/阶段：名称或代码 -> 统一为代码列表
        config.setIndustry(toCodes("industry", parseListString(entity.getIndustry())));
        config.setExperience(toCodes("experience", parseListString(entity.getExperience())));
        config.setDegree(toCodes("degree", parseListString(entity.getDegree())));
        config.setScale(toCodes("scale", parseListString(entity.getScale())));
        config.setStage(toCodes("stage", parseListString(entity.getStage())));

        // 职位类型：统一转换为代码，若为列表取第一个；为空时使用不限代码
        List<String> jobTypeCodes = toCodes("jobType", parseListString(entity.getJobType()));
        String jobTypeCode = null;
        if (!jobTypeCodes.isEmpty()) {
            jobTypeCode = jobTypeCodes.get(0);
        } else if (entity.getJobType() != null && !entity.getJobType().trim().isEmpty()) {
            BossOptionEntity byCode = getOptionByTypeAndCode("jobType", entity.getJobType());
            jobTypeCode = byCode != null && byCode.getCode() != null
                    ? byCode.getCode()
                    : getCodeByTypeAndName("jobType", entity.getJobType());
        }
        if (jobTypeCode == null || jobTypeCode.trim().isEmpty()) {
            jobTypeCode = com.offerpilot.worker.utils.Constant.UNLIMITED_CODE;
        }
        config.setJobType(jobTypeCode);
        // 薪资：名称或代码 -> 统一为代码列表（用于URL逗号拼接）
        config.setSalary(toCodes("salary", parseListString(entity.getSalary())));

        // 期望薪资（min,max）
        if (entity.getExpectedSalaryMin() != null || entity.getExpectedSalaryMax() != null) {
            config.setExpectedSalary(java.util.Arrays.asList(
                    entity.getExpectedSalaryMin() != null ? entity.getExpectedSalaryMin() : 0,
                    entity.getExpectedSalaryMax() != null ? entity.getExpectedSalaryMax() : 0
            ));
        }

        // HR不在线状态（括号列表字符串）
        config.setDeadStatus(parseListString(entity.getDeadStatus()));

        log.info("已从 boss_config 加载Boss配置，并完成括号列表解析");
        return config;
    }

    /**
     * 解析括号列表或逗号分隔的字符串为列表，例如 "[a,b,c]" 或 "a,b,c"。
     * 空值返回空列表。
     */
    public List<String> parseListString(String raw) {
        if (raw == null || raw.trim().isEmpty()) return java.util.Collections.emptyList();
        String s = raw.trim();
        if (s.startsWith("[") && s.endsWith("]")) {
            s = s.substring(1, s.length() - 1);
        }
        if (s.trim().isEmpty()) return java.util.Collections.emptyList();
        return java.util.Arrays.stream(s.split(","))
                .map(String::trim)
                // 去除项内可能存在的双引号，兼容 JSON 数组序列化存储
                .map(str -> str.replaceAll("^\"|\"$", ""))
                .filter(str -> !str.isEmpty())
                .collect(Collectors.toList());
    }

    /**
     * 将列表转换为括号列表字符串，例如 [a,b,c]
     */
    public String toBracketListString(List<String> list) {
        if (list == null || list.isEmpty()) return "";
        return "[" + String.join(",", list) + "]";
    }

    /**
     * 规范化：将传入的代码列表转换为名称列表（若传入已是名称则原样返回）。
     */
    public List<String> toNames(String type, List<String> items) {
        if (items == null || items.isEmpty()) return java.util.Collections.emptyList();
        return items.stream().map(it -> {
            // 若是有效code，直接按code查找并取name
            BossOptionEntity byCode = getOptionByTypeAndCode(type, it);
            if (byCode != null && byCode.getName() != null) {
                return byCode.getName();
            }
            // 否则当作name使用（无需转换）
            return it;
        }).collect(Collectors.toList());
    }

    /**
     * 规范化：将传入的名称列表转换为代码列表（若传入已是代码则原样保留）。
     */
    public List<String> toCodes(String type, List<String> items) {
        if (items == null || items.isEmpty()) return java.util.Collections.emptyList();
        return items.stream().map(it -> {
            // 若是有效code，保留
            BossOptionEntity byCode = getOptionByTypeAndCode(type, it);
            if (byCode != null && byCode.getCode() != null) {
                return byCode.getCode();
            }
            // 否则按name查code
            String code = getCodeByTypeAndName(type, it);
            return code != null ? code : "0";
        }).collect(Collectors.toList());
    }

    /**
     * 统一化城市：将 city 值（可能是 code 或 name 或括号列表）转换为『城市中文名』。
     */
    public String normalizeCityToName(String raw) {
        List<String> list = parseListString(raw);
        String first = list.isEmpty() ? (raw == null ? "" : raw.trim()) : list.get(0);
        if (first.isEmpty()) return "";
        BossOptionEntity byCode = getOptionByTypeAndCode("city", first);
        if (byCode != null && byCode.getName() != null) return byCode.getName();
        // 已是中文名
        return first;
    }

    // ==================== Blacklist相关方法 ====================

    /** Boss 平台标识：大部分旧调用点不带平台，一律落到这里 */
    public static final String PLATFORM_BOSS = "boss";

    /**
     * 按平台 + 类型获取黑名单。
     *
     * @param platform 平台（boss/liepin/zhilian）
     * @param type     类型 (company/recruiter/job)
     * @return 黑名单值集合
     */
    public Set<String> getBlacklistByType(String platform, String type) {
        LambdaQueryWrapper<BlacklistEntity> wrapper = new LambdaQueryWrapper<>();
        // 2026-12-09：范围是「全局池 + 本平台」。只查 'all' 会把 12-09 之前
        // 按平台存量的数据全部漏掉（库里 all 一行都没有），黑名单等于失效。
        wrapper.in(BlacklistEntity::getPlatform,
                        com.offerpilot.application.service.BlacklistService.scopeOf(platform))
                .eq(BlacklistEntity::getType, type);
        List<BlacklistEntity> list = blacklistMapper.selectList(wrapper);
        return list.stream()
                .map(BlacklistEntity::getValue)
                .collect(Collectors.toSet());
    }

    /**
     * 根据类型获取黑名单列表（Boss 平台，兼容旧调用）
     *
     * @param type 类型 (company/recruiter/job)
     * @return 黑名单值集合
     */
    public Set<String> getBlacklistByType(String type) {
        return getBlacklistByType(PLATFORM_BOSS, type);
    }

    /**
     * 获取所有公司黑名单
     */
    public Set<String> getBlackCompanies() {
        return getBlacklistByType("company");
    }

    /**
     * 获取所有招聘者黑名单
     */
    public Set<String> getBlackRecruiters() {
        return getBlacklistByType("recruiter");
    }

    /**
     * 获取所有职位黑名单
     */
    public Set<String> getBlackJobs() {
        return getBlacklistByType("job");
    }

    /**
     * 添加黑名单（指定平台）。
     *
     * @param platform 平台
     * @param type     类型
     * @param value    值
     * @return 是否成功（已存在视为失败，避免重复插入）
     */
    public boolean addBlacklist(String platform, String type, String value) {
        if (value == null || value.isBlank()) {
            return false;
        }
        String trimmed = value.trim();
        // 检查是否已存在（全局池 + 本平台，同类型同值）
        LambdaQueryWrapper<BlacklistEntity> wrapper = new LambdaQueryWrapper<>();
        wrapper.in(BlacklistEntity::getPlatform,
                        com.offerpilot.application.service.BlacklistService.scopeOf(platform))
                .eq(BlacklistEntity::getType, type)
                .eq(BlacklistEntity::getValue, trimmed);
        if (blacklistMapper.selectCount(wrapper) > 0) {
            return false; // 已存在
        }

        BlacklistEntity entity = new BlacklistEntity();
        // 2026-12-09 修：必须写全局池。此处若写传入平台（'boss'），
        // 而上面查重和读取都走 'all'，结果是"写进去查不到、下次再写一遍"——
        // Boss 的自动拉黑（runChat/getBlackCompanies 收尾时）会彻底失效并让表数据膨胀。
        entity.setPlatform(com.offerpilot.application.service.BlacklistService.GLOBAL_PLATFORM);
        entity.setType(type);
        entity.setValue(trimmed);
        entity.setCreatedAt(LocalDateTime.now());
        entity.setUpdatedAt(LocalDateTime.now());
        return blacklistMapper.insert(entity) > 0;
    }

    /**
     * 添加黑名单（Boss 平台，兼容旧调用）
     *
     * @param type  类型
     * @param value 值
     * @return 是否成功
     */
    public boolean addBlacklist(String type, String value) {
        return addBlacklist(PLATFORM_BOSS, type, value);
    }

    /**
     * 批量添加黑名单
     *
     * @param type   类型
     * @param values 值集合
     */
    public void addBlacklistBatch(String type, Set<String> values) {
        values.forEach(value -> addBlacklist(type, value));
    }

    /**
     * 删除黑名单（指定平台）
     *
     * @param platform 平台
     * @param type     类型
     * @param value    值
     * @return 是否成功
     */
    public boolean removeBlacklist(String platform, String type, String value) {
        LambdaQueryWrapper<BlacklistEntity> wrapper = new LambdaQueryWrapper<>();
        wrapper.in(BlacklistEntity::getPlatform,
                        com.offerpilot.application.service.BlacklistService.scopeOf(platform))
                .eq(BlacklistEntity::getType, type)
                .eq(BlacklistEntity::getValue, value);
        return blacklistMapper.delete(wrapper) > 0;
    }

    /**
     * 删除黑名单（Boss 平台，兼容旧调用）
     *
     * @param type  类型
     * @param value 值
     * @return 是否成功
     */
    public boolean removeBlacklist(String type, String value) {
        return removeBlacklist(PLATFORM_BOSS, type, value);
    }

    /**
     * 按平台获取黑名单（供前端列表展示，保留 id 以便单条删除）
     *
     * @param platform 平台
     * @return 该平台全部黑名单
     */
    public List<BlacklistEntity> getAllBlacklist(String platform) {
        LambdaQueryWrapper<BlacklistEntity> wrapper = new LambdaQueryWrapper<>();
        wrapper.in(BlacklistEntity::getPlatform,
                        com.offerpilot.application.service.BlacklistService.scopeOf(platform))
                .orderByAsc(BlacklistEntity::getId);
        return blacklistMapper.selectList(wrapper);
    }

    /**
     * 获取所有黑名单（Boss 平台，兼容旧调用）
     *
     * <p>原实现是 {@code selectList(null)}，即无过滤查全表。表加 platform 列之后，
     * 这样会把猎聘/智联的黑名单也一并返回给 Boss 页，前端看到的条数就多出来了。
     * 这里收窄到 Boss 自己的数据。
     *
     * @return Boss 平台全部黑名单
     */
    public List<BlacklistEntity> getAllBlacklist() {
        return getAllBlacklist(PLATFORM_BOSS);
    }

    // ==================== boss_data（岗位数据）相关方法 ====================

    /**
     * 2026-12-06：给 boss_data 建索引。
     *
     * <p>此前这张表<b>一个索引都没有</b>，而两个高频操作都按列查：
     * 去重判断（{@code shouldSkipAsAlreadyChat} 按 encrypt_id）、
     * 记账（{@code updateDeliveryStatus} 按 encrypt_id / encrypt_user_id）、
     * 日额度统计（{@code countDeliveredToday} 按 delivery_status + updated_at）。
     * 表长到几千行后，每个岗位都全表扫一次，会实打实拖慢投递节奏。</p>
     *
     * <p>用 {@code IF NOT EXISTS}，重复启动无副作用；失败只 warn，不影响投递。</p>
     */
    public void ensureBossDataIndexes() {
        try (java.sql.Connection conn = dataSource.getConnection();
             java.sql.Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE INDEX IF NOT EXISTS idx_boss_data_encrypt_id "
                    + "ON boss_data(encrypt_id)");
            stmt.execute("CREATE INDEX IF NOT EXISTS idx_boss_data_user_id "
                    + "ON boss_data(encrypt_user_id)");
            stmt.execute("CREATE INDEX IF NOT EXISTS idx_boss_data_status_updated "
                    + "ON boss_data(delivery_status, updated_at)");
            log.info("boss_data 索引已就绪（encrypt_id / encrypt_user_id / status+updated_at）");
        } catch (Exception e) {
            log.warn("创建 boss_data 索引失败（忽略，不影响投递）：{}", e.getMessage());
        }
    }

    /**
     * 确保 boss_data 表的列顺序以 encrypt_id、encrypt_user_id 开头。
     * 若不满足，则进行一次在线迁移：创建新表、复制数据、替换旧表。
     */
    public void ensureBossDataColumnOrder() {
        java.sql.Connection conn = null;
        try {
            conn = dataSource.getConnection();
            try (java.sql.Statement stmt = conn.createStatement()) {
                java.util.List<String> cols = new java.util.ArrayList<>();
                try (java.sql.ResultSet rs = stmt.executeQuery("PRAGMA table_info('boss_data')")) {
                    while (rs.next()) {
                        cols.add(rs.getString("name"));
                    }
                }
                if (cols.isEmpty()) return; // 表不存在或无列
                boolean needMigrate = true;
                if (cols.size() >= 3) {
                    String c0 = cols.get(0) == null ? "" : cols.get(0).toLowerCase();
                    String c1 = cols.get(1) == null ? "" : cols.get(1).toLowerCase();
                    String c2 = cols.get(2) == null ? "" : cols.get(2).toLowerCase();
                    // 允许第一列是 id 或 encrypt_id，但要求前两列满足 encrypt_id、encrypt_user_id 顺序
                    if ("id".equals(c0) && "encrypt_id".equals(c1) && "encrypt_user_id".equals(c2)) {
                        needMigrate = false;
                    } else if ("encrypt_id".equals(c0) && "encrypt_user_id".equals(c1)) {
                        needMigrate = false;
                    }
                }
                if (!needMigrate) return;

                stmt.execute("BEGIN TRANSACTION");
                // 新表：将 encrypt_id、encrypt_user_id 移到最前（紧随 id）
                String createSql = "CREATE TABLE boss_data_new (" +
                        "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                        "encrypt_id TEXT, " +
                        "encrypt_user_id TEXT, " +
                        "company_name TEXT, " +
                        "job_name TEXT, " +
                        "salary TEXT, " +
                        "location TEXT, " +
                        "experience TEXT, " +
                        "degree TEXT, " +
                        "hr_name TEXT, " +
                        "hr_position TEXT, " +
                        "hr_active_status TEXT, " +
                        "delivery_status TEXT, " +
                        "job_description TEXT, " +
                        "job_url TEXT, " +
                        "recruitment_status TEXT, " +
                        "company_address TEXT, " +
                        "industry TEXT, " +
                        "introduce TEXT, " +
                        "financing_stage TEXT, " +
                        "company_scale TEXT, " +
                        "created_at TEXT, " +
                        "updated_at TEXT, " +
                        "account_key TEXT" +
                        ")";
                stmt.execute(createSql);

                // 老库可能还没有 account_key 列（升级前重建过一次表的极端情况）：
                // 有就原样带过来，没有就补 NULL（NULL = 默认账号投的），
                // 否则重建会把启动时刚补上的列连同账号归属一起丢掉。
                boolean hasAccountKey = cols.stream()
                        .anyMatch(c -> c != null && "account_key".equalsIgnoreCase(c));
                String accountKeyCopy = hasAccountKey ? ", account_key" : ", NULL";
                String copySql = "INSERT INTO boss_data_new (" +
                        "id, encrypt_id, encrypt_user_id, company_name, job_name, salary, location, experience, degree, " +
                        "hr_name, hr_position, hr_active_status, delivery_status, job_description, job_url, recruitment_status, " +
                        "company_address, industry, introduce, financing_stage, company_scale, created_at, updated_at, " +
                        "account_key" +
                        ") SELECT " +
                        "id, encrypt_id, encrypt_user_id, company_name, job_name, salary, location, experience, degree, " +
                        "hr_name, hr_position, hr_active_status, delivery_status, job_description, job_url, recruitment_status, " +
                        "company_address, industry, introduce, financing_stage, company_scale, created_at, updated_at" +
                        accountKeyCopy +
                        " FROM boss_data";
                stmt.execute(copySql);

                stmt.execute("DROP TABLE boss_data");
                stmt.execute("ALTER TABLE boss_data_new RENAME TO boss_data");
                stmt.execute("COMMIT");
                log.info("已调整 boss_data 表列顺序：将 encrypt_id、encrypt_user_id 前置");
            }
        } catch (Exception e) {
            log.warn("调整 boss_data 列顺序失败：{}", e.getMessage());
            try { if (conn != null) conn.createStatement().execute("ROLLBACK"); } catch (Exception ignore) {}
        } finally {
            try { if (conn != null) conn.close(); } catch (Exception ignore) {}
        }
    }

    /**
     * 判断岗位是否已存在（相同 encrypt_id AND encrypt_user_id）
     */
    public boolean existsBossJob(String encryptId, String encryptUserId) {
        if (encryptId == null || encryptUserId == null) return false;
        QueryWrapper<BossJobDataEntity> wrapper = new QueryWrapper<>();
        wrapper.eq("encrypt_id", encryptId)
                .eq("encrypt_user_id", encryptUserId)
                .last("LIMIT 1");
        Long count = bossJobDataMapper.selectCount(wrapper);
        return count != null && count > 0;
    }

    /**
     * 仅根据 encrypt_id 判断是否存在（当 encrypt_user_id 缺失时的降级策略）
     */
    public boolean existsBossJobByEncryptId(String encryptId) {
        if (encryptId == null) return false;
        QueryWrapper<BossJobDataEntity> wrapper = new QueryWrapper<>();
        wrapper.eq("encrypt_id", encryptId)
                .last("LIMIT 1");
        Long count = bossJobDataMapper.selectCount(wrapper);
        return count != null && count > 0;
    }

    /**
     * 插入新岗位数据（默认 delivery_status 为 未投递，或外部传入值）
     */
    public void insertBossJob(BossJobDataEntity entity) {
        if (entity == null) return;
        LocalDateTime now = LocalDateTime.now();
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        bossJobDataMapper.insert(entity);
    }

    /**
     * 更新投递状态（WHERE encrypt_id = ? AND encrypt_user_id = ?）
     */
    /**
     * 更新岗位的投递状态。
     *
     * @return 实际影响的行数。<b>0 表示库里没有这条岗位记录</b>（详情接口还没回写），
     *         此时投递成功也不会进统计和日额度，调用方必须把 0 当成异常打出来 ——
     *         以前这个返回值被丢掉，出现过「招呼发出去了但库里查不到」的静默漏算。
     */
    public int updateDeliveryStatus(String encryptId, String encryptUserId, String status) {
        if (encryptId == null || status == null) return 0;
        BossJobDataEntity update = new BossJobDataEntity();
        update.setDeliveryStatus(status);
        update.setUpdatedAt(LocalDateTime.now());
        // 投递成功要记下"是哪个号投的"：日额度按账号算，没有这一列就分不清
        // 今天这 150 个额度是谁用掉的（换号后也就没法重新起算）。
        if (isSuccessStatus(status)) {
            update.setAccountKey(currentAccountKey());
        }

        int affected = doUpdateDeliveryStatus(encryptId, encryptUserId, status, update);
        // 带 encrypt_user_id 没命中时退化为只按 encrypt_id 再试一次。
        // 入库侧存在 encrypt_user_id 为空的行（详情接口没回写 bossInfo 时），
        // 此时"encrypt_id + encrypt_user_id"永远匹配不上，投递成功也会被当成
        // 「库里没有这条岗位」而漏统计；只按 encrypt_id 更新能把这类行救回来。
        if (affected == 0 && encryptUserId != null) {
            log.debug("投递状态更新按 encrypt_id+user_id 未命中，退化为按 encrypt_id 重试 | encryptId：{}", encryptId);
            affected = doUpdateDeliveryStatus(encryptId, null, status, update);
        }
        return affected;
    }

    /**
     * 真正执行更新。
     *
     * <p><b>失败状态不得覆盖已有成果（2026-12-04）：</b>
     * 「投递失败」是无条件写库的，如果同一个岗位此前已经投递成功（例如重复沟通、
     * 或 Boss 页面缓存导致同一岗位被处理两次），第二次发送失败会把
     * {@code delivery_status} 从「已投递」改成「投递失败」——
     * 历史投递记录凭空消失，累计和按日期统计都会少算。
     * 所以失败类状态只在当前行还不是「已投递 / 重复沟通」时才写。</p>
     */
    private int doUpdateDeliveryStatus(String encryptId, String encryptUserId, String status,
                                       BossJobDataEntity update) {
        com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<BossJobDataEntity> uw =
                new com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<>();
        uw.eq("encrypt_id", encryptId);
        if (encryptUserId != null) {
            uw.eq("encrypt_user_id", encryptUserId);
        }
        boolean success = isSuccessStatus(status);
        if (!success) {
            uw.and(w -> w.isNull("delivery_status")
                    .or().notIn("delivery_status", "已投递", "重复沟通"));
        }
        return bossJobDataMapper.update(update, uw);
    }

    /** 「已投递 / 重复沟通」= 招呼真的发出去了，只有这两种进统计 */
    private static boolean isSuccessStatus(String status) {
        return "已投递".equals(status) || "重复沟通".equals(status);
    }

    /**
     * 投递已经发出去、但库里查不到这条岗位时的兜底补录。
     *
     * <p><b>为什么需要（2026-12-04）：</b>入库依赖"点击卡片 → 详情接口返回"，
     * 接口超时/被缓存命中不返回时 {@code jobEncryptId} 为 null，这条岗位从未入库；
     * 而投递走的是详情页 URL，照样能把招呼发出去。结果是 Boss 侧会话 +1、
     * 库里 +0 —— 日额度、今日统计、累计统计全部少算，且只在日志里留一句 warn，
     * 事后完全查不出是哪一条。这里直接补一条最小记录，保证统计口径不缺行。</p>
     *
     * <p>只补岗位键 + 状态：其余字段（JD、HR、公司规模等）下一轮扫描会被详情接口补全。
     * 若按 encrypt_id 已存在则不动，避免把已有行的状态改坏。</p>
     */
    public void insertDeliveredJobIfAbsent(String encryptId, String encryptUserId, String status,
                                           String companyName, String jobName, String salary) {
        if (encryptId == null || encryptId.isBlank() || status == null) return;
        try {
            if (existsBossJobByEncryptId(encryptId)) {
                // 有行但刚才没更新到（理论上不该出现，fallback 已覆盖），保持原样并留痕
                log.warn("投递成功但状态未写进库（按 encrypt_id 已存在记录）| encryptId：{} | 公司：{}",
                        encryptId, companyName);
                return;
            }
            BossJobDataEntity entity = new BossJobDataEntity();
            entity.setEncryptId(encryptId);
            entity.setEncryptUserId(encryptUserId);
            entity.setCompanyName(companyName);
            entity.setJobName(jobName);
            entity.setSalary(salary);
            entity.setDeliveryStatus(status);
            entity.setAccountKey(currentAccountKey());
            entity.setJobUrl("https://www.zhipin.com/job_detail/" + encryptId + ".html");
            insertBossJob(entity);
            log.warn("投递成功但库内无记录，已兜底补录并计入统计 | encryptId：{} | 公司：{} | 岗位：{} | 状态：{}",
                    encryptId, companyName, jobName, status);
        } catch (Exception e) {
            log.warn("兜底补录投递记录失败：{}", e.getMessage());
        }
    }

    /**
     * 统计今天（本地时间 00:00 起）<b>当前账号</b>已投递的岗位数。
     *
     * <p><b>为什么要查库而不是用内存计数：</b>日配额必须扛得住进程重启。
     * 内存变量一重启就归零，用户关掉程序重开就等于把配额重置了 ——
     * 11-28 一天里进程重启了 15 次，靠内存计数等于没有上限。
     * 库里 {@code boss_data.delivery_status = '已投递'} 是每次投递成功都会写的，
     * 按 {@code updated_at} 落今天来统计，就是真实的当日投递量。</p>
     *
     * <p><b>为什么必须按账号隔离（2026-12-08 修正）：</b>上限是<b>站点给单个账号</b>的
     * 日配额，不是给这台机器的。原来只按平台统计，等于把 A 号投的算进 B 号的额度：
     * 换号之后新号一启动就发现"已经投了 100 个"，直接被硬停 —— 明明这个号一次都没投。
     * 现在按 {@code account_key} 过滤，换号即重新起算。</p>
     *
     * <p><b>存量行的归属：</b>{@code account_key} 是后加的列，升级前的记录为空。
     * 默认账号（老 profile）统计时把空值一起算上，新账号只认自己的 {@code boss#id}。
     * 至于"升级前就已经用多个号投过"的那一天，历史数据没有账号信息、无从回溯，
     * 那段只能按默认账号算 —— 升级当天的首次换号可能少算或多算一次，次日起即准确。</p>
     */
    public long countDeliveredToday() {
        try {
            // 用区间而不是 substr(updated_at,1,10)=日期：这样能吃上
            // idx_boss_data_status_updated(delivery_status, updated_at) 的索引
            // （见 ensureBossDataIndexes），否则每天投几百个、每投一个查一次，
            // 都会退化成"把历史上所有已投递行扫一遍"。
            // 库里 updated_at 是 ISO 文本（2026-12-08T13:36:38.…），按字典序比较即时间序。
            String startOfDay = java.time.LocalDate.now().atStartOfDay().toString();
            String key = currentAccountKey();
            StringBuilder sql = new StringBuilder(
                    "SELECT COUNT(*) FROM boss_data WHERE delivery_status = '已投递'"
                            + " AND updated_at >= ?");
            java.util.List<Object> args = new ArrayList<>();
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
            log.warn("统计今日投递数失败（按 0 处理，不阻断投递）：{}", e.getMessage());
            return 0L;
        }
    }

    /**
     * 日额度统计专用 JdbcTemplate（懒建，避免把一个只在日额度里用到的对象塞进构造器）。
     *
     * <p><b>为什么用 SQL 而不是 {@code QueryWrapper}：</b>「默认账号要把空的
     * {@code account_key} 一起算上」是一条 {@code (x IS NULL OR x = ?)} 的括号条件，
     * 用包装器拼可读性差、也不好在单测里跑真实 SQLite 验证（{@code BaseMapper}
     * 在纯 JUnit 里没有 MyBatis-Plus 的注入环境）。这里写成 SQL，口径一眼可见、可测。</p>
     */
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

    /**
     * 取出所有「已经沟通过」的岗位 encryptId，用于投递前快速跳过。
     *
     * <p><b>为什么需要它（2026-12-01）：</b>Boss 判断"这个岗位沟通过没有"的唯一方式是
     * 新开一个标签页、导航到详情页、读按钮文本（「继续沟通」/「已沟通」）。
     * 单个岗位要 3-8 秒，而 11-30 的日志里详情页处理了 1152 次、唯一岗位只有 383 个
     * —— 也就是说大部分时间花在反复确认同一批老岗位上。
     *
     * <p>库里 {@code delivery_status} 为「已投递」或「重复沟通」的记录就是沟通过的，
     * 直接按 encryptId 跳过，可以完全省掉开标签页 + 导航 + 读 DOM 这三步。
     *
     * <p>注意<b>不包含</b>「已过滤」：那个状态是入库时按黑名单/活跃度打的初始标记，
     * 并不代表"判定过且不该投"，拿它跳过会漏投真正该投的岗位。
     *
     * @return 已沟通岗位的 encryptId 集合；查询失败返回空集合（退化为不去重，不影响正确性）
     */
    public java.util.Set<String> listChattedEncryptIds() {
        java.util.Set<String> ids = new java.util.HashSet<>();
        try {
            // 只查 encrypt_id 单列：三千多行也只传一个字段
            QueryWrapper<BossJobDataEntity> wrapper = new QueryWrapper<>();
            wrapper.select("encrypt_id")
                    .in("delivery_status", "已投递", "重复沟通");
            List<BossJobDataEntity> rows = bossJobDataMapper.selectList(wrapper);
            if (rows == null) {
                return ids;
            }
            for (BossJobDataEntity e : rows) {
                String id = e.getEncryptId();
                if (id != null && !id.isBlank()) {
                    ids.add(id);
                }
            }
        } catch (Exception e) {
            log.warn("读取已沟通岗位 encryptId 失败（本次不做去重）：{}", e.getMessage());
        }
        return ids;
    }
}
