package com.offerpilot.worker.utils;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 本地判定匹配器（三平台共用，2026-12-09 抽离）。
 *
 * <p><b>为什么统一到这里：</b>三个平台此前各写一套判定，口径不一致——
 * 学历用字符串 {@code contains}、猎聘的规模用 {@code equals} 精确比、
 * Boss 的规模又是解析成人数区间。同一个岗位在三个平台可能得出不同结论。</p>
 *
 * <p><b>统一口径：全部按"区间 / 等级"判定，不做正则或文本包含匹配。</b>
 * <ul>
 *   <li>学历 → 映射成等级（博士5 硕士4 本科3 大专2 中专1 高中0.5），按等级相等判定</li>
 *   <li>工作年限 → 解析成 [min,max] 年，按<b>区间交集</b>判定</li>
 *   <li>企业规模 → 解析成 [min,max] 人，按<b>区间交集</b>判定</li>
 *   <li>薪资 → 解析成 [min,max] k/月，按<b>区间交集</b>判定</li>
 * </ul></p>
 *
 * <p>「不限」的语义（用户 2026-12-09 定稿）：配置里勾「不限」= 只投岗位标注"不限"的，
 * 不是"这一项不限制"；配置整项为空才是不筛。</p>
 */
public final class LocalFilterMatcher {

    private LocalFilterMatcher() {
    }

    // ==================== 学历 ====================

    /** 学历等级：数字越大越高；「不限」或解析不出返回 -1 */
    public static double degreeLevel(String text) {
        if (text == null) {
            return -1;
        }
        String t = text.replaceAll("\\s", "");
        if (t.isEmpty() || t.contains("不限")) {
            return -1;
        }
        if (t.contains("博士")) {
            return 5;
        }
        if (t.contains("硕士") || t.contains("研究生")) {
            return 4;
        }
        if (t.contains("本科")) {
            return 3;
        }
        if (t.contains("大专") || t.contains("专科")) {
            return 2;
        }
        if (t.contains("中专") || t.contains("中技")) {
            return 1;
        }
        if (t.contains("高中")) {
            return 0.5;
        }
        if (t.contains("初中")) {
            return 0;
        }
        return -1;
    }

    /**
     * 学历匹配：配置里的学历等级集合包含岗位要求等级 → 通过。
     * <p>"本科"与"统招本科"都映射到 3，因此不会因为多了"统招"两个字就判不匹配。</p>
     */
    public static boolean matchDegree(List<String> selected, String jobDegree) {
        if (selected == null || selected.isEmpty()) {
            return true;
        }
        boolean jobUnlimited = jobDegree != null && jobDegree.contains("不限");
        double jobLevel = degreeLevel(jobDegree);
        // 岗位学历读不到、或那个位置被技能标签占了（如"Python"）→ 不拦，避免误杀
        if (jobLevel < 0 && !jobUnlimited) {
            return true;
        }
        for (String s : selected) {
            if ("不限".equals(s)) {
                if (jobUnlimited) {
                    return true;
                }
                continue;
            }
            double lv = degreeLevel(s);
            if (lv < 0) {
                continue;
            }
            // 岗位写"不限"或读不到：只要配置里有任何具体档位就放行
            if (jobLevel < 0) {
                return true;
            }
            if (lv == jobLevel) {
                return true;
            }
        }
        return false;
    }

    // ==================== 工作年限 ====================

    /** "1-3年" / "3年以上" / "1年以内" / "应届" → [min,max]；「不限」或解析不出返回 null */
    public static int[] yearSpan(String text) {
        if (text == null) {
            return null;
        }
        String t = text.replaceAll("\\s", "");
        if (t.isEmpty() || t.contains("不限")) {
            return null;
        }
        if (t.contains("应届") || t.contains("在校")) {
            return new int[]{0, 1};
        }
        Matcher m = Pattern.compile("(\\d+)\\s*[-~至]\\s*(\\d+)\\s*年").matcher(t);
        if (m.find()) {
            return new int[]{Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2))};
        }
        m = Pattern.compile("(\\d+)\\s*年以上").matcher(t);
        if (m.find()) {
            return new int[]{Integer.parseInt(m.group(1)), 99};
        }
        m = Pattern.compile("(\\d+)\\s*年(以下|以内)").matcher(t);
        if (m.find()) {
            return new int[]{0, Integer.parseInt(m.group(1))};
        }
        return null;
    }

    /**
     * 工作年限匹配：区间有交集 → 通过。
     * <p>岗位写"经验不限"时，只有配置里勾了「不限」才通过。</p>
     */
    public static boolean matchExperience(List<String> selected, String jobExp) {
        if (selected == null || selected.isEmpty()) {
            return true;
        }
        boolean jobUnlimited = jobExp != null && jobExp.contains("不限");
        int[] job = jobUnlimited ? null : yearSpan(jobExp);
        // 岗位年限文案解析不出（取值可能被技能标签占用）→ 不拦，避免误杀
        if (job == null && !jobUnlimited) {
            return true;
        }
        for (String s : selected) {
            if ("不限".equals(s)) {
                if (jobUnlimited) {
                    return true;
                }
                continue;
            }
            if (jobUnlimited) {
                continue;
            }
            int[] want = yearSpan(s);
            if (want == null) {
                continue;
            }
            // 岗位文案解析不出（取值可能被技能标签占用）：不拦，避免误杀
            if (job == null) {
                return true;
            }
            if (Math.max(job[0], want[0]) <= Math.min(job[1], want[1])) {
                return true;
            }
        }
        return false;
    }

    // ==================== 企业规模 ====================

    /**
     * 规模文案 → [min,max] 人数。
     * <p>支持 "0-20人" / "1-49人" / "5000-9999人" / "10000人以上" / "少于50人" 等写法。
     * 解析不出返回 null。</p>
     */
    public static int[] scaleSpan(String text) {
        if (text == null) {
            return null;
        }
        String t = text.replaceAll("\\s", "").replace("人", "");
        if (t.isEmpty() || t.contains("不限")) {
            return null;
        }
        if (t.contains("以上")) {
            Matcher m = Pattern.compile("(\\d+)").matcher(t);
            return m.find() ? new int[]{Integer.parseInt(m.group(1)), 9_999_999} : null;
        }
        if (t.contains("以下") || t.contains("少于") || t.contains("以内")) {
            Matcher m = Pattern.compile("(\\d+)").matcher(t);
            return m.find() ? new int[]{0, Integer.parseInt(m.group(1))} : null;
        }
        if (t.contains("大于") || t.contains("超过")) {
            Matcher m = Pattern.compile("(\\d+)").matcher(t);
            return m.find() ? new int[]{Integer.parseInt(m.group(1)), 9_999_999} : null;
        }
        Matcher m = Pattern.compile("(\\d+)\\s*[-~至]\\s*(\\d+)").matcher(t);
        if (m.find()) {
            int a = Integer.parseInt(m.group(1));
            int b = Integer.parseInt(m.group(2));
            return new int[]{Math.min(a, b), Math.max(a, b)};
        }
        return null;
    }

    /**
     * 企业规模匹配：人数区间有交集 → 通过。
     * <p>这是关键修正：配置「5000-9999人」与岗位「5000-10000人」有重叠，应当放行。
     * 旧实现用 {@code equals} 精确比，这类岗位会被整批误杀。</p>
     */
    public static boolean matchCompanySize(List<String> selected, String jobScale) {
        if (selected == null || selected.isEmpty()) {
            return true;
        }
        boolean jobUnlimited = jobScale != null && jobScale.contains("不限");
        int[] job = jobUnlimited ? null : scaleSpan(jobScale);
        // 岗位规模读不到 → 不拦，避免误杀
        if (job == null && !jobUnlimited) {
            return true;
        }
        for (String s : selected) {
            if ("不限".equals(s)) {
                if (jobUnlimited) {
                    return true;
                }
                continue;
            }
            if (jobUnlimited) {
                continue;
            }
            int[] want = scaleSpan(s);
            if (want == null) {
                continue;
            }
            // 岗位规模读不到：不拦，避免误杀
            if (job == null) {
                return true;
            }
            if (Math.max(job[0], want[0]) <= Math.min(job[1], want[1])) {
                return true;
            }
        }
        return false;
    }

    // ==================== 薪资 ====================

    /**
     * 薪资文案 → [min,max] k/月。
     * <p>支持 "15-25K·14薪" / "1.5-3万" / "8000-12000元" / "20-40k"；
     * 面议、日薪、时薪、解析不出返回 null。</p>
     */
    public static int[] salarySpan(String text) {
        if (text == null) {
            return null;
        }
        String t = text.replaceAll("\\s", "").replace("*", "");
        if (t.isEmpty() || t.contains("面议") || t.contains("元/天") || t.contains("元/时")) {
            return null;
        }
        // 去掉 "·14薪" 这类后缀，否则 14 会被当成第二个数字
        String core = t.split("·")[0];
        double unit;
        if (core.contains("万")) {
            unit = 10;          // 万/月 → k
        } else if (core.contains("元")) {
            unit = 0.001;       // 元 → k
        } else {
            unit = 1;           // k 或无单位
        }
        Matcher m = Pattern.compile("(\\d+(?:\\.\\d+)?)").matcher(core);
        java.util.List<Double> nums = new java.util.ArrayList<>();
        while (m.find() && nums.size() < 2) {
            nums.add(Double.parseDouble(m.group(1)));
        }
        if (nums.isEmpty()) {
            return null;
        }
        int lo = (int) Math.round(nums.get(0) * unit);
        int hi = nums.size() > 1 ? (int) Math.round(nums.get(1) * unit) : lo;
        if (lo <= 0 && hi <= 0) {
            return null;
        }
        return new int[]{Math.min(lo, hi), Math.max(lo, hi)};
    }

    /** 薪资匹配：岗位区间与期望区间有交集 → 通过；面议/读不到 → 放行 */
    public static boolean matchSalary(Integer wantMinK, Integer wantMaxK, String jobSalaryText) {
        if (wantMinK == null && wantMaxK == null) {
            return true;
        }
        int min = wantMinK != null ? wantMinK : 0;
        int max = wantMaxK != null ? wantMaxK : Integer.MAX_VALUE;
        int[] job = salarySpan(jobSalaryText);
        if (job == null) {
            return true;
        }
        return job[0] <= max && job[1] >= min;
    }

    /** 薪资跳过原因（日志用），通过返回 null */
    public static String salarySkipReason(Integer wantMinK, Integer wantMaxK, String jobSalaryText) {
        if (matchSalary(wantMinK, wantMaxK, jobSalaryText)) {
            return null;
        }
        int min = wantMinK != null ? wantMinK : 0;
        int max = wantMaxK != null ? wantMaxK : Integer.MAX_VALUE;
        return "薪资【" + jobSalaryText + "】与期望 " + min + "-" + max + "k 无交集";
    }
}
