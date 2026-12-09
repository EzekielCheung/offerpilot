package com.offerpilot.application.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.offerpilot.application.entity.LocalFilterConfigEntity;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Update;

/**
 * 本地判定配置 Mapper（三平台共用，单行配置）。
 */
@Mapper
public interface LocalFilterConfigMapper extends BaseMapper<LocalFilterConfigEntity> {

    /**
     * 兜底建表（幂等）。
     * <p>BaseMapper 只能做 DML，DDL 需要自定义语句。表结构必须与
     * {@link LocalFilterConfigEntity} 的字段一一对应，否则 MyBatis-Plus 拼出的
     * 全列查询会因为缺列直接 500。</p>
     */
    @Update("CREATE TABLE IF NOT EXISTS local_filter_config (" +
            " id            INTEGER PRIMARY KEY," +
            " degree        TEXT," +
            " experience    TEXT," +
            " company_size  TEXT," +
            " salary_min    INTEGER," +
            " salary_max    INTEGER," +
            " activity      TEXT," +
            " relevance     INTEGER DEFAULT 1," +
            " relevance_exclude TEXT," +
            " relevance_include TEXT," +
            " updated_at    DATETIME" +
            ")")
    void ensureTable();

    /** 老库补列：relevance_exclude 是 2026-12-09 新增的，已存在的表不会自动加 */
    @Update("ALTER TABLE local_filter_config ADD COLUMN relevance_exclude TEXT")
    void addRelevanceExcludeColumn();

    /** 老库补列：relevance_include（投递方向白名单）2026-12-09 新增 */
    @Update("ALTER TABLE local_filter_config ADD COLUMN relevance_include TEXT")
    void addRelevanceIncludeColumn();
}
