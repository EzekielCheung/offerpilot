package com.offerpilot.application.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 黑名单实体类（多平台共用一张表，靠 platform 列区分）。
 *
 * <p>表名沿用 {@code boss_blacklist} 是历史原因：最早只有 Boss 有黑名单，
 * 后来猎聘与智联也要同一套能力，独立建表会让三份逻辑各写一遍，
 * 因此改为共享一张表 + {@code platform} 列。老数据全部属于 Boss，
 * 迁移时由 DEFAULT 'boss' 兜底，无需手工回填。
 */
@Data
@TableName("boss_blacklist")
public class BlacklistEntity {

    /**
     * 主键ID
     */
    @TableId(type = IdType.AUTO)
    private Long id;

    /**
     * 所属平台：boss / liepin / zhilian
     */
    private String platform;

    /**
     * 类型：company(公司), recruiter(招聘者), job(职位)
     */
    private String type;

    /**
     * 黑名单值
     */
    private String value;

    /**
     * 创建时间
     */
    private LocalDateTime createdAt;

    /**
     * 更新时间
     */
    private LocalDateTime updatedAt;
}
