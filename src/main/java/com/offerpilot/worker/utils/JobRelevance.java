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
     * JD 二次确认的入口排除词（2026-12-17 新增）：明显不对口的职能/方向。
     *
     * <p><b>为什么需要单独一份词表：</b>智联的「泛技术岗 JD 二次确认」是唯一会绕过标题方向
     * 白名单的入口 —— 标题只要含「开发工程师 / 算法工程师 / python / 智能化工程师 / 技术专员」
     * 就能被放进去读 JD，再由 JD 文本决定投不投。实测 12-17 当天智联投出的 21 个岗位里
     * 17 个走的是这条路，包括「NC开发工程师」「后端开发工程师(信创适配方向)」「WMS开发工程师」
     * 「安卓开发工程师」「CATIA二次开发工程师」「视觉算法工程师」「数据开发工程师」等，
     * 而 JD 读取为空时又按"读不到就放行"兜底，等于泛岗位词成了万能通行证。</p>
     *
     * <p>这里在 {@link #needsAiContext} 的第一道就按"方向/职能不对口"直接返回 false：
     * 这些标题不再进入 JD 确认，仍由方向闸门按「岗位标题未命中投递方向」跳过。</p>
     *
     * <p>与 {@link #NON_PYTHON_LANG} 的区别：那边按"语言不对口"排，这边按"方向/职能不对口"排；
     * 两份词表有少量重叠（如 前端 / 嵌入式）是有意的，改任一份都不会让对应岗位漏进 JD 确认。</p>
     */
    private static final List<String> JD_CONFIRM_EXCLUDE_TITLE = List.of(
            // 端/平台方向
            "安卓", "后端", "服务端", "web", "前端", "小程序", "客户端", "桌面",
            // 国产化/信创适配类（多为操作系统/中间件迁移，不是 LLM 应用开发）
            "信创",
            // 运维 / 数据 / 实施支持类
            "运维", "devops", "数据", "测试", "实施", "技术支持", "售后", "售前",
            // 企业软件 / 工业软件 / 信息化
            "catia", "nc", "erp", "eap", "wms", "plm", "pdm", "mes", "sap", "oa",
            // 视觉 / 智驾 / 机器人等算法细分方向
            "视觉", "图像", "智驾", "自动驾驶", "机器人",
            // 2026-12-21 补：JD 确认实测误放行的算法细分方向
            // （功能安全靠 JD「知识库」放行，SLAM 靠「人工智能等相关专业」放行）
            "slam", "导航", "感知", "功能安全", "边缘智能", "边缘计算",
            // 硬件 / 嵌入式
            "嵌入式", "单片机", "mcu", "驱动", "硬件"
    );

    /**
     * JD 二次确认用的强 AI 信号词：标题里出现这些词就直接放行，不必读 JD。
     *
     * <p>刻意不包含「算法」「全栈」「推理」「部署」这类泛工程词 —— 那正是要靠 JD 区分的。
     * 也不包含裸 "ai"，避免「AI应用专员」靠两个字母绕过 JD 确认。</p>
     *
     * <p>2026-12-21 降噪：移除「知识库」「人工智能」两个弱词 ——
     * 实测「功能安全开发工程师」JD 里只有"沉淀功能安全知识库"命中「知识库」、
     * 「slam算法工程师」JD 里只有"计算机、电子、自动化、人工智能等相关专业"命中「人工智能」，
     * 但两者都不是大模型/Agent 开发岗。真做 LLM/RAG 的 JD 一般都会同时出现
     * 大模型/LLM/Agent/RAG/向量/微调/提示词等强词，去掉这两个弱词不会漏掉对口岗。</p>
     */
    private static final List<String> STRONG_AI = List.of(
            "大模型", "llm", "大语言", "agent", "智能体", "rag", "检索增强",
            "向量", "微调", "提示词", "prompt", "多模态", "生成式",
            "aigc", "ai应用", "ai开发", "ai工程师", "ai engineer",
            "llmops", "mcp", "langchain", "dify"
    );

    /**
     * 方向白名单前的角色/职能排除词（2026-12-21 新增）。
     *
     * <p><b>为什么需要：</b>方向白名单只判断标题里有没有方向词，不管岗位角色 ——
     * 12-18 的投递里「AI产品经理」「Z平面设计师AI应用能力强」「急招Ai主播（智能体教学）」
     * 「融资经理（智能体方向）」「AI智能体项目负责人」「AI Agent开发总助」「测试工程师（大模型方向）」
     * 都因为标题含「AI应用 / 智能体 / Agent / 大模型」被直接放行。
     * 这些角色词不拦，白名单等于只挡没蹭到关键词的岗位。</p>
     *
     * <p>命中后返回「岗位方向无关【角色】」类原因，这个原因<b>不在</b>
     * {@link #shouldExemptForJdConfirm} 的豁免清单里，所以智联的 JD 二次确认也不会把它救回来。</p>
     */
    private static final List<String> ROLE_EXCLUDE_TITLE = List.of(
            // 产品 / 管理 / 项目负责
            "产品", "经理", "总监", "主管", "总助", "助理", "负责人", "组长",
            // 非开发职能
            "设计师", "美工", "主播", "讲师", "教师", "训练师",
            "融资", "销售", "运营", "测试", "分析师", "顾问", "客服", "编辑",
            // 合作 / 渠道类
            "合伙人", "代理商", "招商"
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
        String t = normalize(jobTitle);

        // 2026-12-21 补：方向白名单前先拦非开发角色（产品/经理/设计师/主播/合伙人/测试/总助…）。
        // 只看标题有没有方向词会把「AI产品经理」「急招Ai主播（智能体教学）」一并放行。
        String role = firstHit(t, ROLE_EXCLUDE_TITLE);
        if (role != null) {
            return "岗位方向无关【角色：" + role + "】";
        }

        // 2026-12-21 补：用户只会 Python，标题明确写了其他语言的岗位，即使蹭到方向词也不投
        // （例如 Boss 12-18 投出的「java开发（AI智能体开发）需要现场面试」）。
        // 之前 NON_PYTHON_LANG 只在 needsAiContext 里判，白名单直通的岗位绕过了这道检查。
        String lang = firstHitToken(t, NON_PYTHON_LANG);
        if (lang != null) {
            return "岗位需非 Python 语言【" + lang + "】";
        }

        // 方向词同样做去空白 + 小写归一化：「AI 应用工程师」里的 "ai 应用" 要能匹配配置里的 "AI应用"
        for (String d : directions) {
            if (d == null || d.isBlank()) {
                continue;
            }
            String nd = normalize(d);
            if (!nd.isEmpty() && t.contains(nd)) {
                return null;
            }
        }
        return "岗位标题未命中投递方向";
    }


    /**
     * 标题是否需要读 JD 正文二次确认（2026-12-04）。
     *
     * <p>2026-12-17 收紧入口：标题明确写了非 Python 语言（NON_PYTHON_LANG）或明显不对口的
     * 职能/方向（JD_CONFIRM_EXCLUDE_TITLE：安卓/web/运维/数据/测试/CATIA/NC/ERP/EAP/WMS/
     * 视觉/图像/嵌入式等）时，即使含泛岗位词也不进 JD 确认，交回方向闸门按原跳过原因拦掉。</p>
     *
     * @return true 表示标题命中泛岗位词（python/开发工程师/智能化工程师/算法工程师/技术专员）
     *         且不属于上面的排除范围，调用方必须打开 JD 再判一次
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
        // 2026-12-17：明显不对口的职能/方向（安卓/web/运维/数据/CATIA/NC/ERP/EAP/WMS/
        // 视觉/图像/嵌入式等）同样不给 JD 确认机会 —— 否则「XX开发工程师」这类泛岗位词
        // 会把它们放进 JD 确认，而 JD 读不到正文时又会放行，等于绕过了方向白名单。
        if (containsAnyToken(t, JD_CONFIRM_EXCLUDE_TITLE)) {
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
        return firstHit(text, words) != null;
    }

    /** 返回文本命中的第一个词（调用方已把文本归一化），未命中返回 null */
    private static String firstHit(String text, List<String> words) {
        for (String w : words) {
            if (w != null && !w.isEmpty() && text.contains(w)) {
                return w;
            }
        }
        return null;
    }

    /** 同 {@link #firstHitToken}，返回命中的词；未命中返回 null */
    private static String firstHitToken(String text, List<String> words) {
        for (String w : words) {
            if (w == null || w.isEmpty()) {
                continue;
            }
            if (!isAsciiToken(w)) {
                if (text.contains(w)) {
                    return w;
                }
                continue;
            }
            int from = 0;
            while (true) {
                int idx = text.indexOf(w, from);
                if (idx < 0) {
                    break;
                }
                int end = idx + w.length();
                boolean leftOk = idx == 0 || !isAsciiLetter(text.charAt(idx - 1));
                boolean rightOk = end >= text.length() || !isAsciiLetter(text.charAt(end));
                if (leftOk && rightOk) {
                    return w;
                }
                from = idx + 1;
            }
        }
        return null;
    }

    /**
     * 命中词库中任意一个词，但纯 ASCII 词要求左右不能紧挨着英文字母（调用方已把文本归一化）。
     *
     * <p>用于排除词表里的短英文缩写（nc / oa / mes / web 等）：标题里中文和英文常常直接
     * 连写（如「NC开发工程师」归一化成「nc开发工程师」），普通 contains 够用，但会把
     * advance / roadmap / times 这类普通单词里的字母片段误当成缩写命中。要求左右不是
     * 英文字母后，「nc开发工程师」「OA系统」「web3开发」仍能命中，而无关单词不会误伤。</p>
     */
    private static boolean containsAnyToken(String text, List<String> words) {
        return firstHitToken(text, words) != null;
    }

    private static boolean isAsciiToken(String w) {
        for (int i = 0; i < w.length(); i++) {
            char c = w.charAt(i);
            if (!(c >= 'a' && c <= 'z') && !(c >= '0' && c <= '9')) {
                return false;
            }
        }
        return true;
    }

    private static boolean isAsciiLetter(char c) {
        return c >= 'a' && c <= 'z';
    }
}
