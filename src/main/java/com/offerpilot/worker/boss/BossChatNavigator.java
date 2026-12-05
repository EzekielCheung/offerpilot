package com.offerpilot.worker.boss;

import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.PlaywrightException;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** 岗位详情 → 已沟通确认框 → 聊天页。不在此处输入或发送消息。 */
@Slf4j
final class BossChatNavigator implements AutoCloseable {
    static final String INPUT = "div#chat-input.chat-input[contenteditable='true'], textarea.input-area";
    // 2026-10-21 从真实 Boss 页面 DOM 采集确认：两个沟通入口都可能出现此通知框。
    static final String GREET_CONFIRM = ".greet-boss-dialog:visible .greet-boss-footer a.sure-btn";
    // 先定位可见的“留在此页”，再取同时包含两个按钮的最近共同祖先。
    // 排除 body/html，不能退化为全页面点击同名的岗位按钮。
    static final String STAY = ":text-is('留在此页'):visible";
    static final String CONFIRM_CONTAINER =
            "xpath=ancestor::*[not(self::body or self::html) and .//*[normalize-space(.)='继续沟通']][1]";

    /**
     * Boss「剩余沟通机会」提示的识别词。
     * <p>点「立即沟通」后会弹一个只带「好」按钮的提示框，正文是
     * 「今天已与 M 位BOSS沟通，还剩 N 次沟通机会。」。它<b>不是</b>配额耗尽
     * （还剩 N 次说明还能投），所以不该走 {@code checkDailyLimit} 那套"结束整轮任务"；
     * 但它是一个盖住整个详情页的遮罩，聊天输入框永远等不到，
     * 表现就是 {@link #open} 干等 20 秒后打「等待聊天页超时」。</p>
     */
    static final String QUOTA_HINT_MARK = "次沟通机会";

    record Chat(Page page, Locator input, boolean repeat) {}

    private final Page origin;
    private final List<Page> popups = new ArrayList<>();
    private final Consumer<Page> popupListener = popups::add;

    /**
     * 本轮 {@link #open} 是否命中过「继续沟通」确认框 —— 也就是<b>该 BOSS 此前已沟通过</b>。
     *
     * <p><b>为什么必须单独暴露（2026-11-30）：</b>上层用详情页按钮文案判断是否已沟通
     * （{@code buttonText.contains("继续沟通")}），但实测这个文案<b>不可靠</b> ——
     * 对已沟通过的 BOSS，详情页按钮依然显示「立即沟通」，只有点下去之后站点才弹
     * 「继续沟通」确认框。于是 12-30 的线上结果是：{@code allow_repeat_chat = 0}
     * （用户明确关闭了重复沟通）的账号，当天 119 次投递<b>全部</b>命中了这个确认框、
     * <b>全部</b>被点了下去，等于一天内对 119 个已沟通过的 HR 重新发起沟通，
     * 既全部计入了"投递成功"占用日额度，也构成明显的异常行为特征。</p>
     *
     * <p>确认框才是"已沟通过"唯一可靠的证据，所以判定点必须前移到点击之前。</p>
     */
    private boolean detectedAlreadyChat = false;

    BossChatNavigator(Page origin) {
        this.origin = origin;
        origin.onPopup(popupListener);
    }

    /** 见 {@link #detectedAlreadyChat}：open 返回 null 后据此判断"该跳过"还是"该报错"。 */
    boolean isDetectedAlreadyChat() {
        return detectedAlreadyChat;
    }

    Chat open(Locator button, boolean repeat, boolean allowRepeat, Supplier<Boolean> stop, long timeoutMs) {
        if (stop != null && Boolean.TRUE.equals(stop.get())) return null;
        // 上层已从按钮文案认出"继续沟通"：同样是"该 BOSS 已沟通过"的证据，
        // 也要置标记，否则调用方只会把它当普通跳过、不进"连续已沟通"计数。
        if (repeat && !allowRepeat) {
            detectedAlreadyChat = true;
            return null;
        }
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        String entryUrl = origin.url();
        try {
            button.click(new Locator.ClickOptions().setTimeout(Math.min(timeoutMs, 5_000)));
        } catch (PlaywrightException navigationError) {
            log.debug("点击岗位按钮时发生页面切换，继续检查聊天入口：{}", navigationError.getMessage());
        }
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
        while (System.nanoTime() < deadline) {
            if (stop != null && Boolean.TRUE.equals(stop.get())) return null;
            long nowNanos = System.nanoTime();
            boolean checkHint = nowNanos >= nextHintCheckAt;
            if (checkHint) nextHintCheckAt = nowNanos + 400_000_000L;
            List<Page> candidates = new ArrayList<>(popups);
            if (candidates.stream().allMatch(Page::isClosed)) candidates.add(origin);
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
                    // 0) 先判聊天页是否已打开（2026-12-05 修）。
                    //    Boss 首次沟通时点「立即沟通」会自动把招呼语发出去，之后页面上
                    //    仍可能匹配到「继续沟通」字样（历史会话列表/按钮），旧顺序会把它
                    //    误判成"已沟通过"直接 return null —— 消息发出去了却没写库。
                    //    实测 12-05 有 61 次「正在投递」但 0 条「投递完成」，全是这个原因。
                    //    输入框可见可编辑 = 沟通已建立，优先级高于确认框判定。
                    boolean stillEntryPage = repeat && candidate == origin
                            && candidate.url().equals(entryUrl);
                    if (!stillEntryPage) {
                        Locator earlyInput = candidate.locator(INPUT).first();
                        if (earlyInput.isVisible()
                                && earlyInput.isEditable(new Locator.IsEditableOptions().setTimeout(500))) {
                            return new Chat(candidate, earlyInput, repeat);
                        }
                    }
                    Locator confirmation = !confirmed && System.nanoTime() < confirmationDeadline
                            ? findConfirmation(candidate) : null;
                    if (confirmation != null) {
                        // “已向BOSS发送消息”也是首次打招呼的结果通知，不能据此改成旧会话。
                        if (!confirmed) {
                            // 「继续沟通」确认框 = 该 BOSS 此前已沟通过。
                            // 必须在这里就判 allowRepeat：这是"已沟通过"唯一可靠的证据，
                            // 详情页按钮文案并不反映这个状态（见 detectedAlreadyChat 的说明）。
                            // 不允许重复沟通时立刻放弃本岗位，绝不点这个按钮 ——
                            // 点下去就是对已沟通过的 HR 重新发起沟通，会计入当日额度、并抬高风控特征。
                            detectedAlreadyChat = true;
                            if (!allowRepeat) {
                                log.info("命中「继续沟通」确认框，该 BOSS 此前已沟通过；"
                                        + "重复沟通开关为关闭，跳过本岗位（不会点击确认）");
                                return null;
                            }
                            confirmationPage = candidate;
                            confirmationUrl = candidate.url();
                            // 每次只点击一次；弹框仍在或跳转未完成时继续等待，不能发送。
                            confirmed = true;
                            long remainingMs = (confirmationDeadline - System.nanoTime()) / 1_000_000L;
                            if (remainingMs <= 0) continue;
                            try {
                                confirmation.click(new Locator.ClickOptions().setTimeout(remainingMs));
                            } catch (PlaywrightException clickError) {
                                log.warn("弹框确认未在1秒检测窗口内完成，跳过当前岗位");
                                return null;
                            }
                            log.info("已点击已沟通确认框内的【继续沟通】，等待聊天页跳转");
                        }
                        continue;
                    }
                    if (confirmed && candidate == confirmationPage && candidate.url().equals(confirmationUrl)) {
                        continue;
                    }
                    if (stillEntryPage) continue;
                    // 每轮新建定位器，避免导航后继续使用旧 frame 的输入框。
                    // （输入框判定已前移到本轮开头，这里只保留兜底：某些页面导航完成后
                    //  输入框才可编辑，前面那一次可能读不到。）
                    Locator input = candidate.locator(INPUT).first();
                    if (input.isVisible() && input.isEditable(new Locator.IsEditableOptions().setTimeout(500))) {
                        return new Chat(candidate, input, repeat);
                    }
                } catch (PlaywrightException navigationError) {
                    log.debug("聊天页正在切换，继续等待：{}", navigationError.getMessage());
                }
            }
            Page pump = !origin.isClosed() ? origin : popups.stream().filter(p -> !p.isClosed()).findFirst().orElse(null);
            if (pump == null) {
                // 所有窗口都没了：原本会一直 waitForTimeout 到总超时（20 秒），
                // 每个岗位白等一轮，几十个岗位就是十几分钟。
                log.warn("聊天页所有窗口都已关闭，放弃本岗位（不再空等超时）");
                return null;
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
                if (stop != null && Boolean.TRUE.equals(stop.get())) return null;
                // 重试窗口里同样要判「继续沟通」确认框：确认框可能晚于 1 秒窗口才出现，
                // 漏判就会走进"没进聊天页 → 当作配额/未知失败"，原因是错的；
                // 若此时被点下去，更是直接重犯"重复沟通"。
                for (Page candidate : new ArrayList<>(popups)) {
                    if (candidate.isClosed()) continue;
                    try {
                        Locator confirmation = findConfirmation(candidate);
                        if (confirmation != null) {
                            detectedAlreadyChat = true;
                            if (!allowRepeat) {
                                log.info("重试窗口内命中「继续沟通」确认框，该 BOSS 此前已沟通过；"
                                        + "重复沟通开关为关闭，跳过本岗位（不会点击确认）");
                                return null;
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
                            log.info("提示框点掉后重新进入聊天页成功");
                            return new Chat(candidate, input, repeat);
                        }
                    } catch (PlaywrightException ignored) {}
                }
                // 重试窗口里 detail 页（origin）也要扫，弹窗就在这一页上
                if (!origin.isClosed() && dismissQuotaHint(origin)) {
                    log.info("重试窗口内点掉详情页上的提示框");
                    continue;
                }
                try { origin.waitForTimeout(100); } catch (PlaywrightException ignored) {}
            }
        }
        log.warn("等待聊天页超时，未发送消息；请检查是否存在未识别的弹框");
        return null;
    }

    /**
     * 点掉「今天已与 M 位BOSS沟通，还剩 N 次沟通机会。」提示框。
     *
     * <p><b>为什么要单独处理（2026-11-28）：</b>用户截图里这个框带一个「好」按钮，
     * 文案含「今天」「沟通」但<b>不含</b>「上限/已满/用完」，所以
     * {@code checkDailyLimit} 正确地判定它「不是配额耗尽」——还剩 30 次说明还能投。
     * 但它是个全页遮罩：不点掉，聊天输入框永远不可见，
     * {@link #open} 只会干等 20 秒然后打「等待聊天页超时」，一个岗位白丢。</p>
     *
     * <p><b>不能按"点掉一切可见弹框"来写：</b>「继续沟通」确认框也带按钮，
     * 无差别点击会把确认框当成提示框点掉，反而进不去聊天页。
     * 所以只在正文命中 {@link #QUOTA_HINT_MARK} 时才动手，且只点文字确实是「好」的按钮。</p>
     *
     * <p><b>2026-11-29 重写实现方式（原来的版本点不掉）：</b>旧版本用
     * {@code page.locator("button, a")} 取前 40 个元素，逐个读 textContent 比对「好」。
     * 实测这个提示框<b>一次都没点掉过</b>（日志里「已点掉」出现 0 次），
     * 而连续 3 个岗位各空等 20 秒超时。两个原因：
     * <ul>
     *   <li>Boss 弹窗按钮常常是 {@code div/span}，压根不在 {@code button, a} 里；</li>
     *   <li>即使算 {@code a}，详情页按钮几十个，「好」很容易排到 40 个之外。</li>
     * </ul>
     * 而且失败是<b>静默</b>的（只在命中时打日志），所以一直查不出原因。
     * 现在改成在页面内一次性定位并 click：不受标签类型和数量上限限制，
     * 命中不到「好」按钮时打 warn + 弹窗结构，下次能直接定位。</p>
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
                log.info("已点掉「剩余沟通机会」提示框（来源 {}），继续进入聊天页",
                        outcome.length() > 8 ? outcome.substring(8) : "?");
                return true;
            }
            // 文案命中但没有「好」按钮：旧实现这里是静默 false，也正是查不出原因的地方。
            if (outcome.startsWith("no-btn")) {
                log.warn("命中「次沟通机会」提示但找不到可点的「好」按钮（{}），弹窗结构见下", outcome);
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

    private Locator findConfirmation(Page page) {
        Locator greetConfirm = page.locator(GREET_CONFIRM);
        if (greetConfirm.count() == 1 && greetConfirm.isVisible()
                && "继续沟通".equals(greetConfirm.textContent().trim())) return greetConfirm;
        Locator stays = page.locator(STAY);
        for (int i = 0; i < stays.count(); i++) {
            Locator container = stays.nth(i).locator(CONFIRM_CONTAINER);
            Locator confirm = container.getByText("继续沟通", new Locator.GetByTextOptions().setExact(true));
            if (confirm.count() == 1 && confirm.isVisible()) return confirm;
        }
        return null;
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
