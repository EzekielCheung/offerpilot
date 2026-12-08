package com.offerpilot.application.service;

import com.offerpilot.application.entity.AccountEntity;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 把「平台」解析成「当前账号的作用域 key」。
 *
 * <p>默认账号沿用旧的 {@code platform} 作为 key，升级后旧库里已有的运行状态和封禁冷却
 * 原地生效；新建账号用 {@code platform#<id>}，于是 A 号的封禁不会锁住 B 号，
 * B 号的上次运行状态也不会冒充 A 号的。</p>
 *
 * <p>保留无参构造给单元测试：没有 Spring 上下文时退化为按平台隔离，行为与改造前一致。</p>
 */
@Slf4j
@Component
public class AccountScope {

    private final AccountService accountService;

    @Autowired
    public AccountScope(AccountService accountService) {
        this.accountService = accountService;
    }

    public AccountScope() {
        this(null);
    }

    public String key(String platform) {
        if (accountService == null || platform == null) {
            return platform;
        }
        try {
            AccountEntity active = accountService.getActive(platform);
            if (AccountService.isDefaultProfile(active)) {
                return platform;
            }
            return platform + "#" + active.getId();
        } catch (Exception e) {
            log.debug("[{}] 解析账号作用域失败，按平台处理: {}", platform, e.getMessage());
            return platform;
        }
    }

    /**
     * 当前激活账号是不是平台的「默认账号」（沿用旧 profile、旧 key）。
     *
     * <p>这个判断是为<b>存量数据</b>服务的：{@code account_key} 是后加的列，
     * 升级前投出去的记录都是空值，它们只可能属于默认账号。所以默认账号统计时
     * 必须把「空值 + 平台名」一起算上，新账号才只认自己的 {@code platform#id}。
     * 无激活账号 / 解析失败也按默认账号处理 —— 退化成改造前的行为，不会把额度算成 0。</p>
     */
    public boolean isDefaultScope(String platform) {
        if (accountService == null || platform == null) {
            return true;
        }
        try {
            return AccountService.isDefaultProfile(accountService.getActive(platform));
        } catch (Exception e) {
            log.debug("[{}] 判断默认账号失败，按默认账号处理: {}", platform, e.getMessage());
            return true;
        }
    }
}
