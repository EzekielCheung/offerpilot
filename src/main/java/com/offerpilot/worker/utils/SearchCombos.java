package com.offerpilot.worker.utils;

import java.util.ArrayList;
import java.util.List;

/**
 * 搜索维度组合展开：<b>关键词 × 城市 × 工作年限 × 学历 × 活跃度 × 薪资</b>。
 *
 * <p>背景：三个平台的站点筛选都只认单值，而用户配置是多值（如学历=本科,大专、薪资多选）。
 * 与其在本地"猜"该用哪一档，不如把配置里的每个取值都当成一个独立搜索维度，
 * 枚举所有组合逐个搜 —— 这样每一档都能被站点真正检索到，不会因为
 * "只传了第一档"而漏掉其他档位的岗位。</p>
 *
 * <p><b>展开顺序是有意的：城市在最外层。</b>真人换城市会先回首页改地区，
 * 不会盯着一个关键词在多个城市连刷；按"城市 → 关键词 → 年限 → 学历 → 活跃度 → 薪资"
 * 展开后，同一个城市内的连续请求更像是同一个人在逐步收窄条件。</p>
 *
 * <p>某一维度为空（或只勾了「不限」）时，用一个 {@code null} 占位，
 * 表示"这个维度不参与筛选"，站点 URL 上不带对应参数。</p>
 */
public final class SearchCombos {

    private SearchCombos() {
    }

    /** 一个搜索组合 */
    public static final class Combo {
        /** 在完整组合列表中的下标：轮转游标靠它推进，避免再反查 */
        public final int index;
        public final String keyword;
        public final String city;
        /** null 表示不限（站点不带该参数） */
        public final String experience;
        public final String degree;
        public final String activity;
        /** 平台薪资档位代码；null 表示不限 */
        public final String salary;

        public Combo(int index, String keyword, String city, String experience,
                     String degree, String activity, String salary) {
            this.index = index;
            this.keyword = keyword;
            this.city = city;
            this.experience = experience;
            this.degree = degree;
            this.activity = activity;
            this.salary = salary;
        }

        @Override
        public String toString() {
            return keyword + "@" + (city == null || city.isEmpty() ? "不限城市" : city)
                    + " | 经验:" + (experience == null ? "不限" : experience)
                    + " | 学历:" + (degree == null ? "不限" : degree)
                    + " | 活跃:" + (activity == null ? "不限" : activity)
                    + " | 薪资:" + (salary == null ? "不限" : salary);
        }
    }

    /**
     * 展开全部组合。
     *
     * @param keywords    关键词（必填）
     * @param cities      城市码
     * @param experiences 工作年限取值（空 = 不限）
     * @param degrees     学历取值（空 = 不限）
     * @param activities  活跃度取值（空 = 不限）
     * @param salaries    薪资档位取值（空 = 不限）
     */
    public static List<Combo> expand(List<String> keywords, List<String> cities,
                                     List<String> experiences, List<String> degrees,
                                     List<String> activities, List<String> salaries) {
        List<String> kws = orUnlimited(keywords);
        List<String> cts = orUnlimited(cities);
        List<String> exps = orUnlimited(experiences);
        List<String> degs = orUnlimited(degrees);
        List<String> acts = orUnlimited(activities);
        List<String> sals = orUnlimited(salaries);

        List<Combo> out = new ArrayList<>();
        // 城市在外层：同一城市内连续换关键词，更接近真人操作
        for (String city : cts) {
            for (String kw : kws) {
                for (String exp : exps) {
                    for (String deg : degs) {
                        for (String act : acts) {
                            for (String sal : sals) {
                                out.add(new Combo(out.size(), kw, city, exp, deg, act, sal));
                            }
                        }
                    }
                }
            }
        }
        return out;
    }

    /**
     * 解析多选薪资配置（猎聘/智联的薪资字段是字符串）。
     * <p>用 {@code ;} 分隔，因为智联的档位代码本身带逗号（如 {@code 15001,25000}）。
     * 含「不限」时按不限处理（返回空列表），由调用方用 null 占位。</p>
     */
    public static List<String> splitSalaryValues(String raw) {
        List<String> out = new ArrayList<>();
        if (raw == null) {
            return out;
        }
        for (String part : raw.split("[;；\\r\\n]+")) {
            String v = part.trim();
            if (v.isEmpty()) {
                continue;
            }
            if ("不限".equals(v)) {
                return new ArrayList<>();
            }
            out.add(v);
        }
        return out;
    }

    /** 空列表 → 单个 null（表示"该维度不限"） */
    private static List<String> orUnlimited(List<String> src) {
        List<String> out = new ArrayList<>();
        if (src != null) {
            for (String s : src) {
                if (s != null && !s.trim().isEmpty()) {
                    out.add(s.trim());
                }
            }
        }
        if (out.isEmpty()) {
            out.add(null);
        }
        return out;
    }
}
