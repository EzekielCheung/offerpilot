package com.offerpilot.worker.utils;

import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import lombok.extern.slf4j.Slf4j;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 账号级封禁（403 / 访问受限）的统一识别。
 *
 * <p><b>为什么需要单独一层：</b>三个平台里只有 Boss 做到位了 —— 它会认
 * {@code /web/passport/zp/403.html?code=32}、置 {@code accountBlocked}、
 * 抛异常硬停整轮、再写一条跨进程的封禁冷却。猎聘和智联完全没有这套判断，
 * 撞上拦截页时的表现是「列表没渲染出来 → 记一条 warn → 换个关键词继续」，
 * 而账号此刻正被站点拒绝，每多发一条请求都是在加深标记。</p>
 *
 * <p><b>和验证页的区别（这条必须分清）：</b></p>
 * <ul>
 *   <li>验证页（滑块 / 人机校验）：站点在说「证明你是人」，过了就能继续，
 *       所以 {@link RiskGuard#waitForVerifyAndResolve} 会一直等人工；</li>
 *   <li>封禁页（403 / 访问受限）：站点在说「这个账号现在不许访问」，
 *       没有可以完成的动作，等下去永远等不到，必须立刻停并记冷却。</li>
 * </ul>
 *
 * <p><b>判定分两路：</b>URL 命中是最可靠的信号（拦截页通常有独立路径）；
 * URL 没变但内容被换成拦截页的情况，靠正文关键词兜底 —— 但只对<b>短页面</b>生效，
 * 避免把正常岗位描述里恰好出现的词当成封禁。</p>
 *
 * @author OfferPilot
 */
@Slf4j
public final class AccountBlockGuard {

    /**
     * 各平台判定为「账号被拒」的 URL 片段。
     *
     * <p>Boss 的三条来自 2026-11-28 实测（{@code /web/passport/zp/403.html?...&code=32}），
     * 与原先 {@code Boss.isAccountBlockedUrl} 完全一致，行为不变。</p>
     *
     * <p>猎聘 / 智联是通用拦截路径：两家站点改版频繁，但「403 / forbidden /
     * access-denied」这类路径语义稳定，比猜具体页面名可靠。
     * <b>不包含</b> {@code security-check} 和 {@code verify} —— 那两个是验证页，
     * 要交给人工过验证，算成封禁会把人机校验误判成永久拦截。</p>
     */
    private static final Map<String, List<String>> BLOCK_URL_MARKS = Map.of(
            "boss", List.of("/web/passport/zp/403", "403.html", "code=32"),
            "liepin", List.of("403.html", "/403", "access-denied", "access_denied",
                    "no-permission", "forbidden"),
            "zhilian", List.of("403.html", "/403", "access-denied", "access_denied",
                    "no-permission", "forbidden")
    );

    /**
     * 验证页的 URL 片段。命中这些就<b>不算</b>封禁，交给 RiskGuard 的人工等待流程。
     * <p>顺序上必须先排除验证页：猎聘的 {@code safe.liepin.com} 同时含 "liepin"，
     * 而验证页文案里也常出现「账号异常」，不先排除就会把滑块当成封禁硬停。</p>
     */
    private static final List<String> VERIFY_URL_MARKS = List.of(
            "verify", "captcha", "safe.liepin.com", "security-check");

    /**
     * 拦截页正文关键词。
     * <p>Boss 的原文是「您的账户存在异常行为，已暂时被限制访问！」，
     * 所以「存在异常行为」「被限制访问」这类完整短语优先级最高；
     * 单写「账号异常」容易和正常提示混，但在短页面上仍是有效信号。</p>
     */
    private static final List<String> BLOCK_TEXTS = List.of(
            "账号存在异常行为", "账户存在异常行为",
            "已被限制访问", "被限制访问", "暂时无法访问",
            "账号存在异常", "账户存在异常",
            "账号已被封禁", "账户已被封禁",
            "访问受限", "禁止访问"
    );

    /**
     * 正文关键词判定的长度上限。
     * <p>拦截页只有一小段说明文字（几百字）；正常搜索结果页/详情页动辄上万字。
     * 不设上限的话，一条写着「禁止访问」的岗位描述就能让整轮任务误停 ——
     * 误判的代价（少投一天）比漏判（多发几条请求）大得多。</p>
     */
    private static final int BLOCK_PAGE_MAX_TEXT = 3000;

    /**
     * 解封时间。Boss 原文：「将于 2026-12-01 16:59 恢复正常」。
     * <p>宽松匹配：全角/半角冒号、{@code -} / {@code /} / 年月日 三种分隔都容错，
     * 动词认「恢复 / 解除 / 解封」。</p>
     */
    private static final Pattern RESTORE_TIME = Pattern.compile(
            "将于\\s*(\\d{4})\\s*[-/年]\\s*(\\d{1,2})\\s*[-/月]\\s*(\\d{1,2})\\s*日?\\s*"
                    + "(\\d{1,2})\\s*[:：]\\s*(\\d{2})\\s*(?:恢复|解除|解封)");

    private AccountBlockGuard() {
    }

    /** URL 是不是账号级拦截页（不做正文判断，纯字符串比对，开销可忽略） */
    public static boolean isBlockedUrl(String platform, String url) {
        if (url == null || url.isBlank()) {
            return false;
        }
        List<String> marks = BLOCK_URL_MARKS.get(platform);
        if (marks == null) {
            return false;
        }
        // 相对路径平台可能小写/大写混用，统一转小写比对
        String lower = url.toLowerCase(Locale.ROOT);
        for (String mark : marks) {
            if (lower.contains(mark.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    /** URL 是不是验证页（滑块 / 人机校验），用于把「验证」从「封禁」里排除掉 */
    public static boolean isVerifyUrl(String url) {
        if (url == null) {
            return false;
        }
        String lower = url.toLowerCase(Locale.ROOT);
        for (String mark : VERIFY_URL_MARKS) {
            if (lower.contains(mark)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 当前页面是不是账号级拦截页。
     *
     * <p>先看 URL（可靠、便宜）；再看正文，但只在页面正文不超过
     * {@link #BLOCK_PAGE_MAX_TEXT} 字时才认，且必须先排除验证页。
     * 正文读取限时 1.5 秒，页面卡住时不会把投递流程拖住。</p>
     */
    public static boolean isBlockedPage(String platform, Page page) {
        if (page == null) {
            return false;
        }
        try {
            if (page.isClosed()) {
                return false;
            }
        } catch (Exception e) {
            return false;
        }

        String url = safeUrl(page);
        // 验证页优先：它是「可以过的」，不是「被封了」
        if (isVerifyUrl(url)) {
            return false;
        }
        if (isBlockedUrl(platform, url)) {
            return true;
        }

        try {
            String text = page.locator("body")
                    .innerText(new Locator.InnerTextOptions().setTimeout(1500));
            if (text == null || text.isEmpty() || text.length() > BLOCK_PAGE_MAX_TEXT) {
                return false;
            }
            for (String keyword : BLOCK_TEXTS) {
                if (text.contains(keyword)) {
                    return true;
                }
            }
        } catch (Exception ignored) {
            // 页面正在切换，读不到正文就当不是封禁页（宁可漏判一次，也不误停整轮）
        }
        return false;
    }

    /**
     * 从拦截页读取站点给出的解封时刻。
     *
     * <p><b>为什么必须读：</b>2026-12-01 Boss 页面明确写着「将于 16:59 恢复正常」，
     * 程序却按固定 8 小时记成 22:59，凭空多锁 6 小时。站点给了准确时间就照它来，
     * 读不到（页面改版 / 文案变化）才回落默认冷却 —— 宁可多等，不能没有冷却。</p>
     *
     * @return 解封时刻的 epoch 毫秒；解析不到、或解析出的是过去时间，一律返回 0
     */
    public static long parseRestoreTime(Page page) {
        if (page == null) {
            return 0L;
        }
        try {
            if (page.isClosed()) {
                return 0L;
            }
            String text = page.locator("body")
                    .innerText(new Locator.InnerTextOptions().setTimeout(1500));
            return parseRestoreTimeFromText(text);
        } catch (Exception e) {
            log.debug("解析拦截页解封时间失败（回落默认冷却）：{}", e.getMessage());
            return 0L;
        }
    }

    /**
     * 从页面正文里解析解封时刻 —— 抽成纯文本入参是为了可测：
     * 正则的容错（全角冒号、年月日写法、过去时间不采信）是这块最容易出错的地方，
     * 而它一旦错了，后果是「冷却写长/写短几小时」，光靠线上日志很难发现。
     *
     * @return 解封时刻的 epoch 毫秒；解析不到、或解析出的是过去时间，一律返回 0
     */
    public static long parseRestoreTimeFromText(String text) {
        if (text == null || text.isEmpty()) {
            return 0L;
        }
        try {
            Matcher m = RESTORE_TIME.matcher(text);
            if (!m.find()) {
                return 0L;
            }
            LocalDateTime until = LocalDateTime.of(
                    Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)),
                    Integer.parseInt(m.group(4)), Integer.parseInt(m.group(5)));
            long epochMs = until.atZone(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli();
            // 站点给的时间应当在未来；明显是过去（页面残留 / 时区错乱）就不采信
            return epochMs > System.currentTimeMillis() ? epochMs : 0L;
        } catch (Exception e) {
            log.debug("解析解封时间文本失败（回落默认冷却）：{}", e.getMessage());
            return 0L;
        }
    }

    /** 读 URL，失败返回空串；仅用于日志与异常信息，绝不抛出去 */
    public static String safeUrl(Page page) {
        try {
            String url = page == null ? null : page.url();
            return url == null ? "" : url;
        } catch (Exception e) {
            return "";
        }
    }

    /** 日志里只打路径，去掉查询串（查询串可能很长且带 token） */
    public static String shortUrl(String url) {
        if (url == null || url.isEmpty()) {
            return "?";
        }
        int q = url.indexOf('?');
        return q < 0 ? url : url.substring(0, q);
    }
}
