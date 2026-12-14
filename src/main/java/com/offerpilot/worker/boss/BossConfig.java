package com.offerpilot.worker.boss;

import lombok.Data;

import java.util.List;
import java.util.Map;

/**
 * @author OfferPilot
 * OfferPilot 职航 - 求职自动化控制台
 *
 * Boss配置数据类
 * 配置加载由 BossConfigLoaderService 负责
 */
@Data
public class BossConfig {
    public static final String DEFAULT_REPEAT_CHAT_MESSAGES = String.join("\n",
            "请问是有什么顾虑需要沟通吗？",
            "我可以去贵公司面试吗？",
            "请问贵公司还招人吗？",
            "对于这个岗位有什么技术需求呢？",
            "我可以把我的简历发给您看看吗？",
            "能问一下贵公司办公地点在哪里吗？需不需要经常出差");

    /** 每行一条跟进消息；空列表时跳过，不回退到首次打招呼语。 */
    private String repeatChatMessages = DEFAULT_REPEAT_CHAT_MESSAGES;

    public String randomRepeatChatMessage() {
        List<String> messages = repeatChatMessages == null ? List.of()
                : repeatChatMessages.lines().map(String::strip).filter(s -> !s.isEmpty()).toList();
        return messages.isEmpty() ? null
                : messages.get(java.util.concurrent.ThreadLocalRandom.current().nextInt(messages.size()));
    }
    /**
     * 用于打招呼的语句
     */
    private String sayHi;

    /**
     * 开发者模式
     */
    private Boolean debugger;

    /**
     * 搜索关键词列表
     */
    private List<String> keywords;

    /**
     * 城市编码
     */
    private List<String> cityCode;

    /**
     * 地域名称过滤（可选）：只投递 {@code locationName / areaDistrict / businessDistrict}
     * 里包含这些名字的岗位。
     *
     * <p><b>为什么需要它：</b>Boss 的城市筛选只到<b>地级市</b>——接口实测
     * {@code city=130629}（容城县行政区划码）返回 {@code total=0}，和乱填码表现一致；
     * {@code area=} / {@code district=} / {@code businessDistrict=} 这些参数也全部无效，
     * total 恒为 300。但保定（{@code 101090200}）的搜索结果里<b>本身就是混着雄安三县的</b>
     * （实测 30 个唯一岗位里 12 个是容城/雄县，占 40%），地域字段写作
     * {@code 保定, 雄安新区, 容城县}。</p>
     *
     * <p>所以"只投容城/雄安"只能用<b>搜索结果 + 本地过滤</b>这条路：
     * 搜索仍按保定跑，投递前再看地域字段是否命中白名单。为空表示不过滤（默认行为，
     * 与加这个字段之前完全一致）。</p>
     */
    private List<String> areaFilter;

    /**
     * {@link #areaFilter} 的生效范围：只在<b>这些父城市码</b>的搜索结果里做地域过滤。
     *
     * <p><b>为什么必须有它（2026-11-29 自查发现的真实缺陷）：</b>
     * 一开始 {@code areaFilter} 是个全局白名单 —— 只要非空，<b>所有</b>城市的岗位
     * 都要求地域命中「容城县」。但用户的实际配置是「北京,深圳,杭州,成都,南京」，
     * 加上容城县之后变成六个城市，全局白名单会把北京/深圳/... 的结果全部判掉，
     * 表现为<b>原有城市一个都不投了</b>。这是选择"增加一个城市"却顺手废掉其它城市，
     * 比不加这个功能更糟。</p>
     *
     * <p>所以地域过滤必须跟"这次搜的是哪个城市"绑定：搜保定（{@code 101090200}）
     * 才启用「只容城」，搜北京就完全不做地域过滤（{@code areaFilter} 对这些城市无意义，
     * 因为北京的结果本来就在北京）。空/缺省表示不做范围限定（兼容单城市老配置）。</p>
     */
    private List<String> areaFilterScope;

    /**
     * 自定义城市编码映射
     */
    private Map<String, String> customCityCode;

    /**
     * 行业列表
     */
    private List<String> industry;

    /**
     * 工作经验要求
     */
    private List<String> experience;

    /**
     * 工作类型
     */
    private String jobType;

    /**
     * 薪资范围（多选，平台档位代码如 405=10-20K）。
     * <p>只用于搜索前置检索：每个档位会单独展开一个搜索组合；
     * 最终是否投递由本地判定的期望薪资决定。</p>
     */
    private java.util.List<String> salary;

    /**
     * 学历要求列表
     */
    private List<String> degree;

    /**
     * 公司规模列表
     */
    private List<String> scale;

    /**
     * 公司融资阶段列表
     */
    private List<String> stage;

    /**
     * 是否过滤不活跃hr
     */
    private Boolean filterDeadHR;

    /**
     * 是否发送图片简历
     */
    private Boolean sendImgResume;
    /** 允许对“继续沟通”的Boss再次发送消息，默认关闭。 */
    private Boolean allowRepeatChat = false;

    /**
     * 目标薪资
     */
    private List<Integer> expectedSalary;

    /**
     * 等待时间
     */
    private String waitTime;

    /**
     * HR未上线状态
     */
    private List<String> deadStatus;
}
