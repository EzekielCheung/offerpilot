package com.offerpilot.worker.liepin;

import lombok.Data;

import java.util.List;

/**
 * @author OfferPilot
 * OfferPilot 职航 - 求职自动化控制台
 */
@Data
public class LiepinConfig {
    /**
     * 搜索关键词列表
     */
    private List<String> keywords;

    /**
     * 城市编码列表（支持多选；空列表 = 不限，只跑一轮全国）
     */
    private List<String> cityCode;

    /**
     * 地域名称过滤（可选）：只投递地域字段里包含这些名字的岗位。
     *
     * <p><b>为什么需要（2026-11-29 实测）：</b>猎聘有真正的雄安新区独立码
     * （{@code dqCode=140180}），但<b>没有容城县</b>（{@code city-rongcheng} 返回 404，
     * 城市列表 305 项里也不含容城）。而 {@code city=140030}（保定）的结果里
     * 地域字段写作 {@code 雄安新区-容城县}（见 liepin_data.job_area 实测数据），
     * 所以"只投容城"要按保定搜 + 本地按地域过滤。为空表示不过滤。</p>
     */
    private List<String> areaFilter;

    /**
     * {@link #areaFilter} 的生效范围：只在<b>这些父城市码</b>的搜索结果里做地域过滤。
     *
     * <p>猎聘的 {@code cityCode} 也是多城市列表（如 {@code 北京,深圳,成都}），
     * 全局白名单会把加上容城后的其它城市结果全部判掉。所以「只容城」只在
     * 搜保定 {@code 140030} 时生效，搜北京时完全不做地域过滤。为空表示不限定范围。</p>
     */
    private List<String> areaFilterScope;

    /**
     * 薪资筛选值（多选，用 {@code ;} 分隔；只用于搜索前置检索）。
     * <p>与猎聘搜索页「薪资」一致：固定档位 1..7，或自定义 {@code 下限$上限}（单位万/年）。
     * 每个档位会单独展开一个搜索组合，最终是否投递由本地判定决定。</p>
     */
    private String salary;

    /** 工作年限筛选值（空=不限） */
    private String experience;

    /** 学历筛选值（空=不限） */
    private String degree;

    /** 公司人数筛选值（空=不限） */
    private String companySize;

    /** 招聘者活跃度筛选值（空=不限） */
    private String activity;

    /** 岗位/公司黑名单关键词（岗位名或公司名包含任一关键词则跳过） */
    private List<String> blacklist;

    /** 打招呼后是否自动发送在线简历（猎聘聊天窗口只支持发在线简历，不支持 PDF 附件） */
    private Boolean sendResume;

}
