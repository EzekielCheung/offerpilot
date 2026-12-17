package com.offerpilot.worker.utils;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 方向闸门与 JD 二次确认入口的判定规则（2026-12-17）。
 *
 * <p>重点盯两件事：
 * <ul>
 *   <li>智联的泛技术岗 JD 确认入口不能被「XX开发工程师 / XX算法工程师」这类标题绕过 ——
 *       明显不对口的职能词（安卓/web/运维/数据/CATIA/NC/ERP/EAP/WMS/视觉/图像/嵌入式等）
 *       必须在 {@link JobRelevance#needsAiContext(String)} 就返回 false；</li>
 *   <li>排除词的 ASCII 缩写（nc/oa/mes 等）不能误伤普通英文单词（advance / roadmap / times）。</li>
 * </ul>
 */
class JobRelevanceTest {

    private static final List<String> DEFAULT_DIRECTIONS =
            List.of("Agent", "智能体", "大模型", "LLM", "RAG", "AI应用");

    // ===================== needsAiContext：排除明显不对口的标题 =====================

    @Test
    @DisplayName("智联泄漏样本：含泛岗位词但方向明显不对口，一律不进 JD 确认")
    void offTargetTitlesDoNotEnterJdConfirm() {
        String[] titles = {
                "NC开发工程师",
                "后端开发工程师(信创适配方向)",
                "WMS开发工程师",
                "安卓开发工程师",
                "CATIA二次开发工程师-9411",
                "视觉算法工程师",
                "图像算法工程师",
                "数据开发工程师",
                "devops运维开发工程师",
                "web开发工程师",
                "ERP开发工程师",
                "EAP开发工程师",
                "java后端工程师",
                "测试开发工程师",
                "嵌入式开发工程师",
                "机器人算法工程师",
                "自动驾驶应用算法工程师",
                "OA系统开发工程师",
                "PLM开发工程师",
                "MES开发工程师",
                "单片机开发工程师",
                "硬件开发工程师",
                "Python实施工程师",
                "技术专员（售前）"
        };
        for (String title : titles) {
            assertFalse(JobRelevance.needsAiContext(title),
                    "不应进入 JD 确认: " + title);
        }
    }

    @Test
    @DisplayName("真泛技术岗仍保留 JD 确认机会")
    void genericTitlesStillEnterJdConfirm() {
        String[] titles = {
                "开发工程师",
                "软件开发工程师",
                "算法工程师",
                "python开发工程师",
                "智能化工程师",
                "技术专员",
                "AI人工智能技术专员"
        };
        for (String title : titles) {
            assertTrue(JobRelevance.needsAiContext(title),
                    "应进入 JD 确认: " + title);
        }
    }

    @Test
    @DisplayName("空标题 / 不含泛岗位词的标题无需 JD 确认")
    void blankOrExplicitTitlesDoNotNeedConfirm() {
        assertFalse(JobRelevance.needsAiContext(null));
        assertFalse(JobRelevance.needsAiContext("   "));
        assertFalse(JobRelevance.needsAiContext("大模型应用工程师"));
        assertFalse(JobRelevance.needsAiContext("Agent研发工程师"));
    }

    @Test
    @DisplayName("ASCII 缩写按词边界匹配：普通英文单词里的字母片段不算命中")
    void asciiShortTokensRespectWordBoundary() {
        // advanced 含 "nc" 但后面紧挨字母 e，不应当作 NC
        assertTrue(JobRelevance.needsAiContext("Advanced开发工程师"));
        // roadmap 含 "oa" 但后面紧挨字母 d
        assertTrue(JobRelevance.needsAiContext("Roadmap开发工程师"));
        // times 含 "mes" 但后面紧挨字母 s
        assertTrue(JobRelevance.needsAiContext("Times算法工程师"));
        // 真正独立的缩写仍能命中（中文/数字/空白作为边界）
        assertFalse(JobRelevance.needsAiContext("NC 开发工程师"));
        assertFalse(JobRelevance.needsAiContext("Web3开发工程师"));
        assertFalse(JobRelevance.needsAiContext("ERP系统开发工程师"));
    }

    // ===================== directionSkipReason：白名单判定保持原样 =====================

    @Test
    @DisplayName("方向词白名单：未命中即跳过；命中或方向词为空即放行")
    void directionGate() {
        assertEquals("岗位标题未命中投递方向",
                JobRelevance.directionSkipReason("NC开发工程师", DEFAULT_DIRECTIONS));
        assertEquals("岗位标题未命中投递方向",
                JobRelevance.directionSkipReason("后端开发工程师(信创适配方向)", DEFAULT_DIRECTIONS));
        assertNull(JobRelevance.directionSkipReason("Agent开发工程师", DEFAULT_DIRECTIONS));
        assertNull(JobRelevance.directionSkipReason("大模型应用开发", DEFAULT_DIRECTIONS));
        assertNull(JobRelevance.directionSkipReason("NC开发工程师", List.of()));
        assertNull(JobRelevance.directionSkipReason("", DEFAULT_DIRECTIONS));
    }
}
