package com.offerpilot.worker.zhilian;

import com.offerpilot.worker.utils.JobUtils;
import lombok.Data;
import lombok.SneakyThrows;

import java.util.List;
import java.util.Objects;

/**
 * @author OfferPilot
 * OfferPilot 职航 - 求职自动化控制台
 */
@Data
public class ZhilianConfig {
    /**
     * 搜索关键词列表
     */
    private List<String> keywords;

    /**
     * 城市编码
     */
    private String cityCode;

    /**
     * 地域名称过滤（可选）：只投递地域字段里包含这些名字的岗位。
     *
     * <p><b>为什么需要（2026-11-29 实测）：</b>智联的城市筛选只到地级市。
     * 用容城县的码 {@code 130629} 请求搜索页，返回的是空结果页（26.8KB，
     * 和无意义码一样）；而保定 {@code jl=570} 的搜索结果里容城出现 80 次、
     * 雄安 36 次 —— 说明雄安三县的岗位都归档在保定下面。
     * 所以"只投容城/雄安"只能按保定搜 + 本地地域过滤。为空表示不过滤。</p>
     */
    private List<String> areaFilter;

    /**
     * {@link #areaFilter} 的生效范围：只在<b>这些父城市码</b>的搜索结果里做地域过滤。
     *
     * <p>智联的 {@code cityCode} 是逗号分隔的多城市串（如 {@code 530,765,653}），
     * 如果 {@code areaFilter} 是全局白名单，加上容城县（会被换成保定 570）之后，
     * 北京/深圳/成都 的结果也会被「只允许容城」判掉，原有城市全废。
     * 所以地域过滤只在搜保定 570 时生效。为空表示不限定范围。</p>
     */
    private List<String> areaFilterScope;

    /**
     * 薪资筛选值（多选，用 {@code ;} 分隔；只用于搜索前置检索）。
     * <p>与智联搜索页「薪资」档位一致：如 {@code 8001,10000}（8K-10K）、
     * {@code 15001,25000}（15K-25K），单位元/月。每个档位会单独展开一个搜索组合，
     * 最终是否投递由本地判定决定。</p>
     */
    private String salary;

    /** 工作年限筛选值（空表示不限） */
    private String experience;

    /** 学历筛选值（空表示不限） */
    private String degree;

    /** 公司人数筛选值（空表示不限） */
    private String companySize;

    /** 发布者活跃度筛选值（空表示不限） */
    private String activity;

    /** 黑名单关键词：公司名或岗位名包含任一关键词则跳过 */
    private List<String> blacklist;


    // 注意：已改为在 ZhilianJobService 中通过 ConfigService 构建配置
    // 保留空的 init 以兼容旧调用，但建议不要再使用
    @SneakyThrows
    public static ZhilianConfig init() {
        throw new UnsupportedOperationException("请在 ZhilianJobService 中通过 ConfigService 构建配置");
    }

}
