package com.offerpilot.worker.boss;

import com.offerpilot.application.service.BossService;
import com.offerpilot.worker.utils.Job;
import com.offerpilot.worker.utils.PlaywrightUtil;
import com.microsoft.playwright.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BossRepeatChatTest {
    /**
     * @param expected 本次是否算"成功建立沟通"（返回值）
     * @param sendsMessage 是否真的填入并发送文案
     *
     * <p>最后一行是 2026-12-06 的新策略：允许重复沟通但没配跟进文案时，
     * 仍然建立沟通、只是不发消息，不再像以前那样把岗位整条跳过。</p>
     */
    @ParameterizedTest
    @CsvSource({"立即沟通,false,true,false,true", "立即沟通,true,true,false,true", "继续沟通,false,false,false,false",
            "继续沟通,true,true,false,true", "立即沟通,,true,false,true", "继续沟通,,false,false,false",
            "已关闭,true,false,false,false", "继续沟通,true,true,true,false"})
    void sendsOnlyWhenButtonAndSwitchAllow(String text, Boolean enabled, boolean expected,
                                           boolean emptyMessages, boolean sendsMessage) throws Exception {
        BossService service = mock(BossService.class);
        // Boss 现在有三个构造参数：bossService / cursorService / playwrightManager，
        // 本用例只走沟通分支，后两个用不到。
        Boss boss = new Boss(service, null, null);
        BossConfig config = new BossConfig();
        config.setAllowRepeatChat(enabled);
        config.setSayHi("您好，希望进一步沟通。");
        config.setRepeatChatMessages(emptyMessages ? " \n\t" : "\n  自定义跟进消息  \n\n");
        boss.setConfig(config);
        Page listing = mock(Page.class);
        Page detail = mock(Page.class);
        BrowserContext context = mock(BrowserContext.class);
        Locator more = mock(Locator.class);
        Locator button = mock(Locator.class);
        Locator input = mock(Locator.class);
        Locator send = mock(Locator.class);
        when(listing.locator(anyString())).thenReturn(more);
        when(more.count()).thenReturn(1);
        when(more.first()).thenReturn(more);
        when(more.getAttribute("href")).thenReturn("/job_detail/test.html");
        when(listing.context()).thenReturn(context);
        when(context.newPage()).thenReturn(detail);
        when(detail.locator("a.btn-startchat, a.op-btn-chat")).thenReturn(button);
        when(button.count()).thenReturn(1);
        when(button.first()).thenReturn(button);
        when(button.textContent()).thenReturn(text);
        when(detail.locator("div#chat-input.chat-input[contenteditable='true'], textarea.input-area")).thenReturn(input);
        when(input.count()).thenReturn(1);
        when(input.first()).thenReturn(input);
        when(input.isVisible()).thenReturn(true);
        when(input.evaluate(anyString())).thenReturn("textarea");
        when(detail.locator("div.send-message, button[type='send'].btn-send, button.btn-send")).thenReturn(send);
        when(send.count()).thenReturn(1);
        when(send.first()).thenReturn(send);
        boss.setPage(listing);
        var submission = Boss.class.getDeclaredMethod("resumeSubmission", String.class, Job.class);
        submission.setAccessible(true);
        Job job = new Job();
        if ("继续沟通".equals(text)) job.setJobInfo("已有会话不会调用AI重新分析此JD");
        try (var ignored = mockStatic(PlaywrightUtil.class);
             var navigators = mockConstruction(BossChatNavigator.class, (navigator, construction) -> {
                 when(navigator.open(any(), anyBoolean(), anyBoolean(), any(), anyLong())).thenAnswer(invocation -> {
                     button.click();
                     // 2026-12-06 起 open() 返回 OpenResult（聊天页 + 结果语义 + 证据），
                     // 不再是裸的 Chat。这里模拟"点击成功且进入聊天页"。
                     return new BossChatNavigator.OpenResult(
                             new BossChatNavigator.Chat(detail, input, "继续沟通".equals(text)),
                             BossChatNavigator.Outcome.SENT,
                             "测试桩：已进入聊天页");
                 });
             })) {
            assertEquals(expected, submission.invoke(boss, "Java", job));
        }
        // 沟通入口只要真正点了就算建立沟通（即使不发文案，见最后一行用例）
        verify(button, times(expected ? 1 : 0)).click();
        verify(input, times(sendsMessage ? 1 : 0)).fill("继续沟通".equals(text) ? "自定义跟进消息" : config.getSayHi());
        // 发送按钮现在显式带超时（ClickOptions），防止默认 30 秒空等
        verify(send, times(sendsMessage ? 1 : 0)).click(any(Locator.ClickOptions.class));
        verify(detail).close();
    }

    @Test
    void selectsOnlyNonBlankLinesAndKeepsUserText() {
        BossConfig config = new BossConfig();
        config.setRepeatChatMessages("\r\n 第一条 \r\n\t\r\n第二条？\r\n");
        for (int i = 0; i < 100; i++) {
            assertTrue(java.util.Set.of("第一条", "第二条？").contains(config.randomRepeatChatMessage()));
        }
        config.setRepeatChatMessages(" \n\t\r\n");
        assertNull(config.randomRepeatChatMessage());
        config.setRepeatChatMessages(null);
        assertNull(config.randomRepeatChatMessage());
    }

    @Test
    void includesSixDefaultFollowUpMessages() {
        BossConfig config = new BossConfig();
        assertEquals(6, config.getRepeatChatMessages().lines().count());
        assertTrue(config.getRepeatChatMessages().contains("请问贵公司还招人吗？"));
    }
}
