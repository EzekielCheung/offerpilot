package com.offerpilot.application.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.offerpilot.application.entity.BlacklistEntity;
import com.offerpilot.application.mapper.BlacklistMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 黑名单统一服务（多平台共用一张表，靠 platform 列区分）。
 *
 * <p>为什么单独抽出来：黑名单最早只有 Boss 一家在用，方法长在 {@link BossService} 里，
 * 连表名都叫 {@code boss_blacklist}。现在猎聘和智联也要同一套能力，
 * 如果让这两个 Service 各自复制一遍增删查，三份逻辑迟早会写出三种不一致的行为
 * （比如一边 trim 了值、另一边没 trim，导致 contains 匹配失效）。
 *
 * <p>平台标识统一用 {@link #PLATFORM_BOSS} 这类常量，不要在各处散写字符串。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BlacklistService {

    public static final String PLATFORM_BOSS = "boss";
    public static final String PLATFORM_LIEPIN = "liepin";
    public static final String PLATFORM_ZHILIAN = "zhilian";

    /** 类型：公司 */
    public static final String TYPE_COMPANY = "company";
    /** 类型：招聘者/HR */
    public static final String TYPE_RECRUITER = "recruiter";
    /** 类型：岗位 */
    public static final String TYPE_JOB = "job";

    private final BlacklistMapper blacklistMapper;

    /** 按平台 + 类型取出黑名单值集合（投递时做匹配用） */
    public Set<String> getValues(String platform, String type) {
        return list(platform, type).stream()
                .map(BlacklistEntity::getValue)
                .collect(Collectors.toSet());
    }

    /** 按平台取出全部公司黑名单 */
    public Set<String> getCompanies(String platform) {
        return getValues(platform, TYPE_COMPANY);
    }

    /**
     * 全局黑名单标记。
     *
     * <p>黑名单统一到「本地判定」维护，一条记录对三个平台同时生效。
     * 存储上用 {@code platform='all'} 表示全局；旧的 platform=liepin/zhilian/boss
     * 数据仍然保留并继续生效（查询时一并带出），不需要迁移。</p>
     */
    public static final String GLOBAL_PLATFORM = "all";

    /**
     * 查询范围：全局池 + 本平台。
     *
     * <p>2026-12-09 修正：此前的实现是「只查 platform='all'」，但库里 12-09 之前的数据
     * 全部是按平台分开存的（boss/liepin/zhilian 各一份），{@code all} 一行都没有，
     * 也没有任何迁移代码。结果是一换新版本，三个平台的黑名单同时变成空——
     * 已拉黑的公司会被重新投递，这是最直接的封号与投诉来源。
     *
     * <p>改成「all + 本平台」之后：
     * <ul>
     *   <li>存量 141 行按各自平台继续生效，无需数据迁移，也不用担心迁移出错；</li>
     *   <li>新增（{@link #add}）统一写 {@code all}，三平台共享同一份；</li>
     *   <li>某个平台独有的词不会串到其它平台 —— 例如智联岗位黑名单里的
     *       {@code java / 全栈 / 小程序}，若并进全局池会把 Boss 与猎聘的
     *       同名技术岗整片拦掉，这里天然隔离。</li>
     * </ul>
     *
     * @param platform 平台标识；为空或已等于 {@link #GLOBAL_PLATFORM} 时只查全局池
     * @return 去重后的平台范围，全局池恒在首位
     */
    public static List<String> scopeOf(String platform) {
        if (platform == null || platform.isBlank() || GLOBAL_PLATFORM.equals(platform)) {
            return List.of(GLOBAL_PLATFORM);
        }
        return List.of(GLOBAL_PLATFORM, platform);
    }

    /**
     * 按平台 + 类型取出实体列表（前端展示需要 id 才能单条删除）。
     *
     * <p>查询范围是「全局池 + 本平台」，见 {@link #scopeOf(String)}。</p>
     */
    public List<BlacklistEntity> list(String platform, String type) {
        LambdaQueryWrapper<BlacklistEntity> wrapper = new LambdaQueryWrapper<>();
        wrapper.in(BlacklistEntity::getPlatform, scopeOf(platform));
        if (type != null && !type.isBlank()) {
            wrapper.eq(BlacklistEntity::getType, type);
        }
        wrapper.orderByAsc(BlacklistEntity::getId);
        return blacklistMapper.selectList(wrapper);
    }

    /** 按平台取出全部黑名单（不分类型） */
    public List<BlacklistEntity> listAll(String platform) {
        return list(platform, null);
    }

    /**
     * 新增一条黑名单。
     *
     * @return true 表示真的插入了；已存在或值为空返回 false
     */
    public boolean add(String platform, String type, String value) {
        // 2026-12-09：无论前端从哪个平台页面提交，一律写 platform='all'（三平台共享一份）；
        // platform 参数仍用于查重——同平台存量的旧记录也算"已存在"，避免新旧两条并存。
        if (type == null || value == null) {
            return false;
        }
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            return false;
        }
        if (exists(platform, type, trimmed)) {
            return false;
        }

        BlacklistEntity entity = new BlacklistEntity();
        entity.setPlatform(GLOBAL_PLATFORM);
        entity.setType(type);
        entity.setValue(trimmed);
        entity.setCreatedAt(LocalDateTime.now());
        entity.setUpdatedAt(LocalDateTime.now());
        try {
            return blacklistMapper.insert(entity) > 0;
        } catch (Exception e) {
            // 唯一索引兜底：exists() 与 insert 之间存在并发窗口，
            // 另一个请求可能刚好插了同一个值。这种情况语义上等于"已存在"，
            // 不该把 SQL 异常抛给前端变成 500。
            if (e.getMessage() != null && e.getMessage().contains("UNIQUE")) {
                log.debug("黑名单已存在（并发插入）: {} {} {}", platform, type, trimmed);
                return false;
            }
            throw e;
        }
    }

    /** 是否已存在（全局池 + 本平台，同类型同值） */
    public boolean exists(String platform, String type, String value) {
        if (value == null) {
            return false;
        }
        LambdaQueryWrapper<BlacklistEntity> wrapper = new LambdaQueryWrapper<>();
        wrapper.in(BlacklistEntity::getPlatform, scopeOf(platform))
                .eq(BlacklistEntity::getType, type)
                .eq(BlacklistEntity::getValue, value.trim());
        return blacklistMapper.selectCount(wrapper) > 0;
    }

    /** 按 id 删除（全局池与本平台的记录都允许删，但不会碰到别的平台） */
    public boolean removeById(String platform, Long id) {
        if (id == null) {
            return false;
        }
        LambdaQueryWrapper<BlacklistEntity> wrapper = new LambdaQueryWrapper<>();
        wrapper.in(BlacklistEntity::getPlatform, scopeOf(platform))
                .eq(BlacklistEntity::getId, id);
        return blacklistMapper.delete(wrapper) > 0;
    }

    /** 按值删除（同上：可删全局池与本平台的记录） */
    public boolean remove(String platform, String type, String value) {
        if (value == null) {
            return false;
        }
        LambdaQueryWrapper<BlacklistEntity> wrapper = new LambdaQueryWrapper<>();
        wrapper.in(BlacklistEntity::getPlatform, scopeOf(platform))
                .eq(BlacklistEntity::getType, type)
                .eq(BlacklistEntity::getValue, value.trim());
        return blacklistMapper.delete(wrapper) > 0;
    }
}
