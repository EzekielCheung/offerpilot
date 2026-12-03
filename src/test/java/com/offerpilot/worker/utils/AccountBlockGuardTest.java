package com.offerpilot.worker.utils;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 账号级封禁（403）的识别规则。
 *
 * <p>这组用例盯的是三件容易出错、出错后又不容易发现的事：</p>
 * <ul>
 *   <li><b>别把验证页当封禁</b>：验证页是可以过的，算成封禁会导致"人明明能过，
 *       任务却硬停并锁 8 小时"；</li>
 *   <li><b>别漏掉不带 403 字样的拦截页</b>：Boss 有些 403 只剩 {@code ?code=32}，
 *       只比路径会漏；</li>
 *   <li><b>解封时间解析</b>：站点写「将于 2026-12-01 16:59 恢复正常」，
 *       解析错了就会凭空多锁或少锁几个小时。</li>
 * </ul>
 */
class AccountBlockGuardTest {

    @Test
    @DisplayName("Boss 的 403 页面：路径、403.html、只剩 code=32 三种写法都要认")
    void bossBlockedUrls() {
        assertTrue(AccountBlockGuard.isBlockedUrl("boss",
                "https://www.zhipin.com/web/passport/zp/403.html?callbackUrl=x&code=32"));
        assertTrue(AccountBlockGuard.isBlockedUrl("boss",
                "https://www.zhipin.com/web/passport/zp/403.html"));
        assertTrue(AccountBlockGuard.isBlockedUrl("boss",
                "https://www.zhipin.com/web/passport/zp/deny?code=32"));
    }

    @Test
    @DisplayName("正常业务页不能被误判成封禁")
    void normalUrlsAreNotBlocked() {
        assertFalse(AccountBlockGuard.isBlockedUrl("boss",
                "https://www.zhipin.com/web/geek/job?query=Java&city=101020100"));
        assertFalse(AccountBlockGuard.isBlockedUrl("liepin",
                "https://www.liepin.com/zhaopin/?key=Agent&city=410"));
        assertFalse(AccountBlockGuard.isBlockedUrl("zhilian",
                "https://sou.zhaopin.com/?jl=530&kw=大模型"));
        // 岗位 id 里带 403 是常见的，不能因为路径片段就判成封禁
        assertFalse(AccountBlockGuard.isBlockedUrl("zhilian",
                "https://jobs.zhaopin.com/CC403123456J00000000000.htm"));
    }

    @Test
    @DisplayName("猎聘/智联的通用拦截路径要认，验证页要排除")
    void liepinAndZhilianBlocks() {
        assertTrue(AccountBlockGuard.isBlockedUrl("liepin",
                "https://www.liepin.com/403.html?from=search"));
        assertTrue(AccountBlockGuard.isBlockedUrl("zhilian",
                "https://sou.zhaopin.com/access-denied"));
        assertTrue(AccountBlockGuard.isBlockedUrl("zhilian",
                "https://www.zhaopin.com/forbidden"));

        // 验证页必须走人工等待，不能算封禁
        assertTrue(AccountBlockGuard.isVerifyUrl("https://safe.liepin.com/verify/index.html"));
        assertFalse(AccountBlockGuard.isBlockedUrl("liepin",
                "https://safe.liepin.com/verify/index.html"));
        assertTrue(AccountBlockGuard.isVerifyUrl("https://www.zhipin.com/web/passport/zp/verify.html"));
    }

    @Test
    @DisplayName("解封时间：容错全角冒号与年月日写法，过去时间不采信")
    void parseRestoreTime() {
        LocalDateTime future = LocalDateTime.now().plusDays(2).withSecond(0).withNano(0);
        String text = future.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));
        long expected = future.atZone(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli();

        // Boss 原文样式（半角冒号）
        assertEquals(expected, AccountBlockGuard.parseRestoreTimeFromText(
                "您的账户存在异常行为，已暂时被限制访问！\n将于 " + text + " 恢复正常"));

        // 全角冒号 + 中文年月日
        String cn = future.format(DateTimeFormatter.ofPattern("yyyy年M月d日 HH：mm"));
        assertEquals(expected, AccountBlockGuard.parseRestoreTimeFromText(
                "账号异常，将于" + cn + "解除限制"));

        // 过去的时间（页面残留）不采信，交给调用方回落默认冷却
        assertEquals(0L, AccountBlockGuard.parseRestoreTimeFromText(
                "将于 2020-01-01 08:00 恢复正常"));

        // 没有时间信息
        assertEquals(0L, AccountBlockGuard.parseRestoreTimeFromText("账号存在异常行为"));
        assertEquals(0L, AccountBlockGuard.parseRestoreTimeFromText(""));
        assertEquals(0L, AccountBlockGuard.parseRestoreTimeFromText(null));
    }

    @Test
    @DisplayName("异常信息里只留路径，不带查询串")
    void exceptionKeepsShortUrl() {
        AccountBlockedException ex = new AccountBlockedException("liepin",
                "https://www.liepin.com/403.html?token=secret&from=search");
        assertTrue(ex.getMessage().contains("www.liepin.com/403.html"));
        assertFalse(ex.getMessage().contains("token=secret"));
    }

    /** 造一张假页面：URL + 正文，用来验证「URL 没变、内容被换成拦截页」这条路径 */
    private static Page pageOf(String url, String bodyText) {
        Page page = mock(Page.class);
        Locator body = mock(Locator.class);
        when(page.isClosed()).thenReturn(false);
        when(page.url()).thenReturn(url);
        when(page.locator("body")).thenReturn(body);
        when(body.innerText(any(Locator.InnerTextOptions.class))).thenReturn(bodyText);
        return page;
    }

    @Test
    @DisplayName("URL 正常但正文换成了拦截页：靠正文关键词认出来")
    void blockedByBodyText() {
        Page page = pageOf("https://www.liepin.com/zhaopin/?key=Agent",
                "您的账户存在异常行为，已暂时被限制访问！\n将于 2099-01-01 08:00 恢复正常");
        assertTrue(AccountBlockGuard.isBlockedPage("liepin", page));
    }

    @Test
    @DisplayName("长正文不参与正文判定：岗位描述里出现「禁止访问」不能停掉整轮")
    void longBodyIsNotJudgedByText() {
        StringBuilder sb = new StringBuilder("岗位职责：负责公司系统的访问控制，禁止访问未授权资源。");
        while (sb.length() < 5000) {
            sb.append("熟悉分布式系统设计，具备良好的沟通能力。");
        }
        Page page = pageOf("https://www.zhaopin.com/job/CC123.htm", sb.toString());
        assertFalse(AccountBlockGuard.isBlockedPage("zhilian", page));
    }

    @Test
    @DisplayName("验证页即便文案里带「账号异常」也不能判成封禁")
    void verifyPageIsNotBlocked() {
        Page page = pageOf("https://safe.liepin.com/verify/index.html",
                "为保障账号安全，请完成验证（账号异常时需重新登录）");
        assertFalse(AccountBlockGuard.isBlockedPage("liepin", page));
    }
}
