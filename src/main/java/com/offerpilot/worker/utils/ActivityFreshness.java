package com.offerpilot.worker.utils;

import java.util.List;
import java.util.regex.Pattern;

/**
 * 招聘方活跃文案的"新鲜度"解析（2026-12-04）。
 *
 * <p><b>为什么要有这个类：</b>三个平台的活跃度判定原来都是枚举具体文案
 * （"今日活跃"、"3日内活跃"、"13分钟前在线"……），站点每换一种写法就要补一个词，
 * 永远补不全 —— 实测「AI全栈工程师」的 HR 显示「13分钟前在线 + 周一活跃」，
 * 旧的枚举逻辑只读到「高回复率」，把明明周内活跃的岗位连跳十几次。</p>
 *
 * <p><b>做法：</b>把任意文案解析成一个新鲜度等级，判定方只比较等级，
 * 不再关心文案具体怎么写。等级从新到旧：
 * <ol>
 *   <li>{@link #ONLINE} —— "在线 / 刚刚 / N分钟前在线"（当前在线，最高档）</li>
 *   <li>{@link #TODAY} —— "今日活跃 / 今日回复N次 / N分钟前回复 / 1日内"</li>
 *   <li>{@link #THREE_DAYS} —— "2日内 / 3日内 / 三天以内"</li>
 *   <li>{@link #WEEK} —— "本周 / 周X活跃 / 近7日 / 高回复率"</li>
 *   <li>{@link #STALE} —— "月 / 年"（陈旧，联系不上）</li>
 *   <li>{@link #UNKNOWN} —— 认不出的文案，调用方一律放行，避免误杀</li>
 * </ol>
 *
 * <p>匹配按"从新到旧"顺序，先命中的生效；且只在文案含"在线/活跃/回复"时才解析时间，
 * 避免 HR 姓名、公司名里的数字和"周/月/年"造成误判。</p>
 */
public final class ActivityFreshness {

    private ActivityFreshness() {
    }

    public static final int ONLINE = 0;
    public static final int TODAY = 1;
    public static final int THREE_DAYS = 2;
    public static final int WEEK = 3;
    public static final int STALE = 4;
    public static final int UNKNOWN = -1;

    /** 今日粒度的完整写法（含数字与中文两种） */
    private static final List<String> TODAY_WORDS = List.of(
            "今日", "今天", "分钟前", "小时前", "刚刚",
            "一日内", "一天以内", "1日内", "1天内", "1日以内"
    );

    /** 2~3 日粒度 */
    private static final List<String> THREE_DAY_WORDS = List.of(
            "两日内", "二日内", "2日内", "2天内", "2日以内",
            "三日内", "三天以内", "3日内", "3天内", "3日以内"
    );

    /** 本周粒度（周X活跃、近7日等） */
    private static final List<String> WEEK_WORDS = List.of(
            "周", "7日", "7天", "高回复率"
    );

    /** 陈旧档 */
    private static final List<String> STALE_WORDS = List.of("月", "年");

    /**
     * "在线"信号：只认两种写法，避免公司名里的"在线"误判成最高档。
     * 1) N分钟前在线 / N小时前在线 / 3 分钟前在线 —— 数字+时间单位+前+在线，
     *    数字用 \d+ 通配，中文数字也覆盖；中间允许 0~4 个非汉字字符（空格/冒号等）。
     * 2) 裸"在线"独立成词 —— 前后是空白或标点，如"职位发布者 张三 在线 今日活跃"。
     */
    private static final Pattern ONLINE_WITH_TIME = Pattern.compile(
            "[0-9一二三四五六七八九十]+\\s*(?:分钟|小时|秒|分)\\s*前.{0,4}在线");
    private static final Pattern ONLINE_BARE = Pattern.compile(
            "(?:^|\\s)在线(?=$|\\s|[，,。；;、])");

    /**
     * 把活跃文案解析成新鲜度等级。
     *
     * @param text 发布者活跃文案（可以是整块文本）
     * @return {@link #ONLINE}~{@link #STALE}，认不出返回 {@link #UNKNOWN}
     */
    public static int level(String text) {
        if (text == null || text.trim().isEmpty()) {
            return UNKNOWN;
        }
        String t = text.toLowerCase();

        // "在线"信号：N分钟前在线 / N小时前在线（数字通配），或独立成词的裸"在线"。
        // 不用 contains("在线")，否则"XX在线科技"这类公司名会被误判成最高档。
        if (ONLINE_WITH_TIME.matcher(t).find() || ONLINE_BARE.matcher(t).find()) {
            return ONLINE;
        }
        if (t.contains("刚刚")) {
            return ONLINE;
        }

        // 只有确实像活跃信号才继续解析时间，避免人名/公司名里的字干扰
        if (!t.contains("活跃") && !t.contains("回复")) {
            return UNKNOWN;
        }

        if (containsAny(t, TODAY_WORDS)) {
            return TODAY;
        }
        if (containsAny(t, THREE_DAY_WORDS)) {
            return THREE_DAYS;
        }
        if (containsAny(t, WEEK_WORDS)) {
            return WEEK;
        }
        if (containsAny(t, STALE_WORDS)) {
            return STALE;
        }
        return UNKNOWN;
    }

    /** 文案的新鲜度是否落在 [0, maxLevel] 内；认不出时按"放行"处理 */
    public static boolean within(String text, int maxLevel) {
        int level = level(text);
        return level == UNKNOWN || level <= maxLevel;
    }

    private static boolean containsAny(String text, List<String> words) {
        for (String w : words) {
            if (text.contains(w)) {
                return true;
            }
        }
        return false;
    }
}
