package com.offerpilot.worker.service;

import java.util.Arrays;
import java.util.List;

/**
 * 「HR 回复里透露出拒绝」的判定规则，供各平台扫描 IM 会话时共用。
 *
 * <p>历史背景：Boss 的自动拉黑早就在 {@code Boss.updateBlacklistFromChats()} 里写了一套
 * 关键词判断，但那套逻辑埋在 Boss 的聊天列表遍历里，猎聘/智联要用就只能复制粘贴，
 * 于是两边干脆都没做。这里把它抽出来，各平台只管"怎么把会话读出来"，
 * "读出来的这句话算不算拒绝"统一走这里。
 *
 * <p>规则刻意保持宽松中的保守：宁可漏判（下轮还能继续观察到），
 * 也不要误判——一旦误拉黑，用户会永久错过一家其实还有戏的公司。
 */
public final class RejectPhrases {

    private RejectPhrases() {
    }

    /**
     * 命中即视为"对方在拒绝"。
     *
     * <p><b>2026-12-01 实测修正：不要用单字「不」。</b>
     * 最初照搬 Boss 的老规则，用「不 / 但 / 感谢 / 对不」这类极宽的单字做匹配，
     * 拿真实聊天记录一跑，4 条命中里 2 条是误判：
     * <ul>
     *   <li>「重点考察…对<b>不同</b>的型号GPU卡规格差异…」——这是岗位描述，被「不」和「对不」双命中；</li>
     *   <li>「<b>不</b>支持此消息查看，请登录猎聘APP查看消息内容！」——这是平台提示，根本不是 HR 说的话。</li>
     * </ul>
     * 误拉黑的代价是永久的：用户会再也看不到这家公司的岗位，而误判往往悄无声息。
     * 因此这里改成**成句的拒绝短语**，宁可漏判也不误伤。
     */
    private static final List<String> REJECT_TOKENS = Arrays.asList(
            // 明确的"不合适"类
            "不适合", "不合适", "不太适合", "不匹配", "不太匹配",
            "暂不考虑", "不考虑", "没有合适", "无合适",
            // 名额类
            "已招满", "招满", "已招到", "已找到", "名额已满", "职位已关闭",
            // 结束类
            "婉拒", "无法满足", "不通过", "未通过", "已结束", "沟通结束",
            // 客套拒绝（HR 用这些词时几乎只出现在拒绝场景）
            "抱歉", "很遗憾", "遗憾",
            "感谢您的关注", "感谢你的关注", "感谢关注", "感谢您的投递", "感谢你的投递",
            "祝你在", "祝您求职", "祝你求职", "祝早日", "祝你早日",
            "再接再厉", "希望下次", "后续有机会"
    );

    /**
     * 平台系统提示，不是 HR 的回复，绝不能拿来判断。
     *
     * <p>实测就踩过：「不支持此消息查看，请登录猎聘APP查看消息内容！」——
     * 这句话同时含「不」和「消息」，如果按关键词匹配会被当成拒绝，
     * 而它其实只是猎聘要求你去 App 里看消息。
     */
    private static final List<String> SYSTEM_MESSAGE_TOKENS = Arrays.asList(
            "请登录", "APP查看", "app查看", "此消息查看", "不支持此消息",
            "消息内容", "登录后查看", "前往APP", "前往App"
    );

    /**
     * 系统占位状态，不是真实对话内容。
     * 这些出现在"最后一条消息"里说明会话还没有实质内容，不能据此判断拒绝。
     *
     * <p>注意不要在这里放「已读/未读」：那是消息状态前缀，
     * 真实拒绝常常写成「[已读]抱歉，不太合适」。判定前会先把前缀剥掉，
     * 所以这里只管"整句就是占位语"的情况。
     */
    private static final List<String> PLACEHOLDER_TOKENS = Arrays.asList(
            "已发送附件简历", "已发送简历", "已投递",
            "这是我的简历", "向对方发送了简历"
    );

    /**
     * 反向词：出现这些说明不是拒绝。
     *
     * <p>原 Boss 实现里有这层排除（不是为了「不是/不生」），保留并补充：
     * 像「不知道」「不过」「不确定」里都含「不」，但与拒绝无关。
     */
    private static final List<String> NOT_REJECT_TOKENS = Arrays.asList(
            "不是", "不生", "不知道", "不过", "不确定", "不介意", "不用", "不需要"
    );

    /**
     * 判断一句 HR 回复是否透露出拒绝。
     *
     * @param message 会话最后一条消息文本，可为 null
     * @return true 表示判定为拒绝
     */
    public static boolean isRejection(String message) {
        if (message == null) {
            return false;
        }
        String text = message.trim();
        if (text.isEmpty()) {
            return false;
        }

        // 0) 剥掉消息状态前缀：「[未读]」「[已读]」不是对话内容。
        //    真实拒绝常写成「[已读]抱歉，不太合适」，不剥就会漏判。
        text = text.replaceFirst("^\\s*\\[(已读|未读|送达|已送达)\\]\\s*", "").trim();
        if (text.isEmpty()) {
            return false;
        }

        // 1) 平台系统提示 / 占位状态：直接放行，这不是 HR 说的话
        for (String sys : SYSTEM_MESSAGE_TOKENS) {
            if (text.contains(sys)) {
                return false;
            }
        }
        for (String ph : PLACEHOLDER_TOKENS) {
            if (text.contains(ph)) {
                return false;
            }
        }

        // 2) 反向词：命中任一就放行
        for (String negative : NOT_REJECT_TOKENS) {
            if (text.contains(negative)) {
                return false;
            }
        }

        // 3) 成句的拒绝短语
        for (String token : REJECT_TOKENS) {
            if (text.contains(token)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 公司名是否值得进入黑名单。
     *
     * <p>从会话列表里读到的公司名常常是被截断的（智联显示「北京直朴阳光健康」，
     * 全名是「北京直朴阳光健康科技有限公司」）。既然匹配用的是 contains，
     * 短名反而更容易命中，只要它本身足够"有辨识度"。
     *
     * <p>过滤条件：至少含 2 个连续汉字，或 4 个连续英文字母。
     * 这条规则同样来自 Boss 原实现（{@code companyName.matches(".*(\\p{IsHan}{2,}|[a-zA-Z]{4,}).*")}），
     * 目的是挡掉「某公司」「HR」这种完全没法用来匹配的碎片值。
     */
    public static boolean isUsableCompanyName(String companyName) {
        if (companyName == null) {
            return false;
        }
        String name = companyName.trim();
        if (name.length() < 2) {
            return false;
        }
        return name.matches(".*(\\p{IsHan}{2,}|[a-zA-Z]{4,}).*");
    }

    /**
     * 清洗从页面上读到的公司名：去掉省略号与多余空白。
     *
     * <p>页面上的截断名常带「...」后缀（Boss 的聊天列表就是这样），
     * 带着省略号入库会让 contains 匹配永远命中不了完整公司名。
     */
    public static String cleanCompanyName(String raw) {
        if (raw == null) {
            return null;
        }
        String name = raw.replaceAll("\\.{2,}", "")
                .replace("…", "")
                .replaceAll("\\s+", " ")
                .trim();
        return name.isEmpty() ? null : name;
    }
}
