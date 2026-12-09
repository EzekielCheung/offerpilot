package com.offerpilot.worker.utils;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 岗位相关性闸门：把"标题里蹭了关键词、但根本不是大模型/Agent 开发"的岗位挡在投递之前。
 *
 * <p>背景：三个平台的筛选原来只有"黑名单包含匹配"，等价于"标题里有『大模型』就投"，
 * 于是搜出来的 大模型销售 / 大模型评测 / 大模型视频标注 / AI产品经理 / 景观设计师（热门职位流混入）
 * 全被投了一遍。黑名单永远穷举不完，必须换成"双向判定"：
 * <ol>
 *   <li>先看硬排除词：销售、外包、标注、产品、运营、机器人、视觉…… 命中就判无关，无可挽回；</li>
 *   <li>再看软排除词：交付、评估、自动化、工业、建筑、视频、数据、测试、前端、运维、设计……
 *       这类词本身既可能是"真无关"，也可能只是描述了**场景或附带职责** ——
 *       只有当标题同时命中"强大模型信号 + 开发角色"时才放行，否则判无关；</li>
 *   <li>最后看方向词：标题必须命中至少一个技术方向词，否则判无关。</li>
 * </ol>
 *
 * <p><b>为什么要分两档（2026-11-27 引入）</b>：单档判定在真实日志里造成了大量误杀 ——
 * 「Agent 系统研发和评估工程师」被"评估"挡住、「工业 AI Agent 落地工程师」被"工业"挡住、
 * 「Go Agent Runtime 后端工程师（AI 视频）」被"视频"挡住。这些岗位的技术栈和投递方向
 * 完全一致，只是标题里多了一个场景词。分成两档之后，这类误杀由"方向 + 开发角色"
 * 这个共存条件来救回。</p>
 *
 * <p><b>FDE 单独说明（2026-11-27 按用户要求硬排除）</b>：FDE（Forward Deployed Engineer，
 * 前沿/前线部署工程师）在 11-27 早些时候一度被当作"该投的岗"处理，给了软排除的"交付"
 * 一个后门。用户随后明确不投 FDE 方向，于是反过来改成硬排除，并补齐
 * 「前沿部署」「前线部署」这两种只写中文、不带 FDE 字样的写法。</p>
 *
 * <p>两个词库都写在代码里，是为了让"投递精度"成为默认行为，不依赖用户在三个平台各配一遍黑名单；
 * 用户配置的黑名单仍然生效，且在硬排除词之前判断。
 */
public final class JobRelevance {

    private JobRelevance() {
    }





    /**
     * 需要打开 JD 正文二次确认的"泛岗位标题词"（2026-12-04）。
     *
     * <p>为什么需要：这些标题本身看不出是不是 AI 岗 —— 「开发工程师」可能是传统后端，
     * 也可能是 AI 应用开发；「算法工程师」可能是推荐算法，也可能是大模型算法。
     * 只在标题层判定必然两头不讨好：要么把传统岗全放进来，要么把正经 AI 岗误杀。
     * 命中本词表且标题没有明确 AI 信号时，交给调用方读 JD 正文再定。</p>
     *
     * <p>按用户要求纳入：python（只会 Python）、开发工程师、智能化工程师、
     * 算法工程师、技术专员。注意「算法」在 TECH 里会让「算法工程师」直接放行，
     * 所以这里显式覆盖 —— 算法工程师必须走 JD 确认。</p>
     */
    private static final List<String> JD_CONFIRM_TITLE = List.of(
            "python", "开发工程师", "智能化工程师", "算法工程师", "技术专员"
    );

    /** 明确写了非 Python 语言的岗位（用户只会 Python，这类岗不进 JD 确认） */
    private static final List<String> NON_PYTHON_LANG = List.of(
            "java", "golang", "go开发", "c++", "c#", ".net", "php", "ruby", "rust",
            "scala", "kotlin", "swift", "ios", "android", "鸿蒙", "flutter", "vue",
            "前端", "嵌入式", "qt", "plc"
    );

    /**
     * JD 二次确认用的强 AI 信号词：标题里出现这些词就直接放行，不必读 JD。
     *
     * <p>刻意不包含「算法」「全栈」「推理」「部署」这类泛工程词 —— 那正是要靠 JD 区分的。
     * 也不包含裸 "ai"，避免「AI应用专员」靠两个字母绕过 JD 确认。</p>
     */
    private static final List<String> STRONG_AI = List.of(
            "大模型", "llm", "大语言", "agent", "智能体", "rag", "检索增强",
            "知识库", "向量", "微调", "提示词", "prompt", "多模态", "生成式",
            "aigc", "人工智能", "ai应用", "ai开发", "ai工程师", "ai engineer",
            "llmops", "mcp", "langchain", "dify"
    );





    /**
     * 只判"自定义方向排除词"（2026-12-09 新增）。
     *
     * <p>内置词库已经覆盖了销售/外包/产品经理/测试/机器人等大类，但用户可能还有
     * 自己特别不想投的方向（如某个细分行业词）。这些词放在本地判定配置里，
     * 命中即跳过，与内置规则的判定顺序无关——先过自定义，再过内置。</p>
     *
     * @param jobTitle     岗位标题
     * @param extraExclude 自定义排除词（已拆分好的列表，可为 null）
     * @return null 表示通过；否则返回跳过原因
     */
    /**
     * 投递方向白名单判定（2026-12-09 语义调整）。
     *
     * <p><b>方向闸门从"排除"改成"投递方向"</b>：岗位标题必须命中配置里的方向词之一才对口。
     * 排除类需求（不投外包、不投某公司）交给黑名单，不再依赖内置 EXCLUDE 词表——
     * 内置词表的问题是按"像什么"猜，而真实岗位标题千变万化，误杀和漏放都难以收敛。</p>
     *
     * @param directions 允许的方向词（如 Agent / 大模型 / RAG）；为空表示不限方向
     * @return 跳过原因，通过返回 null
     */
    public static String directionSkipReason(String jobTitle, List<String> directions) {
        if (directions == null || directions.isEmpty()) {
            return null;
        }
        if (jobTitle == null || jobTitle.isBlank()) {
            // 标题读不到就放行：宁可交给后续环节（JD/黑名单）再判，也不在这里误杀
            return null;
        }
        String t = jobTitle.toLowerCase();
        for (String d : directions) {
            if (d == null || d.isBlank()) {
                continue;
            }
            if (t.contains(d.trim().toLowerCase())) {
                return null;
            }
        }
        return "岗位标题未命中投递方向";
    }


    /**
     * 标题是否需要读 JD 正文二次确认（2026-12-04）。
     *
     * @return true 表示标题命中泛岗位词（python/开发工程师/智能化工程师/算法工程师/技术专员）
     *         且自身没有明确 AI 信号，调用方必须打开 JD 再判一次
     */
    public static boolean needsAiContext(String jobTitle) {
        if (jobTitle == null || jobTitle.trim().isEmpty()) {
            return false;
        }
        String t = normalize(jobTitle);
        // 用户只会 Python：标题明确写了其他语言的岗，即使 JD 有 AI 信号也投不了，
        // 不给 JD 确认机会，直接维持原有判定。
        if (containsAny(t, NON_PYTHON_LANG)) {
            return false;
        }
        // 2026-12-04 修：只看有没有泛岗位词，不再用"标题自带 AI 信号"提前返回 false。
        // 反例「AI人工智能技术专员」：有"人工智能"、也有"技术专员"，若因 AI 信号返回 false，
        // 后面 skipReason 的"专员"硬排除会把它杀掉 —— AI 信号反而成了漏判的借口。
        // 正确做法：有泛岗位词就走 JD 确认，让 JD 决定是不是真 AI 岗；
        // 没有泛岗位词（如「大模型算法工程师」）标题信号足够，本来就能过闸，无需确认。
        return containsAny(t, JD_CONFIRM_TITLE);
    }

    /**
     * JD 正文里是否出现明确 AI 信号。
     *
     * <p>只认 STRONG_AI 那一组，理由同上：泛工程词（算法/全栈/后端）在 JD 里随处可见，
     * 拿来当信号等于不开闸门。调用方负责把 JD 文本归一化后传进来。</p>
     */
    public static boolean jdHasAiSignal(String jdText) {
        if (jdText == null || jdText.trim().isEmpty()) {
            return false;
        }
        return containsAny(normalize(jdText), STRONG_AI);
    }

    /**
     * JD 二次确认时，某个 skipReason 是否应该被豁免（2026-12-04 修）。
     *
     * <p>需要放行的两类：
     * <ol>
     *   <li>「岗位标题未命中大模型/Agent 技术方向」—— 这正是要靠 JD 重新判的那类岗；</li>
     *   <li>「岗位方向无关【专员】」—— 给"技术专员"开的路。</li>
     * </ol>
     * 其余硬排除（销售/外包/经理/测试/产品/机器人…）一律不豁免，保持原样拦死。
     */
    public static boolean shouldExemptForJdConfirm(String skipReason) {
        if (skipReason == null) {
            return false;
        }
        return "岗位标题未命中大模型/Agent 技术方向".equals(skipReason)
                // 2026-12-09 白名单口径的新文案：标题没命中投递方向，正是要靠 JD 重新判的那类
                || "岗位标题未命中投递方向".equals(skipReason)
                || "岗位方向无关【专员】".equals(skipReason);
    }

    /** 与 skipReason 内部一致的归一化：小写 + 压缩所有空白 */
    private static String normalize(String text) {
        return text.toLowerCase(Locale.ROOT).replaceAll("[\\s\\u00A0\\u3000]+", "");
    }

    /** 文本是否命中词库中任意一个词（调用方已把文本归一化） */
    private static boolean containsAny(String text, List<String> words) {
        for (String w : words) {
            if (text.contains(w)) {
                return true;
            }
        }
        return false;
    }
}
