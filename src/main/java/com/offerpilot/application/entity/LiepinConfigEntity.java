package com.offerpilot.application.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("liepin_config")
public class LiepinConfigEntity {
    @TableId(type = IdType.AUTO)
    /** 主键ID */
    private Long id;

    /** 搜索关键词 */
    private String keywords;

    /** 城市（名称或代码） */
    private String city;

    /** 薪资代码或范围 */
    private String salaryCode;

    /** 工作年限筛选（如 3-5年，空表示不限；猎聘为单选） */
    private String experience;

    /** 学历筛选（如 本科，空表示不限；猎聘为单选） */
    private String degree;

    /** 公司人数筛选（如 100-499人，空表示不限；猎聘为单选） */
    private String companySize;

    /** 招聘者活跃度（如 一天以内，空表示不限；猎聘为单选） */
    private String activity;

    /** 岗位/公司黑名单（换行或逗号分隔，命中则跳过） */
    private String blacklist;

    /** 打招呼后是否自动发在线简历：1=发，0=不发 */
    private Integer sendResume;

    /** 创建时间 */
    private LocalDateTime createdAt;

    /** 更新时间 */
    private LocalDateTime updatedAt;
}
