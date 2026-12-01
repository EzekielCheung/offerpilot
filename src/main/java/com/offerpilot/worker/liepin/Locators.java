package com.offerpilot.worker.liepin;

/**
 * 猎聘网页元素定位器
 * 集中管理所有页面元素的定位表达式
 */
public class Locators {
    // 搜索结果页相关元素（分页与弹窗）
    public static final String PAGINATION_BOX = ".list-pagination-box";
    // Ant Design v5 中下一页为 li.ant-pagination-next 内的按钮
    public static final String NEXT_PAGE = "li.ant-pagination-next";
    public static final String SUBSCRIBE_CLOSE_BTN = "div[class*='subscribe-close-btn']";

    // 岗位列表容器（用于遍历卡片和定位按钮）
    // 猎聘前端改版：class 由 job-card-pc-container 变为 jobCardPcContainer（同时兼容旧名）
    public static final String JOB_CARDS = "div[class*='jobCardPcContainer'], div[class*='job-card-pc-container']";

    // 聊天相关元素（用于检测聊天窗口并关闭）
    public static final String CHAT_HEADER = ".__im_basic__header-wrap";
    public static final String CHAT_CLOSE = "div.__im_basic__contacts-title svg";

    // ===== 新版 IM（im-ui-* / ant-im-*）=====
    /** 点「聊一聊」后弹出的聊天窗口：新版聊天弹窗 或 旧版头部长条 */
    public static final String IM_CHAT_MODAL = ".im-ui-basic-chat-modal, " + CHAT_HEADER;
    /** 聊天窗口关闭按钮：旧版标题栏 svg 或 新版抽屉关闭键 */
    public static final String IM_CHAT_CLOSE = CHAT_CLOSE + ", .ant-im-drawer-close";

    // ===== 「我的沟通」抽屉（用于自动拉黑）=====
    /**
     * 打开「我的沟通」的入口。
     * <p>这个入口不是 &lt;a&gt; 链接，点击后会在页面右侧展开抽屉，
     * 没有独立 URL（实测 /chat/、/im/、/message/ 全部 404）。
     */
    public static final String IM_CONTACT_ENTRY = ".im-ui-basic-entry";
    /** 抽屉里的一条会话 */
    public static final String IM_CONTACT_ITEM = ".im-ui-contact-info";
    /** 会话里的 HR 姓名 */
    public static final String IM_CONTACT_NAME = ".im-ui-contact-title-name";
    /** 会话里的「职位·公司名」，公司名在 · 之后 */
    public static final String IM_CONTACT_TITLE_SUB = ".im-ui-contact-title-sub";
    /** 会话里的最后一条消息 */
    public static final String IM_CONTACT_LAST_MSG = ".im-ui-last-message";
}