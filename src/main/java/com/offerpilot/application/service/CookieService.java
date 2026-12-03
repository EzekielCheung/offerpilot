package com.offerpilot.application.service;

import com.offerpilot.application.entity.AccountEntity;
import com.offerpilot.application.entity.CookieEntity;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * Cookie 读写兼容层。
 *
 * <p>公共 API 保持不变，内部全部委托给 {@link AccountService}：
 * "某个平台的 Cookie" 现在指"该平台当前激活账号的 Cookie"。这样
 * PlaywrightManager 的 Cookie 注入/保存逻辑一行都不用改，切换账号后自然落到新账号上。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CookieService {

    private final AccountService accountService;

    @Deprecated
    public void ensureCookieTable() {
        // account 表由 AccountService 建；保留方法签名给可能的外部调用方
    }

    public CookieEntity getCookieByPlatform(String platform) {
        AccountEntity account = accountService.getActive(platform);
        if (account == null) {
            return null;
        }
        CookieEntity entity = new CookieEntity();
        entity.setId(account.getId());
        entity.setPlatform(account.getPlatform());
        entity.setCookieValue(account.getCookieValue());
        entity.setRemark(account.getRemark());
        entity.setCreatedAt(parse(account.getCreatedAt()));
        entity.setUpdatedAt(parse(account.getUpdatedAt()));
        return entity;
    }

    public boolean saveOrUpdateCookie(String platform, String cookieValue, String remark) {
        return accountService.saveCookie(platform, cookieValue, remark);
    }

    public boolean clearCookieByPlatform(String platform, String remark) {
        return accountService.clearCookie(platform, remark);
    }

    /** 清掉当前激活账号的 Cookie（保留账号记录本身） */
    public boolean deleteCookie(String platform) {
        return accountService.clearCookie(platform, "deleted");
    }

    public List<CookieEntity> getAllCookies() {
        List<CookieEntity> result = new ArrayList<>();
        for (AccountEntity account : accountService.listAll()) {
            CookieEntity entity = new CookieEntity();
            entity.setId(account.getId());
            entity.setPlatform(account.getPlatform());
            entity.setCookieValue(account.getCookieValue());
            entity.setRemark(account.getRemark() + " / " + account.getName());
            entity.setCreatedAt(parse(account.getCreatedAt()));
            entity.setUpdatedAt(parse(account.getUpdatedAt()));
            result.add(entity);
        }
        return result;
    }

    private static LocalDateTime parse(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return LocalDateTime.parse(text.replace(' ', 'T'));
        } catch (Exception e) {
            return null;
        }
    }
}
