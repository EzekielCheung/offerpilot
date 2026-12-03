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
 * <p>线上配置里混进了别的平台的取值（智联的「今日活跃」「100-299人」），
 * 原来的实现只打一条 info 就静默跳过，用户以为筛了其实没筛。这些用例盯住两件事：
 * 无效值不能把 URL 拼坏，也不能让整项条件无声失效。
 */
class LiepinSearchUrlTest {

    private static String buildUrl(LiepinConfig config) throws Exception {
        Liepin liepin = new Liepin();
        liepin.setConfig(config);
        Method m = Liepin.class.getDeclaredMethod("getSearchUrl");
        m.setAccessible(true);
        return (String) m.invoke(liepin);
    }

    @Test
    @DisplayName("今日活跃按「一天以内」下发，未知档位被跳过、不污染其它条件")
    void todayActiveMapsToOneDay() throws Exception {
        LiepinConfig c = new LiepinConfig();
        c.setCityCode(java.util.List.of("410"));
        c.setSalary("10$20");
        c.setExperience("1-3年");
        c.setDegree("本科,大专");
        c.setCompanySize("100-299人,1-49人,100-499人");
        c.setActivity("今日活跃,一天以内");

        String url = buildUrl(c);

        assertTrue(url.contains("pubTime=1"), "今日活跃应映射成 pubTime=1: " + url);
        assertTrue(url.contains("workYearCode=1%243"), url);
        assertTrue(url.contains("eduLevel=040%2C050"), url);
        // 100-299人 猎聘没有这个档位，被跳过；剩下两项照常下发
        assertTrue(url.contains("compScale=010%2C030"), url);
        assertTrue(url.endsWith("currentPage=0"), url);
    }

    @Test
    @DisplayName("某一项全部取值无效时不下发该参数，其它条件不受影响")
    void allInvalidValuesDropTheParam() throws Exception {
        LiepinConfig c = new LiepinConfig();
        c.setCityCode(java.util.List.of("410"));
        c.setCompanySize("100-299人,300-499人");
        c.setActivity("今天聊过");

        String url = buildUrl(c);

        assertFalse(url.contains("compScale="), "全部无效时不应下发 compScale: " + url);
        assertFalse(url.contains("pubTime="), url);
        assertTrue(url.contains("city=410&dq=410"), url);
    }

    @Test
    @DisplayName("空配置也能拼出合法 URL")
    void emptyConfigStillValid() throws Exception {
        String url = buildUrl(new LiepinConfig());
        assertEquals("https://www.liepin.com/zhaopin/?currentPage=0", url);
    }
}
