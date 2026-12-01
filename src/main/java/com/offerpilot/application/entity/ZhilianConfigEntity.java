package com.offerpilot.application.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("zhilian_config")
public class ZhilianConfigEntity {
    @TableId(type = IdType.AUTO)
    /** 主键ID */
    private Long id;

    /** 搜索关键词（逗号或括号列表，例如 "[Java,后端]" 或 "Java,后端"） */
    private String keywords;

    /** 城市（中文名或代码，单值） */
    private String cityCode;

    /** 薪资范围（中文名或代码，单值） */
    private String salary;

    /** 工作年限筛选（如 3-5年，不限时为空） */
    private String experience;

    /** 学历筛选（如 本科，不限时为空） */
    private String degree;

    /** 公司人数筛选（如 100-299人，不限时为空） */
    private String companySize;

    /** 发布者活跃度筛选（如今日活跃，不限时为空） */
    private String activity;

    /** 岗位/公司黑名单（换行或逗号分隔，命中则跳过） */
    private String blacklist;

    /** 创建时间 */
    private LocalDateTime createdAt;

    /** 更新时间 */
    private LocalDateTime updatedAt;
}