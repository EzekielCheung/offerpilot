package com.offerpilot.worker.utils;

/**
 * 账号级封禁（403 / 访问受限）中断信号。
 *
 * <p><b>为什么要单独的异常类型，而不是复用 IllegalStateException：</b>
 * 投递主链路里有大量 {@code catch (Exception e) { log.warn(...); continue; }} ——
 * 单岗失败、单页失败都靠它们兜住，这是对的。但封禁不属于「这个岗位没投成」，
 * 它属于「整个账号此刻不该再发请求」，被这些兜底 catch 吞掉就会变成
 * 「记一条 warn，然后继续换关键词重试」，正是要修的那个问题。</p>
 *
 * <p>所以封禁走一个独立类型：业务层的兜底 catch 统一加一行
 * {@code catch (AccountBlockedException e) { throw e; }} 把它透传出去，
 * 只有最外层的 execute 才真正处理（结束整轮），再由 service 记账写冷却。</p>
 *
 * @author OfferPilot
 */
public class AccountBlockedException extends RuntimeException {

    /** 平台标识：boss / liepin / zhilian */
    private final String platform;
    /** 命中的拦截页 URL（已去掉查询串，仅供日志与冷却原因使用） */
    private final String blockedUrl;

    public AccountBlockedException(String platform, String blockedUrl) {
        super(platform + " 账号级封禁（403），立即停止：" + AccountBlockGuard.shortUrl(blockedUrl));
        this.platform = platform;
        this.blockedUrl = blockedUrl == null ? "" : blockedUrl;
    }

    public String getPlatform() {
        return platform;
    }

    public String getBlockedUrl() {
        return blockedUrl;
    }
}
