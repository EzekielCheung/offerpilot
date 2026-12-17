package com.offerpilot.worker.liepin;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 猎聘搜索 URL 的筛选项拼接。
 *
 * <p>2026-12-09 起猎聘改成「五维组合」：组合展开后每个维度只剩单值；
 * 2026-12-14 薪资也进入搜索组合（{@code salaryCode}），{@code getSearchUrl} 的签名随之变成
 * 五个入参（cityCode / experience / degree / activity / salary）。
 * 站点只认单值，多值会被整段丢弃，所以这里盯四件事：
 * <ul>
 *   <li>单值要映射成正确的编码；</li>
 *   <li>取值不在编码表里（例如别的平台的「100-299人」）时不能把 URL 拼坏，也不能让整项条件无声失效；</li>
 *   <li>薪资档位能按站点格式下发（固定档位 1..7，自定义下限$上限）；</li>
 *   <li>{@code scene=condition} 必须带——缺了站点会把前面的筛选参数当成初始态清空。</li>
 * </ul>
 *
 * <p>公司规模已改为本地判定（不再进 URL），所以不再断言 {@code compScale}。</p>
 */
class LiepinSearchUrlTest {

    private static String buildUrl(String cityCode, String experience, String degree, String activity)
            throws Exception {
        return buildUrl(cityCode, experience, degree, activity, null);
    }

    private static String buildUrl(String cityCode, String experience, String degree,
                                   String activity, String salary) throws Exception {
        Liepin liepin = new Liepin();
        Method m = Liepin.class.getDeclaredMethod("getSearchUrl",
                String.class, String.class, String.class, String.class, String.class);
        m.setAccessible(true);
        return (String) m.invoke(liepin, cityCode, experience, degree, activity, salary);
    }

    @Test
    @DisplayName("三个维度都按编码表下发单值，并带上 scene=condition")
    void singleValueCodesAreEmitted() throws Exception {
        String url = buildUrl("410", "1-3年", "本科", "今日活跃");

        assertTrue(url.contains("city=410&dq=410"), url);
        // '$' 会被转义成 %24，站点按 workYearCode=1$3 识别
        assertTrue(url.contains("workYearCode=1%243"), url);
        assertTrue(url.contains("eduLevel=040"), url);
        // 「今日活跃」是智联的说法，猎聘等同一天以内
        assertTrue(url.contains("pubTime=1"), url);
        assertTrue(url.contains("scene=condition"), "缺 scene 站点会清空筛选参数：" + url);
        assertTrue(url.endsWith("currentPage=0"), url);
    }

    @Test
    @DisplayName("取值不在编码表时跳过该项，不能拼坏 URL，也不能连累其它条件")
    void unknownValueIsSkippedWithoutBreakingOthers() throws Exception {
        // 「明天」不是猎聘的活跃档位，应与「今日活跃」区分开
        String url = buildUrl("410", "1-3年", "本科", "明天");

        assertFalse(url.contains("pubTime="), "未知活跃档位不应下发 pubTime: " + url);
        assertTrue(url.contains("workYearCode=1%243"), "其它维度不该被连累: " + url);
        assertTrue(url.contains("eduLevel=040"), url);
        assertTrue(url.contains("scene=condition"), url);
        assertFalse(url.contains("null"), "未识别值不能拼进 URL: " + url);
    }

    @Test
    @DisplayName("薪资进入搜索组合：固定档位与自定义区间都按 salaryCode 下发")
    void salaryCodeIsEmitted() throws Exception {
        assertTrue(buildUrl("410", null, null, null, "3").contains("salaryCode=3&"));
        assertTrue(buildUrl("410", null, null, null, "10$25").contains("salaryCode=10$25&"));
        assertTrue(buildUrl("410", null, null, null, "10-25").contains("salaryCode=10$25&"));
        // 空 / 「不限」不应带 salaryCode
        assertFalse(buildUrl("410", null, null, null, "不限").contains("salaryCode="));
        assertFalse(buildUrl("410", null, null, null, " ").contains("salaryCode="));
        // 无法解析的写法不能拼坏 URL
        String bad = buildUrl("410", null, null, null, "abc-xyz");
        assertFalse(bad.contains("salaryCode="), "非法薪资不应下发: " + bad);
        assertFalse(bad.contains("null"), bad);
    }

    @Test
    @DisplayName("全部为空也要拼出合法 URL（只剩 scene 与页码）")
    void emptyConfigStillValid() throws Exception {
        String url = buildUrl(null, null, null, null);
        assertEquals("https://www.liepin.com/zhaopin/?scene=condition&currentPage=0", url);
    }
}
