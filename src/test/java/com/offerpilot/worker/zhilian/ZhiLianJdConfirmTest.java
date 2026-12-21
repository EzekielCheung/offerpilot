package com.offerpilot.worker.zhilian;

import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 智联泛技术岗 JD 二次确认（2026-12-17 校准）。
 *
 * <p>盯两件事：
 * <ul>
 *   <li>详情区选择器只认正文节点，按优先级取第一个非空；绝不再回退到包含左侧岗位列表的
 *       {@code .jobs-split-page} 大容器；</li>
 *   <li>读不到 JD 正文、或正文没有 AI 信号，都要跳过 —— 空正文不再默认放行。</li>
 * </ul>
 */
class ZhiLianJdConfirmTest {

    private Page mockPage(Map<String, String> selectorText) {
        Page page = mock(Page.class);
        Map<String, Locator> locators = new HashMap<>();
        when(page.locator(anyString())).thenAnswer(inv -> {
            String sel = inv.getArgument(0);
            return locators.computeIfAbsent(sel, k -> mockLocator(selectorText.get(k)));
        });
        return page;
    }

    private Locator mockLocator(String text) {
        Locator locator = mock(Locator.class);
        when(locator.first()).thenReturn(locator);
        if (text == null) {
            when(locator.count()).thenReturn(0);
            when(locator.innerText()).thenReturn("");
        } else {
            when(locator.count()).thenReturn(1);
            when(locator.innerText()).thenReturn(text);
        }
        return locator;
    }

    @Test
    @DisplayName("按优先级取第一个非空正文节点")
    void readsFirstNonEmptySelectorInOrder() {
        // 首选节点命中
        Page p1 = mockPage(Map.of(".job-description__content", "岗位职责：负责大模型应用开发"));
        assertEquals("岗位职责：负责大模型应用开发", ZhiLian.readJobDescriptionFrom(p1));

        // 首选缺失，第二个节点命中
        Page p2 = mockPage(Map.of(".job-description", "大模型应用开发"));
        assertEquals("大模型应用开发", ZhiLian.readJobDescriptionFrom(p2));

        // 前两个缺失，第三个节点命中
        Page p3 = mockPage(Map.of(".job-detail-card__body", "Agent 平台开发"));
        assertEquals("Agent 平台开发", ZhiLian.readJobDescriptionFrom(p3));
    }

    @Test
    @DisplayName("候选全部读不到时返回空串，且绝不读取 .jobs-split-page 大容器")
    void allEmptyReturnsEmptyAndNeverReadsWholePageContainer() {
        Page page = mockPage(Map.of());

        String text = ZhiLian.readJobDescriptionFrom(page);

        assertEquals("", text);
        verify(page, never()).locator(".jobs-split-page");
        assertFalse(ZhiLian.JD_CONTENT_SELECTORS.contains(".jobs-split-page"));
        // 旧版早已不存在的选择器也不应留在候选里
        assertFalse(ZhiLian.JD_CONTENT_SELECTORS.contains(".job-detail-summary__content"));
        assertTrue(ZhiLian.JD_CONTENT_SELECTORS.contains(".job-description__content"));
    }

    @Test
    @DisplayName("空正文不再默认放行：null / 空白 / 无 AI 信号都跳过，有 AI 信号才通过")
    void emptyOrNonAiJdIsSkipped() {
        assertEquals("JD正文读取失败", ZhiLian.jdConfirmSkipReason(null));
        assertEquals("JD正文读取失败", ZhiLian.jdConfirmSkipReason(""));
        assertEquals("JD正文读取失败", ZhiLian.jdConfirmSkipReason("   "));
        assertEquals("JD无AI信号",
                ZhiLian.jdConfirmSkipReason("岗位职责：负责公司ERP系统的日常维护与二次开发"));
        assertNull(ZhiLian.jdConfirmSkipReason("岗位职责：负责大模型应用与 Agent 平台开发"));
        assertNull(ZhiLian.jdConfirmSkipReason("参与 RAG 知识库与智能体工作流建设"));
    }

    @Test
    @DisplayName("弱词降噪：JD 只出现「知识库」或「人工智能等相关专业」不再算 AI 信号")
    void weakWordsAloneNoLongerPassJdConfirm() {
        // 12-18 实测误放行：功能安全开发工程师 JD 只有「沉淀功能安全知识库」
        assertEquals("JD无AI信号", ZhiLian.jdConfirmSkipReason(
                "负责智能底盘转向系统功能安全全生命周期管理，满足ISO26262；沉淀功能安全知识库、规范，对内对外培训赋能"));
        // 12-18 实测误放行：slam算法工程师 JD 只在任职要求写了「人工智能等相关专业」
        assertEquals("JD无AI信号", ZhiLian.jdConfirmSkipReason(
                "负责基于激光雷达、视觉、多传感器融合的SLAM算法开发；任职要求：计算机、电子、自动化、人工智能等相关专业"));
        // 真正的 LLM/RAG 岗位仍能命中强词
        assertNull(ZhiLian.jdConfirmSkipReason(
                "负责基于大模型的知识库问答系统建设，使用 LangChain 与 RAG 检索增强"));
    }
}
