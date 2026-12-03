package com.offerpilot.application.entity;

import lombok.Data;

/**
 * 平台账号。
 *
 * <p>历史架构里 Cookie 表对 platform 有唯一索引，等于「一个平台只能有一个账号」。
 * 本表把账号提升为一级实体：同一平台可以存多个账号的登录态，任一时刻只有一个是
 * 激活账号（投递任务、浏览器会话都只看激活账号）。</p>
 *
 * <p>{@code profileDir} 是账号专属浏览器 profile 的目录后缀。默认账号（由旧 cookie
 * 行迁移而来）保留空后缀，继续使用原来的 {@code browser-data-<platform>} 目录，
 * 升级后登录态不会丢；新建账号用 {@code -a<id>} 作为后缀，避免不同账号共用
 * cookie / localStorage 导致"切了号其实还是旧会话"。</p>
 */
@Data
public class AccountEntity {

    private Long id;
    private String platform;
    /** 用户给账号起的名字（展示用，如"主号""副号"） */
    private String name;
    /** 该账号的 Cookie JSON（Playwright Cookie 数组序列化） */
    private String cookieValue;
    private String remark;
    /** 是否为本平台当前激活账号 */
    private boolean active;
    /** 浏览器 profile 目录后缀；空串表示沿用旧的平台级 profile */
    private String profileDir;
    /** 登录状态快照：unknown / logged_in / logged_out */
    private String status;
    /** 封禁解除时刻（epoch millis，0 表示无封禁） */
    private long banUntil;
    private String banReason;
    /** 最近一次激活时刻（epoch millis） */
    private long lastUsedAt;
    private String createdAt;
    private String updatedAt;
}
