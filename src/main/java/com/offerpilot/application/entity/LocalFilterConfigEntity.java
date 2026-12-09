package com.offerpilot.application.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 本地判定配置（三个平台共用一套）。
 *
 * <p><b>为什么单独抽一张表（2026-12-09）：</b>站点侧的筛选是不可靠的——
 * 猎聘的多值参数会被站点整段丢弃、智联和 Boss 的档位也都只认单值/固定枚举，
 * 结果是"配了筛选反而漏投对口岗位"。现在统一改成：
 * <b>站点层只负责按关键词 + 城市搜到岗位，所有筛选条件 100% 由本地判定。</b>
 * 既然本地是最终判定，配置就必须集中管理，否则三个平台各配一遍必然不一致。</p>
 *
 * <p>字段都是逗号分隔的多选串（与各平台原有格式一致），
 * 由 {@code LocalFilterService} 统一解析成列表，再交给各平台的本地判定使用。</p>
 */
@Data
@TableName("local_filter_config")
public class LocalFilterConfigEntity {

    /** 单行配置，固定 id=1 */
    @TableId(type = IdType.INPUT)
    private Long id;

    /** 学历：本科,大专（空/含"不限"= 不限） */
    private String degree;

    /** 工作年限：1-3年,3-5年（空/含"不限"= 不限） */
    private String experience;

    /** 企业规模：1-49人,100-499人（空/含"不限"= 不限） */
    private String companySize;

    /** 薪资下限（k/月），null 表示不限 */
    private Integer salaryMin;

    /** 薪资上限（k/月），null 表示不限 */
    private Integer salaryMax;

    /** 招聘者活跃度：一天以内,三天以内（空/含"不限"= 不限） */
    private String activity;

    /** 方向闸门开关：1 开启（默认），0 关闭 */
    private Integer relevance;

    /**
     * 方向闸门的自定义排除词（逗号分隔，2026-12-09 新增）。
     *
     * <p>内置词库（销售/外包/产品经理/测试/机器人/视觉…）已经沉淀在
     * {@code JobRelevance} 里，这里只补充"用户自己还想排掉的词"，
     * 命中即跳过，日志记为「方向排除词命中【x】」。与各平台的黑名单是两回事：
     * 黑名单按公司/岗位名匹配、优先级更高；这里只在方向闸门开启时生效。</p>
     */
    private String relevanceExclude;

    /**
     * 投递方向白名单（逗号分隔，2026-12-09 新增）。
     * <p>方向闸门改为"只投这些方向"：岗位标题必须命中其中之一，
     * 否则跳过。排除类需求交给黑名单，不再用内置排除词表。</p>
     */
    private String relevanceInclude;

    /** 更新时间 */
    private LocalDateTime updatedAt;
}
