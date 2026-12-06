package com.offerpilot.worker.boss;

import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.PlaywrightException;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * 岗位详情 → 沟通弹窗 → 聊天页。不在此处输入或发送消息。
 *
 * <p><b>2026-12-06 重构（依据实测采样，v2 清单 P0-1/P0-3）：</b>
 * 旧实现把「页面上同时有『留在此页』和『继续沟通』」当作"此前已沟通过"的判据，
 * 但 Boss 的<b>投递成功通知</b>恰好也是这两个按钮，标题是「已向BOSS发送消息」。
 * 结果：首次投递被误判成"已沟通"→ 上层直接 return false → 零记账。
 * 12-04 的 91 次、12-06 的 3 次全部如此（手机显示 110+、库里只有 12）。</p>
 *
 * <p>现在改为<b>按弹窗标题分流</b>，并让 {@link #open} 返回{@link Outcome}，
 * 让"是否已发出"和"是否已沟通过"这两个完全不同的事实分开表达。</p>
 */
@Slf4j
final class BossChatNavigator implements AutoCloseable {
    static final String INPUT = "div#chat-input.chat-input[contenteditable='true'], textarea.input-area";

    /**
     * 弹窗容器（2026-12-06 按真实 DOM 修正）。
     *
     * <p>采样到的祖先链：
     * {@code btn-sure「继续沟通」 >> btns >> dialog-footer >> dialog-container
     * >> dialog-wrap greet-pop greet-boss-pop}。
     * 旧常量写的是 {@code .greet-boss-dialog ... .greet-boss-footer a.sure-btn}，
     * 与站点实际的类名体系完全不同 —— 那条选择器<b>从未命中过</b>，
     * 一直走的是下面的通用兜底路径。</p>
     */
    static final String DIALOG_CONTAINER =
            ".dialog-container:visible, .greet-boss-pop:visible, .dialog-con:visible";
    /** 按钮在容器内的定位（实测 class 为 btn-sure，不同版式下也可能是 a.sure-btn） */
    static final String DIALOG_SURE_BTN =
            ".btn-sure:visible, a.sure-btn:visible, [class*='sure-btn']:visible";
    static final String DIALOG_TITLE =
            ".dialog-title, .greet-boss-title, [class*='dialog-title'], [class*='greet-boss-title']";

    // 先定位可见的“留在此页”，再取同时包含两个按钮的最近共同祖先。
    // 排除 body/html，不能退化为全页面点击同名的岗位按钮。
    static final String STAY = ":text-is('留在此页'):visible";
    static final String CONFIRM_CONTAINER =
            "xpath=ancestor::*[not(self::body or self::html) and .//*[normalize-space(.)='继续沟通']][1]";

    /**
     * 投递成功通知的专属文案（2026-12-06 采样原文标题：{@code 已向BOSS发送消息}）。
     * <p>命中它 = 本次消息<b>确实已经发出</b>，绝不能据此判"此前已沟通"。</p>
     */
    static final String SUCCESS_NOTIFY_MARK = "已向BOSS发送消息";

    /** 真正的"此前已沟通过"措辞（12-06 实测：已沟通岗位第二次点击直接跳对话，不弹窗；留着兜底）。 */
    static final String[] ALREADY_CHAT_MARKS = {"已沟通过", "此前已沟通", "重复沟通", "已经沟通"};

    /**
     * Boss「剩余沟通机会」提示的识别词。
     * <p>点「立即沟通」后会弹一个只带「好」按钮的提示框，正文是
     * 「今天已与 M 位BOSS沟通，还剩 N 次沟通机会。」。它<b>不是</b>配额耗尽
     * （还剩 N 次说明还能投），所以不该走 {@code checkDailyLimit} 那套"结束整轮任务"；
     * 但它是一个盖住整个详情页的遮罩，聊天输入框永远等不到，
     * 表现就是 {@link #open} 干等后打「等待聊天页超时」。</p>
     */
    static final String QUOTA_HINT_MARK = "次沟通机会";

    /** 弹窗类型 —— 只有这三类，判不出来就明确说判不出来，不猜。 */
    enum DialogKind {
        /** 「已向BOSS发送消息」：本次投递成功的结果通知 */
        SUCCESS_NOTIFY,
        /** 明确写了"已沟通过"之类的措辞：此前聊过 */
        ALREADY_CHAT,
        /** 认不出：按"已发出但未确认"处理，绝不判成已沟通 */
        UNKNOWN
    }

    /**
     * 一次点击的结果语义。
     *
     * <p>为什么要拆这么细：旧实现只有 {@code Chat / null} + 一个
     * {@code detectedAlreadyChat} 布尔，把三种完全不同的事实混成一个
     * "跳过"——"消息已经发出但没等到聊天页"因此被当成"不需要记账"，
     * 这正是 12-04 漏记 91 条的根因。</p>
     */
    enum Outcome {
        /** 消息已发出，且有确认证据（成功通知弹窗 / 进入聊天页） */
        SENT,
        /** 点击已执行，但没有拿到任何确认信号 —— 投递不可逆，仍按已发出记账 */
        SENT_UNCONFIRMED,
        /** 明确此前已沟通过，本次未发出 */
        ALREADY_CHAT,
        /** 压根没点击（停止指令 / 重复沟通开关关闭） */
        NOT_CLICKED;

        /** 这次点击是否应当记账（投递不可逆：点下去就等于发出去了）。 */
        boolean sent() {
            return this == SENT || this == SENT_UNCONFIRMED;
        }
    }

    record Chat(Page page, Locator input, boolean repeat) {}

    record Dialog(Locator button, DialogKind kind, String title, String text) {}

    record OpenResult(Chat chat, Outcome outcome, String evidence) {
        boolean sent() {
            return outcome != null && outcome.sent();
        }

        /** 已点击但没有确认信号：要记账，同时打 warn 提醒可能有识别缺口。 */
        boolean unconfirmed() {
            return outcome == Outcome.SENT_UNCONFIRMED;
        }

        boolean alreadyChat() {
            return outcome == Outcome.ALREADY_CHAT;
        }
    }

    private final Page origin;
    private final String jobContext;
    private final List<Page> popups = new ArrayList<>();
    private final Consumer<Page> popupListener = popups::add;

    BossChatNavigator(Page origin) {
        this(origin, "");
    }

    /**
     * @param jobContext 岗位身份（公司 | 岗位 | encryptId）。日志必须带它 ——
     *                   12-04 那 91 条日志只有一句状态描述，事后无法追溯是哪条岗位，
     *                   等于把最关键的证据丢了（v2 清单 P1-4）。
     */
    BossChatNavigator(Page origin, String jobContext) {
        this.origin = origin;
        this.jobContext = jobContext == null ? "" : jobContext;
        origin.onPopup(popupListener);
    }

    OpenResult open(Locator button, boolean repeat, boolean allowRepeat, Supplier<Boolean> stop, long timeoutMs) {
        if (stop != null && Boolean.TRUE.equals(stop.get())) {
            return new OpenResult(null, Outcome.NOT_CLICKED, "收到停止指令");
        }
        // 上层已从按钮文案认出"继续沟通"：这是"该 BOSS 已沟通过"的证据，
        // 但这条路径不会点击，所以不是"已发出"。
        if (repeat && !allowRepeat) {
            return new OpenResult(null, Outcome.ALREADY_CHAT, "按钮文案显示「继续沟通」");
        }
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        String entryUrl = origin.url();
        long clickAtNanos = System.nanoTime();
        boolean clickAttempted = false;
        try {
            button.click(new Locator.ClickOptions().setTimeout(Math.min(timeoutMs, 5_000)));
            clickAttempted = true;
        } catch (PlaywrightException navigationError) {
            // 点击后页面切换也会抛异常，不能据此认为"没点下去" —— 投递不可逆。
            clickAttempted = true;
            log.debug("点击岗位按钮时发生页面切换，继续检查聊天入口：{}", navigationError.getMessage());
        }
        log.info("[沟通] 已点击沟通入口 | {} | 按钮{} | 点击耗时 {}ms | 点击后 popups={} | 详情页={}",
                jobContext, sampleButtonState(button), msSince(clickAtNanos), popups.size(), shortUrl(entryUrl));

        // 点击已执行但还没任何确认信号：先按"已发出但未确认"，后面拿到证据再升级为 SENT。
        Outcome outcome = clickAttempted ? Outcome.SENT_UNCONFIRMED : Outcome.NOT_CLICKED;
        String evidence = clickAttempted ? "仅点击，无确认信号" : "未执行点击";

        // 弹框只在点击后的1秒内检测；聊天页面加载仍使用独立的总超时。
        long confirmationDeadline = Math.min(deadline, System.nanoTime() + 1_000_000_000L);
        Page confirmationPage = null;
        String confirmationUrl = null;
        boolean confirmed = false;
        // 「还剩 N 次沟通机会」提示框：点掉之后聊天页可能是自动打开的，也可能需要再点一次入口
        long hintDismissedAt = 0L;
        boolean reclicked = false;
        // 提示框检测节流：读 body 正文是重操作，循环 100ms 一次时不能每轮都读，
        // 否则 20 秒里会打上百次 innerText，把本来就紧张的等待窗口吃掉。
        long nextHintCheckAt = 0L;
        boolean firstSampleDone = false;
        while (System.nanoTime() < deadline) {
            if (stop != null && Boolean.TRUE.equals(stop.get())) {
                return new OpenResult(null, outcome, evidence + " ; 收到停止指令");
            }
            long nowNanos = System.nanoTime();
            boolean checkHint = nowNanos >= nextHintCheckAt;
            if (checkHint) nextHintCheckAt = nowNanos + 400_000_000L;
            List<Page> candidates = new ArrayList<>(popups);
            if (candidates.stream().allMatch(Page::isClosed)) candidates.add(origin);
            if (!firstSampleDone) {
                firstSampleDone = true;
                log.debug("[采样] 首轮扫描 | 距点击 {}ms | popups={} | 详情页参与弹窗扫描={} | 窗口={}",
                        msSince(clickAtNanos), popups.size(),
                        candidates.stream().anyMatch(p -> p == origin), popupUrls());
            }
            // 2026-11-29 修：原来 origin 只在"所有 popup 都关了"时才进候选。
            // 但「剩余沟通机会」提示框是弹在**详情页（origin）**上的 ——
            // 用户截图就是 job_detail 页中间一个遮罩。只要点「立即沟通」开出了新标签页，
            // popups 非空、origin 就被排除，提示框永远检查不到，
            // 表现正是"点不掉、干等 20 秒超时"。
            // 下面单独跑一遍提示框检查、origin 恒参与；这一遍<em>不</em>涉及输入框判定，
            // 所以不会把详情页误当成聊天页。
            boolean hintHit = false;
            if (checkHint) {
                List<Page> hintPages = new ArrayList<>(candidates);
                if (!origin.isClosed() && !hintPages.contains(origin)) hintPages.add(origin);
                for (Page hp : hintPages) {
                    if (!hp.isClosed() && dismissQuotaHint(hp)) {
                        hintDismissedAt = System.nanoTime();
                        hintHit = true;
                    }
                }
            }
            if (hintHit) continue;
            for (Page candidate : candidates) {
                if (candidate.isClosed()) continue;
                try {
                    Dialog dialog = !confirmed && System.nanoTime() < confirmationDeadline
                            ? findDialog(candidate) : null;
                    if (dialog != null) {
                        if (!confirmed) {
                            log.info("[弹窗] 命中 | 类型={} | 标题=「{}」| 距点击 {}ms | 页面={} | 含成功通知={} | {} | 正文=「{}」",
                                    dialog.kind(), dialog.title(), msSince(clickAtNanos),
                                    candidate == origin ? "详情页" : "新窗口",
                                    dialog.text().contains(SUCCESS_NOTIFY_MARK),
                                    jobContext, shorten(dialog.text(), 260));

                            if (dialog.kind() == DialogKind.SUCCESS_NOTIFY) {
                                // ===== 2026-12-06 核心修复（P0-1）=====
                                // 「已向BOSS发送消息」= 本次投递成功通知。
                                // 绝不置"已沟通"，按已发出处理。
                                outcome = Outcome.SENT;
                                evidence = "成功通知：「" + dialog.title() + "」";
                                confirmed = true;
                                confirmationPage = candidate;
                                confirmationUrl = candidate.url();
                                long remainingMs = (confirmationDeadline - System.nanoTime()) / 1_000_000L;
                                if (clickQuietly(dialog.button(), remainingMs)) {
                                    log.info("识别为投递成功通知，已点击【继续沟通】进入聊天页（本次已发出） | {}", jobContext);
                                } else {
                                    // 点不动也不影响记账：消息在点击「立即沟通」那一刻就发出去了
                                    log.info("识别为投递成功通知，但【继续沟通】未点动；消息已发出，按已发出记账 | {}", jobContext);
                                }
                                continue;
                            }

                            if (dialog.kind() == DialogKind.ALREADY_CHAT) {
                                outcome = Outcome.ALREADY_CHAT;
                                evidence = "确认框：「" + dialog.title() + "」";
                                if (!allowRepeat) {
                                    log.info("命中已沟通确认框（标题「{}」），重复沟通开关为关闭，跳过本岗位（不会点击确认） | {}",
                                            dialog.title(), jobContext);
                                    return new OpenResult(null, Outcome.ALREADY_CHAT, evidence);
                                }
                                confirmed = true;
                                confirmationPage = candidate;
                                confirmationUrl = candidate.url();
                                long remainingMs = (confirmationDeadline - System.nanoTime()) / 1_000_000L;
                                if (!clickQuietly(dialog.button(), remainingMs)) {
                                    log.warn("弹框确认未在1秒检测窗口内完成，跳过当前岗位 | {}", jobContext);
                                    return new OpenResult(null, Outcome.ALREADY_CHAT, evidence);
                                }
                                log.info("已点击已沟通确认框内的【继续沟通】，等待聊天页跳转 | {}", jobContext);
                                continue;
                            }

                            // UNKNOWN：标题既不是成功通知也不是已沟通 ——
                            // 默认按"已发出但未确认"记账（两种误判中，把成功当已沟通的代价最大），
                            // 且不点击（点错可能变成重复沟通）。
                            outcome = Outcome.SENT_UNCONFIRMED;
                            evidence = "未识别弹窗：「" + dialog.title() + "」";
                            confirmed = true;
                            confirmationPage = candidate;
                            confirmationUrl = candidate.url();
                            log.warn("命中未识别弹窗，按【已发出但未确认】记账，不判为已沟通、不点击确认 | {} | 正文=「{}」",
                                    jobContext, shorten(dialog.text(), 260));
                            continue;
                        }
                        continue;
                    }
                    if (confirmed && candidate == confirmationPage && candidate.url().equals(confirmationUrl)) {
                        continue;
                    }
                    if (repeat && candidate == origin && candidate.url().equals(entryUrl)) continue;
                    // 每轮新建定位器，避免导航后继续使用旧 frame 的输入框。
                    Locator input = candidate.locator(INPUT).first();
                    if (input.isVisible() && input.isEditable(new Locator.IsEditableOptions().setTimeout(500))) {
                        log.debug("[采样] 进入聊天页 | 页面={} | 距点击 {}ms | popups={}",
                                candidate == origin ? "详情页" : "新窗口", msSince(clickAtNanos), popups.size());
                        return new OpenResult(new Chat(candidate, input, repeat),
                                Outcome.SENT, evidence + " ; 已进入聊天页");
                    }
                } catch (PlaywrightException navigationError) {
                    log.debug("聊天页正在切换，继续等待：{}", navigationError.getMessage());
                }
            }
            Page pump = !origin.isClosed() ? origin : popups.stream().filter(p -> !p.isClosed()).findFirst().orElse(null);
            if (pump == null) {
                // 所有窗口都没了：原本会一直 waitForTimeout 到总超时（20 秒），
                // 每个岗位白等一轮，几十个岗位就是十几分钟。
                log.warn("聊天页所有窗口都已关闭，放弃本岗位（不再空等超时） | {}", jobContext);
                return new OpenResult(null, outcome, evidence + " ; 窗口全部关闭");
            }
            try {
                pump.waitForTimeout(100);
            } catch (PlaywrightException navigationError) {
                log.debug("等待聊天页时页面已切换：{}", navigationError.getMessage());
            }
        }
        // 兜底：整个超时窗口内提示框可能比入口按钮晚出现（Boss 是先跳详情再弹）
        // 或点掉后又弹了一次，这里再扫一遍；扫到就多点一次入口按钮重来一小轮。
        // 2026-11-29：条件从 hintDismissedAt > 0 放宽为"没进聊天页就试"——
        // 原来只有"成功点掉过"才进兜底，而没点掉恰恰是最需要兜底的情况，
        // 等于把最该救的场景排除在外。
        if (!reclicked && !origin.isClosed()) {
            reclicked = true;
            if (hintDismissedAt > 0) {
                try {
                    button.click(new Locator.ClickOptions().setTimeout(3_000));
                } catch (PlaywrightException e) {
                    log.debug("提示框点掉后重点入口失败：{}", e.getMessage());
                }
            }
            long retryDeadline = System.nanoTime() + 5_000_000_000L;
            while (System.nanoTime() < retryDeadline) {
                if (stop != null && Boolean.TRUE.equals(stop.get())) {
                    return new OpenResult(null, outcome, evidence + " ; 收到停止指令");
                }
                // 重试窗口里同样要判弹窗：它可能晚于 1 秒窗口才出现。
                // 注意这里不能再无条件置"已沟通"——必须走同一套标题分流。
                for (Page candidate : new ArrayList<>(popups)) {
                    if (candidate.isClosed()) continue;
                    try {
                        Dialog dialog = findDialog(candidate);
                        if (dialog != null) {
                            if (dialog.kind() == DialogKind.SUCCESS_NOTIFY) {
                                outcome = Outcome.SENT;
                                evidence = "成功通知（重试窗口）：「" + dialog.title() + "」";
                                clickQuietly(dialog.button(), 3_000);
                            } else if (dialog.kind() == DialogKind.ALREADY_CHAT) {
                                outcome = Outcome.ALREADY_CHAT;
                                evidence = "确认框（重试窗口）：「" + dialog.title() + "」";
                                if (!allowRepeat) {
                                    log.info("重试窗口内命中已沟通确认框，重复沟通开关为关闭，跳过本岗位（不会点击确认） | {}",
                                            jobContext);
                                    return new OpenResult(null, Outcome.ALREADY_CHAT, evidence);
                                }
                            } else {
                                outcome = Outcome.SENT_UNCONFIRMED;
                                evidence = "未识别弹窗（重试窗口）：「" + dialog.title() + "」";
                                log.warn("重试窗口命中未识别弹窗，按【已发出但未确认】记账 | {} | 正文=「{}」",
                                        jobContext, shorten(dialog.text(), 260));
                            }
                        }
                    } catch (PlaywrightException ignored) {}
                }
                for (Page candidate : new ArrayList<>(popups)) {
                    if (candidate.isClosed()) continue;
                    try {
                        if (dismissQuotaHint(candidate)) continue;
                        Locator input = candidate.locator(INPUT).first();
                        if (input.isVisible() && input.isEditable(new Locator.IsEditableOptions().setTimeout(500))) {
                            log.debug("[采样] 重试窗口进入聊天页 | 距点击 {}ms | popups={}",
                                    msSince(clickAtNanos), popups.size());
                            log.info("提示框点掉后重新进入聊天页成功 | {}", jobContext);
                            return new OpenResult(new Chat(candidate, input, repeat),
                                    Outcome.SENT, evidence + " ; 重试进入聊天页");
                        }
                    } catch (PlaywrightException ignored) {}
                }
                // 重试窗口里 detail 页（origin）也要扫，弹窗就在这一页上
                if (!origin.isClosed() && dismissQuotaHint(origin)) {
                    log.info("重试窗口内点掉详情页上的提示框 | {}", jobContext);
                    continue;
                }
                try { origin.waitForTimeout(100); } catch (PlaywrightException ignored) {}
            }
        }
        if (outcome.sent()) {
            log.warn("[沟通] 未进入聊天页，但点击已生效，按【{}】记账 | {} | 证据：{}",
                    outcome, jobContext, evidence);
        } else {
            log.warn("[沟通] 等待聊天页超时且无发出证据 | {} | 结果={} | popups={} | 详情页存活={}",
                    jobContext, outcome, popups.size(), !origin.isClosed());
        }
        return new OpenResult(null, outcome, evidence + " ; 未进入聊天页");
    }

    // ---- 2026-12-06 采样辅助：全部只读，不参与任何判定 ----

    private long msSince(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000L;
    }

    private String shortUrl(String url) {
        if (url == null) return "null";
        return url.length() > 130 ? url.substring(0, 130) + "…" : url;
    }

    private String shorten(String text, int max) {
        if (text == null) return "null";
        String one = text.replaceAll("\\s+", " ").trim();
        return one.length() > max ? one.substring(0, max) + "…" : one;
    }

    private boolean clickQuietly(Locator locator, long timeoutMs) {
        if (locator == null) return false;
        try {
            long budget = Math.max(300L, Math.min(timeoutMs > 0 ? timeoutMs : 3_000L, 3_000L));
            locator.click(new Locator.ClickOptions().setTimeout(budget));
            return true;
        } catch (PlaywrightException e) {
            log.debug("点击弹窗按钮失败（忽略）：{}", e.getMessage());
            return false;
        }
    }

    private String popupUrls() {
        if (popups.isEmpty()) return "无";
        StringBuilder sb = new StringBuilder();
        for (Page popup : popups) {
            try {
                sb.append(popup.isClosed() ? "[已关闭]" : shortUrl(popup.url())).append(" ; ");
            } catch (PlaywrightException e) {
                sb.append("[读取失败] ; ");
            }
        }
        return sb.toString();
    }

    private String sampleButtonState(Locator button) {
        try {
            Object state = button.evaluate("""
                    (el) => {
                      const text = ((el.innerText || el.textContent || '').replace(/\\s+/g, ' ')).trim();
                      const href = el.getAttribute('href') || '';
                      return '文案「' + text + '」 class=' + String(el.className || '')
                             + (href ? ' href=' + href : '');
                    }
                    """);
            return String.valueOf(state);
        } catch (PlaywrightException e) {
            return "读取按钮失败(" + e.getMessage() + ")";
        }
    }

    /**
     * 定位并分类沟通弹窗。
     *
     * <p>两条路径：</p>
     * <ol>
     *   <li>真实 DOM 的容器（{@link #DIALOG_CONTAINER}）—— 采样已确认；</li>
     *   <li>旧兜底（「留在此页」+ 最近共同祖先）：容器类名再换时还能抓到。</li>
     * </ol>
     * <p>拿到容器后必须<b>按正文分类</b>，不能只看按钮文案 —— 两类弹窗的按钮都叫「继续沟通」。</p>
     */
    private Dialog findDialog(Page page) {
        Dialog dialog = findDialogByContainer(page);
        if (dialog != null) return dialog;
        return findDialogByStayFallback(page);
    }

    private Dialog findDialogByContainer(Page page) {
        Locator containers = page.locator(DIALOG_CONTAINER);
        int count;
        try {
            count = containers.count();
        } catch (PlaywrightException e) {
            return null;
        }
        for (int i = 0; i < count; i++) {
            Locator container = containers.nth(i);
            try {
                if (!container.isVisible()) continue;
                String text = safeInnerText(container);
                if (text.isEmpty()) continue;
                Locator sure = container.locator(DIALOG_SURE_BTN).first();
                if (!exists(sure)) continue;
                if (!"继续沟通".equals(safeText(sure))) continue;
                return new Dialog(sure, classify(text), titleOf(container, text), text);
            } catch (PlaywrightException ignored) {
            }
        }
        return null;
    }

    private Dialog findDialogByStayFallback(Page page) {
        try {
            Locator stays = page.locator(STAY);
            int count = stays.count();
            for (int i = 0; i < count; i++) {
                Locator container = stays.nth(i).locator(CONFIRM_CONTAINER);
                Locator confirm = container
                        .locator("xpath=.//*[normalize-space(.)='继续沟通'][not(.//*[normalize-space(.)='继续沟通'])]")
                        .first();
                if (!exists(confirm) || !confirm.isVisible()) continue;
                String text = safeInnerText(container);
                if (text.isEmpty()) continue;
                return new Dialog(confirm, classify(text), titleOf(container, text), text);
            }
        } catch (PlaywrightException ignored) {
        }
        return null;
    }

    /**
     * 按正文分类。顺序很重要：成功通知优先 ——
     * 它是最明确、最高频的信号，且正文里不会出现"已沟通过"字眼。
     */
    private DialogKind classify(String text) {
        if (text == null || text.isEmpty()) return DialogKind.UNKNOWN;
        if (text.contains(SUCCESS_NOTIFY_MARK)) return DialogKind.SUCCESS_NOTIFY;
        for (String mark : ALREADY_CHAT_MARKS) {
            if (text.contains(mark)) return DialogKind.ALREADY_CHAT;
        }
        return DialogKind.UNKNOWN;
    }

    /** 取标题节点文本；取不到就退化成正文首行（成功通知的标题就是首行）。 */
    private String titleOf(Locator container, String fallbackText) {
        try {
            Locator title = container.locator(DIALOG_TITLE).first();
            if (exists(title)) {
                String t = safeText(title);
                if (!t.isEmpty()) return shorten(t, 60);
            }
        } catch (PlaywrightException ignored) {
        }
        String one = fallbackText.replaceAll("\\s+", " ").trim();
        int cut = one.indexOf(' ');
        String head = cut > 0 ? one.substring(0, cut) : one;
        return shorten(head, 60);
    }

    private boolean exists(Locator locator) {
        try {
            return locator.count() > 0;
        } catch (PlaywrightException e) {
            return false;
        }
    }

    private String safeText(Locator locator) {
        try {
            String text = locator.textContent();
            return text == null ? "" : text.replaceAll("\\s+", " ").trim();
        } catch (PlaywrightException e) {
            return "";
        }
    }

    private String safeInnerText(Locator locator) {
        try {
            String text = locator.innerText(new Locator.InnerTextOptions().setTimeout(800));
            return text == null ? "" : text.replaceAll("\\s+", " ").trim();
        } catch (PlaywrightException e) {
            return "";
        }
    }

    /**
     * 点掉「今天已与 M 位BOSS沟通，还剩 N 次沟通机会。」提示框。
     *
     * <p><b>为什么要单独处理（2026-11-28）：</b>用户截图里这个框带一个「好」按钮，
     * 文案含「今天」「沟通」但<b>不含</b>「上限/已满/用完」，所以
     * {@code checkDailyLimit} 正确地判定它「不是配额耗尽」——还剩 30 次说明还能投。
     * 但它是个全页遮罩：不点掉，聊天输入框永远不可见，
     * {@link #open} 只会干等然后打「等待聊天页超时」，一个岗位白丢。</p>
     *
     * <p><b>不能按"点掉一切可见弹框"来写：</b>沟通弹窗也带按钮，
     * 无差别点击会把成功通知/确认框点掉，反而进不去聊天页。
     * 所以只在正文命中 {@link #QUOTA_HINT_MARK} 时才动手，且只点文字确实是「好」的按钮。</p>
     *
     * @return true 表示本次点掉了一个提示框（调用方应继续下一轮循环）
     */
    private boolean dismissQuotaHint(Page page) {
        try {
            // 整个「找按钮 + 点击」在页面内一次完成：
            // 逐元素 isVisible() 是每次一个 IPC，旧版扫 40 个元素光可见性检查就要几百毫秒，
            // 而提示框检测是 400ms 节流一次的热点路径。
            Object result = page.evaluate("""
                    (mark) => {
                      const body = document.body;
                      if (!body) return 'no-body';
                      const text = body.innerText || '';
                      if (!text.includes(mark)) return 'no-mark';
                      const visible = (el) => {
                        if (!el.getClientRects().length) return false;
                        const cs = window.getComputedStyle(el);
                        return cs.visibility !== 'hidden' && cs.display !== 'none' && cs.opacity !== '0';
                      };
                      // 先锁定弹窗容器（Boss 标准弹窗是 .dialog-container / .dialog-con），
                      // 锁不到才退回全页扫，避免误点子「感兴趣」这类按钮。
                      let scope = null;
                      for (const sel of ['.dialog-container', '.dialog-con', '[class*="dialog"]']) {
                        const nodes = Array.from(document.querySelectorAll(sel)).filter(visible);
                        if (nodes.length) { scope = nodes[nodes.length - 1]; break; }
                      }
                      const root = scope || body;
                      const nodes = Array.from(root.querySelectorAll('button, a, span, div, input'));
                      const hits = nodes.filter(el => visible(el) && (el.textContent || '').trim() === '好');
                      if (!hits.length) return scope ? 'no-btn' : 'no-btn-anywhere';
                      // 取最内层：点外层容器不一定触发按钮的 click handler。
                      const inner = hits.filter(el =>
                        !Array.from(el.children).some(c => (c.textContent || '').trim() === '好'));
                      const target = (inner.length ? inner : hits).pop();
                      target.click();
                      return 'clicked:' + (scope ? 'dialog' : 'page');
                    }
                    """, QUOTA_HINT_MARK);
            String outcome = result == null ? "no-result" : String.valueOf(result);
            if (outcome.startsWith("clicked")) {
                log.info("已点掉「剩余沟通机会」提示框（来源 {}），继续进入聊天页 | {}",
                        outcome.length() > 8 ? outcome.substring(8) : "?", jobContext);
                return true;
            }
            // 文案命中但没有「好」按钮：旧实现这里是静默 false，也正是查不出原因的地方。
            if (outcome.startsWith("no-btn")) {
                log.warn("命中「次沟通机会」提示但找不到可点的「好」按钮（{}），弹窗结构见下 | {}",
                        outcome, jobContext);
                try {
                    String html = String.valueOf(page.evaluate("""
                            () => {
                              const d = document.querySelector('.dialog-container, .dialog-con, [class*="dialog"]');
                              return d ? d.outerHTML.slice(0, 600) : 'NO-DIALOG-NODE';
                            }
                            """));
                    log.warn("弹窗 DOM（诊断用，前 600 字符）：{}", html);
                } catch (PlaywrightException ignored) {}
            }
            return false;
        } catch (PlaywrightException e) {
            log.debug("点掉提示框失败：{}", e.getMessage());
            return false;
        }
    }

    @Override
    public void close() {
        // 页面已被站点/浏览器关掉时，offPopup 会抛 TargetClosedError，
        // 而 close() 是在 try-with-resources 收尾时执行的——它一抛就会把
        // 真正的业务异常盖掉，日志里只剩一句 "has been closed"，没法定位。
        try {
            if (!origin.isClosed()) origin.offPopup(popupListener);
        } catch (PlaywrightException closeError) {
            log.debug("注销弹窗监听失败（页面已关闭）：{}", closeError.getMessage());
        }
        // 只清理由当前岗位点击产生的新窗口，不影响其他招聘平台标签页。
        for (Page popup : popups) closePage(popup);
        closePage(origin);
    }

    private void closePage(Page page) {
        try {
            if (!page.isClosed()) page.close();
        } catch (PlaywrightException error) {
            log.debug("关闭本轮聊天页失败：{}", error.getMessage());
        }
    }
}
