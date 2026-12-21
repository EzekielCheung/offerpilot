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
                "技术专员（售前）",
                // 2026-12-21 新增：JD 确认实测误放行的算法细分方向
                "功能安全开发工程师",
                "slam算法工程师",
                "智能感知算法工程师",
                "人工智能导航算法工程师",
                "算法工程师（边缘智能方向）"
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

    // ===================== 2026-12-21：角色排除 + 非 Python 语言 + 空白归一化 =====================

    @Test
    @DisplayName("方向词命中但岗位角色不对口：产品/经理/设计师/主播/合伙人/测试/总助等一律拦掉")
    void roleTitlesAreBlockedEvenIfDirectionWordMatches() {
        String[] titles = {
                "AI应用经理",
                "AI产品经理（企业AI应用方向）8-1.2W",
                "AI产品经理（智能体方向）-长春",
                "AI应用产品经理",
                "Z平面设计师AI应用能力强6000+社保+提成",
                "AI应用落地经理【电商】",
                "高薪诚聘AI Agent产品经理FDE合伙人",
                "产品经理（AI智能体）",
                "软件产品-AI agent工程师-智能体-杭州",
                "AI智能体项目负责人",
                "融资经理（智能体方向）",
                "Ai智能体城市合伙人",
                "急招Ai主播（智能体教学/知识付费等）",
                "AI Agent开发总助",
                "测试工程师（大模型方向）",
                "业务数据分析师（AI应用方向）​",
                "python开发组长"
        };
        for (String title : titles) {
            String reason = JobRelevance.directionSkipReason(title, DEFAULT_DIRECTIONS);
            assertTrue(reason != null && reason.startsWith("岗位方向无关【角色："), "应被角色词拦截: " + title + " -> " + reason);
        }
        // 角色排除出的原因不在 JD 确认豁免清单里，智联也不会把它救回来
        assertFalse(JobRelevance.shouldExemptForJdConfirm("岗位方向无关【角色：产品】"));
    }

    @Test
    @DisplayName("方向词命中但标题明确写了非 Python 语言：照样拦掉（java 开发 AI 岗位也不投）")
    void nonPythonLanguageTitlesAreBlockedEvenIfDirectionWordMatches() {
        assertTrue(JobRelevance.directionSkipReason("java开发（AI智能体开发）需要现场面试", DEFAULT_DIRECTIONS)
                .startsWith("岗位需非 Python 语言【java】"));
        assertTrue(JobRelevance.directionSkipReason("AI应用工程师（Java）", DEFAULT_DIRECTIONS)
                .startsWith("岗位需非 Python 语言"));
        assertTrue(JobRelevance.directionSkipReason("大模型平台开发（C++）", DEFAULT_DIRECTIONS)
                .startsWith("岗位需非 Python 语言"));
        assertTrue(JobRelevance.directionSkipReason("AI应用前端开发工程师", DEFAULT_DIRECTIONS)
                .startsWith("岗位需非 Python 语言"));
        // 正常 Python/Agent 岗不受影响
        assertNull(JobRelevance.directionSkipReason("AI Agent开发工程师", DEFAULT_DIRECTIONS));
        assertNull(JobRelevance.directionSkipReason("Python大模型应用开发", DEFAULT_DIRECTIONS));
    }

    @Test
    @DisplayName("方向词匹配做去空白归一化：AI 应用 / AI 开发 这类带空格标题不再被误杀")
    void directionGateIgnoresWhitespace() {
        assertNull(JobRelevance.directionSkipReason("AI 应用工程师", DEFAULT_DIRECTIONS));
        assertNull(JobRelevance.directionSkipReason("AI 应用算法工程师（短剧生产工具方向）", DEFAULT_DIRECTIONS));
        assertNull(JobRelevance.directionSkipReason("AI 应用解决方案工程师(J10387)", DEFAULT_DIRECTIONS));
        assertNull(JobRelevance.directionSkipReason("AI Agent 应用开发工程师（LLM+数据中台）", DEFAULT_DIRECTIONS));
        // 归一化不能让非开发角色混进来
        assertTrue(JobRelevance.directionSkipReason("AI 产品经理", DEFAULT_DIRECTIONS).startsWith("岗位方向无关【角色："));
        // 带空格的类型词也要命中
        assertNull(JobRelevance.directionSkipReason("工程师（AI 应用）", List.of("AI 应用")));
    }
}
