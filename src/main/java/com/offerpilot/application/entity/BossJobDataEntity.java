package com.offerpilot.application.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * boss_data 表实体
 */
@Data
@TableName("boss_data")
public class BossJobDataEntity {
    @TableId(type = IdType.AUTO)
    private Long id;

    @TableField("encrypt_id")
    private String encryptId;

    @TableField("encrypt_user_id")
    private String encryptUserId;

    @TableField("company_name")
    private String companyName;

    @TableField("job_name")
    private String jobName;

    @TableField("salary")
    private String salary;

    @TableField("location")
    private String location;

    @TableField("experience")
    private String experience;

    @TableField("degree")
    private String degree;

    @TableField("hr_name")
    private String hrName;

    @TableField("hr_position")
    private String hrPosition;

    @TableField("hr_active_status")
    private String hrActiveStatus;

    @TableField("delivery_status")
    private String deliveryStatus; // 默认 未投递 / 已投递 / 已过滤 / 投递失败

    /**
     * 投出这条岗位的账号作用域 key（默认账号是 {@code boss}，新账号是 {@code boss#id}）。
     *
     * <p>日投递额度是<b>按账号</b>算的（站点给的是单账号配额），所以统计"今天投了多少"
     * 必须能区分是哪個号投的。升级前的老数据这一列是空值，一律归默认账号。</p>
     */
    @TableField("account_key")
    private String accountKey;

    @TableField("job_description")
    private String jobDescription;

    @TableField("job_url")
    private String jobUrl;

    @TableField("recruitment_status")
    private String recruitmentStatus;

    @TableField("company_address")
    private String companyAddress;

    @TableField("industry")
    private String industry;

    @TableField("introduce")
    private String introduce;

    @TableField("financing_stage")
    private String financingStage;

    @TableField("company_scale")
    private String companyScale;

    @TableField("created_at")
    private LocalDateTime createdAt;

    @TableField("updated_at")
    private LocalDateTime updatedAt;
}