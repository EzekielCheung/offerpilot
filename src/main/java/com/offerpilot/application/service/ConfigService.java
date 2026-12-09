package com.offerpilot.application.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.offerpilot.application.entity.ConfigEntity;
import com.offerpilot.application.mapper.ConfigMapper;
import com.offerpilot.application.entity.LiepinConfigEntity;
import com.offerpilot.application.service.LiepinService;
import com.offerpilot.application.service.BossService;
import com.offerpilot.application.service.ZhilianService;
import com.offerpilot.worker.boss.BossConfig;
import com.offerpilot.worker.liepin.LiepinConfig;
import com.offerpilot.worker.zhilian.ZhilianConfig;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 配置服务类
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ConfigService {
    private final ConfigMapper configMapper;
    private final LiepinService liepinService;
    private final BossService bossService;
    private final ZhilianService zhilianService;
    /** 统一黑名单（platform='all' 三平台通用 + 本平台历史数据） */
    private final BlacklistService blacklistService;

    /**
     * 获取所有配置（以Map形式返回）
     * @return 配置Map，key为config_key，value为config_value
     */
    public Map<String, String> getAllConfigsAsMap() {
        List<ConfigEntity> configs = configMapper.selectList(null);
        Map<String, String> configMap = new HashMap<>();

        for (ConfigEntity config : configs) {
            configMap.put(config.getConfigKey(), config.getConfigValue());
        }

        return configMap;
    }

    /**
     * 获取所有配置
     * @return 配置列表
     */
    public List<ConfigEntity> getAllConfigs() {
        return configMapper.selectList(null);
    }

    /**
     * 根据配置键获取配置
     * @param configKey 配置键
     * @return 配置实体
     */
    public ConfigEntity getConfigByKey(String configKey) {
        LambdaQueryWrapper<ConfigEntity> queryWrapper = new LambdaQueryWrapper<>();
        queryWrapper.eq(ConfigEntity::getConfigKey, configKey);
        return configMapper.selectOne(queryWrapper);
    }

    /**
     * 根据分类获取配置列表
     * @param category 分类
     * @return 配置列表
     */
    public List<ConfigEntity> getConfigsByCategory(String category) {
        LambdaQueryWrapper<ConfigEntity> queryWrapper = new LambdaQueryWrapper<>();
        queryWrapper.eq(ConfigEntity::getCategory, category);
        return configMapper.selectList(queryWrapper);
    }

    /**
     * 根据配置键获取配置值（可能为null）
     * @param configKey 配置键
     * @return 配置值或null
     */
    public String getConfigValue(String configKey) {
        ConfigEntity entity = getConfigByKey(configKey);
        return entity != null ? entity.getConfigValue() : null;
    }

    /**
     * 根据配置键获取必填配置值（缺失或空则抛异常）
     * @param configKey 配置键
     * @return 配置值（非空）
     * @throws IllegalStateException 当配置缺失或空白时抛出
     */
    public String requireConfigValue(String configKey) {
        String value = getConfigValue(configKey);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("缺少必要配置: " + configKey);
        }
        return value;
    }

    /**
     * 批量更新配置，键不存在时自动新增
     * @param configMap 配置Map，key为config_key，value为config_value
     * @return 成功写入的配置数量
     */
    @Transactional
    public int batchUpdateConfigs(Map<String, String> configMap) {
        int updateCount = 0;

        for (Map.Entry<String, String> entry : configMap.entrySet()) {
            if (upsertConfig(entry.getKey(), entry.getValue())) {
                updateCount++;
            }
        }

        return updateCount;
    }

    /**
     * 更新单个配置，键不存在时自动新增
     * @param configKey 配置键
     * @param configValue 配置值
     * @return 是否写入成功
     */
    @Transactional
    public boolean updateConfig(String configKey, String configValue) {
        return upsertConfig(configKey, configValue);
    }

    /**
     * 写入一个配置项：存在则更新，不存在则新增。
     * <p>
     * 这里必须是 upsert 而不是单纯的 update。config 表里的键原先依赖数据库文件预先带好，一旦某个键不存在，
     * 旧实现只打一行 warn 就返回 false，接口在前端看来是保存成功了，实际一个字都没
     * 落库，而读取侧 requireConfigValue 会持续抛"缺少必要配置"——用户根本查不出原因。
     * 新增配置键时同样会踩这个坑：老用户的库里没有那一行，写入就静默失败。
     */
    private boolean upsertConfig(String configKey, String configValue) {
        if (configKey == null || configKey.isBlank()) {
            log.warn("配置键为空，跳过写入");
            return false;
        }

        ConfigEntity config = getConfigByKey(configKey);

        if (config != null) {
            config.setConfigValue(configValue);
            config.setUpdatedAt(LocalDateTime.now());
            if (configMapper.updateById(config) > 0) {
                log.info("更新配置: {}", configKey);
                return true;
            }
            log.warn("更新配置失败: {}", configKey);
            return false;
        }

        ConfigEntity created = new ConfigEntity();
        created.setConfigKey(configKey);
        created.setConfigValue(configValue);
        created.setConfigType("string");
        created.setCategory("custom");
        created.setDescription("由配置接口自动创建");
        created.setCreatedAt(LocalDateTime.now());
        created.setUpdatedAt(LocalDateTime.now());

        if (configMapper.insert(created) > 0) {
            log.info("配置键不存在，已自动创建: {}", configKey);
            return true;
        }
        log.warn("创建配置失败: {}", configKey);
        return false;
    }

    /**
     * 创建新配置
     * @param config 配置实体
     * @return 是否创建成功
     */
    @Transactional
    public boolean createConfig(ConfigEntity config) {
        config.setCreatedAt(LocalDateTime.now());
        config.setUpdatedAt(LocalDateTime.now());

        int result = configMapper.insert(config);

        if (result > 0) {
            log.info("创建配置成功: {} = {}", config.getConfigKey(), config.getConfigValue());
            return true;
        }

        return false;
    }

    /**
     * 统一入口：从专表 liepin_config 读取并构建 LiepinConfig
     * 说明：每个平台维持专表，由 ConfigService 暴露统一读取方法供 Worker 使用。
     */
    public LiepinConfig getLiepinConfig() {
        LiepinConfigEntity entity = liepinService.getFirstConfig();

        LiepinConfig config = new LiepinConfig();

        // 关键词解析：支持逗号、中文逗号、或 [a,b] 格式
        java.util.List<String> keywords = new java.util.ArrayList<>();
        if (entity != null && entity.getKeywords() != null) {
            String raw = entity.getKeywords().trim();
            raw = raw.replace('，', ',');
            if (raw.startsWith("[") && raw.endsWith("]")) {
                raw = raw.substring(1, raw.length() - 1);
            }
            for (String s : raw.split(",")) {
                String t = s.trim();
                if (!t.isEmpty()) keywords.add(t);
            }
        }
        config.setKeywords(keywords);

        // 城市编码：支持多选（逗号 / 中文逗号 / 括号列表），允许中文名或代码；空 = 不限
        java.util.List<String> cityCodes = new java.util.ArrayList<>();
        String rawCity = entity == null ? null : entity.getCity();
        if (rawCity != null && !rawCity.trim().isEmpty()) {
            String raw = rawCity.trim().replace('，', ',');
            if (raw.startsWith("[") && raw.endsWith("]")) {
                raw = raw.substring(1, raw.length() - 1);
            }
            for (String part : raw.split(",")) {
                String token = part.trim().replaceAll("^\"|\"$", "");
                if (token.isEmpty()) {
                    continue;
                }
                // 「不限」/「全国」是超集，选了它就只跑一轮全国，不再叠加其它城市
                if ("不限".equals(token) || "全国".equals(token)) {
                    cityCodes.clear();
                    cityCodes.add("410");
                    break;
                }
                String code = liepinService.getCodeByTypeAndName("city", token);
                if (code != null && !code.isEmpty()) {
                    cityCodes.add(code);
                } else if (liepinService.getOptionByTypeAndCode("city", token) != null) {
                    cityCodes.add(token);
                } else {
                    // 手填的城市码不一定在 liepin_option 里，按代码原样使用
                    log.warn("猎聘配置中的城市 {} 未在 liepin_option 表中找到，按城市码原值使用", token);
                    cityCodes.add(token);
                }
            }
        }
        config.setCityCode(cityCodes);

        // 区县级城市（目前只有容城县）→ 搜索用保定(140030) + 地域过滤。
        // 猎聘没有容城的城市页（city-rongcheng 返回 404，城市列表 305 项里也没有），
        // 但保定结果的地域字段写作"雄安新区-容城县"（liepin_data.job_area 实测），
        // 所以只能按保定搜 + 按地域过滤。
        //
        // 注意必须把区县码从 cityCodes 里"换掉"而不是"追加"：容城县在 liepin_option
        // 里存的码是 130629（与 Boss/智联同口径的行政区划码），上面的城市解析循环会
        // 把它原样加进 cityCodes，拼进 URL 就是 city=130629 —— 猎聘会返回 404 或空页，
        // 等于白白多发一次请求。
        java.util.List<String> lpAreaFilter = new java.util.ArrayList<>();
        if (rawCity != null && !rawCity.trim().isEmpty()) {
            for (String part : rawCity.trim().replace('，', ',').split(",")) {
                String token = part.trim().replaceAll("^[\"\\[]|[\"\\]]$", "");
                if ("容城县".equals(token) || "容城".equals(token)
                        || "130629".equals(token)) {
                    lpAreaFilter.add("容城县");
                    // 把区县码（130629）及其同名占位都剔除，只留父城市
                    cityCodes.remove("130629");
                    if (!cityCodes.contains("140030")) {
                        cityCodes.add("140030");
                    }
                    config.setCityCode(cityCodes);
                }
            }
        }
        if (!lpAreaFilter.isEmpty()) {
            config.setAreaFilter(lpAreaFilter);
            // scope：地域白名单只对保定 140030 生效。
            // 不写的话用户「北京+深圳+容城县」多选时，北京的结果也会被"只允许容城县"判掉，
            // 表现为"加了个城市，其它城市全不投了"。
            config.setAreaFilterScope(java.util.List.of("140030"));
            log.info("猎聘城市含容城县，搜索改用保定 140030，并启用地域过滤 {}", lpAreaFilter);
        }

        // 薪资代码：支持中文名或代码
        String salaryCode = entity != null ? entity.getSalaryCode() : null;
        if (salaryCode == null || salaryCode.isBlank()) {
            config.setSalary("");
        } else {
            String codeByName = liepinService.getCodeByTypeAndName("salary", salaryCode.trim());
            config.setSalary((codeByName != null && !codeByName.isEmpty()) ? codeByName : salaryCode.trim());
        }

        // 新增筛选（猎聘为单选，"不限"/空 → null）
        config.setExperience(blankToNull(entity == null ? null : entity.getExperience()));
        config.setDegree(blankToNull(entity == null ? null : entity.getDegree()));
        config.setCompanySize(blankToNull(entity == null ? null : entity.getCompanySize()));
        // 2026-12-09：智联站点没有活跃度筛选参数，该字段不再参与搜索与判定
        // （活跃度统一由 local_filter_config.activity 控制）。保留赋值只为兼容老配置的读写链路。
        config.setActivity(blankToNull(entity == null ? null : entity.getActivity()));

        // 黑名单（2026-12-09 统一）：数据源改为 blacklist 表，查询范围「本平台 + 全局」，
        // 在「本地判定」里维护一条即可对三个平台同时生效。
        // 旧的 config.blacklist 字段仍合并进来（只读），保证历史配置不丢。
        java.util.LinkedHashSet<String> blacklist = new java.util.LinkedHashSet<>(
                blacklistService.getValues("liepin", null));
        if (entity != null && entity.getBlacklist() != null) {
            String raw = entity.getBlacklist().trim();
            if (!raw.isEmpty()) {
                raw = raw.replace('，', ',').replace('\r', '\n');
                for (String line : raw.split("[\\n,]")) {
                    String t = line.trim();
                    if (!t.isEmpty()) {
                        blacklist.add(t);
                    }
                }
            }
        }
        config.setBlacklist(new java.util.ArrayList<>(blacklist));

        // 打招呼后是否自动发在线简历
        config.setSendResume(entity != null && Integer.valueOf(1).equals(entity.getSendResume()));

        return config;
    }

    /** "不限"、"-"、空 一律转 null */
    private String blankToNull(String v) {
        if (v == null) {
            return null;
        }
        String t = v.trim();
        if (t.isEmpty() || "不限".equals(t) || "-".equals(t)) {
            return null;
        }
        return t;
    }

    /**
     * 统一入口：从专表 boss_config 读取并构建 BossConfig
     */
    public BossConfig getBossConfig() {
        return bossService.loadBossConfig();
    }

    /**
     * 统一入口：从专表 zhilian_config 读取并构建 ZhilianConfig
     */
    public ZhilianConfig getZhilianConfig() {
        return zhilianService.loadZhilianConfig();
    }
}
