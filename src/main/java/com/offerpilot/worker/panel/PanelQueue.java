package com.offerpilot.worker.panel;

import com.microsoft.playwright.Page;

import java.util.Deque;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

/**
 * 远程画面面板的请求队列。
 *
 * <p><b>为什么要有这个队列，而不是直接 callOnPlaywright。</b>
 * Playwright 的 Page 只能在自己的线程上用，所以面板的截图/点击必须落到该平台专属的
 * 单线程执行器上。但投递任务一跑就是几十分钟，整个任务占据了那个执行器——面板请求
 * 排进去只能等投递结束，画面永远是黑屏；而恰好"撞上验证页"这种最需要看画面的时刻，
 * 线程正卡在 {@code waitForVerify} 的等待循环里。</p>
 *
 * <p>所以这里换一种调度：请求先入队，然后由两条路径消费——
 * <ol>
 *   <li><b>空闲时</b>：入队后踢一脚执行器，线程空着就立刻 drain，延迟约一次提交；</li>
 *   <li><b>忙时</b>：投递流程里的等待（岗位间隔、批次休整、验证页等待）都会走
 *       {@code RiskGuard.sleepInterruptible}，那里按 1 秒切片轮询，每片顺手 drain 一次。
 *       线程本来就停在那儿不干活，借这一秒把画面刷新掉，既不打断投递也不额外发请求。</li>
 * </ol>
 * </p>
 *
 * <p><b>过期丢弃。</b>请求带 TTL：HTTP 那边已经超时返回了，任务就不该再执行——
 * 否则用户点了一下没看到反应，几秒后画面突然跳一下，甚至误触到别的位置。</p>
 */
public final class PanelQueue {

    /** 面板操作：在 Playwright 线程上拿到当前页，执行并返回结果 */
    @FunctionalInterface
    public interface PanelAction<T> {
        T run(Page page) throws Exception;
    }

    private static final Map<String, Deque<Entry>> QUEUES = new ConcurrentHashMap<>();

    /** 入队后用来"踢一脚"的回调，由 PlaywrightManager 注册，指向该平台的执行器 */
    private static final Map<String, Runnable> KICKERS = new ConcurrentHashMap<>();

    private static final class Entry {
        final long createdAt;
        final long ttlMs;
        final Function<Page, Object> body;
        final CompletableFuture<Object> sink;

        Entry(long ttlMs, Function<Page, Object> body, CompletableFuture<Object> sink) {
            this.createdAt = System.currentTimeMillis();
            this.ttlMs = ttlMs;
            this.body = body;
            this.sink = sink;
        }

        boolean expired() {
            return System.currentTimeMillis() - createdAt > ttlMs;
        }
    }

    private PanelQueue() {
    }

    private static Deque<Entry> queue(String platform) {
        return QUEUES.computeIfAbsent(platform, k -> new ConcurrentLinkedDeque<>());
    }

    /** 注册"踢一脚"回调（线程空闲时用它立刻触发 drain） */
    public static void installKicker(String platform, Runnable kicker) {
        KICKERS.put(platform, kicker);
    }

    /**
     * 提交一个面板操作并等待结果。
     *
     * @param timeoutMs 超时上限，同时也是任务 TTL：超时后队列里的这一条会被丢弃
     * @throws TimeoutException 平台正忙、排不上队
     */
    @SuppressWarnings("unchecked")
    public static <T> T call(String platform, PanelAction<T> action, long timeoutMs) throws Exception {
        CompletableFuture<Object> sink = new CompletableFuture<>();
        Entry entry = new Entry(timeoutMs, page -> {
            try {
                return sink.complete(action.run(page));
            } catch (Throwable t) {
                sink.completeExceptionally(t);
                return null;
            }
        }, sink);

        queue(platform).addLast(entry);

        Runnable kicker = KICKERS.get(platform);
        if (kicker != null) {
            try {
                kicker.run();
            } catch (Exception ignore) {
                // 执行器可能正在被看门狗替换，踢不出去就算了，等待间隙还会再 drain
            }
        }

        try {
            return (T) sink.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            // 标记失败，避免任务稍后被执行时产生"迟到的副作用"
            sink.completeExceptionally(e);
            throw new TimeoutException("平台正忙，画面请求超时");
        }
    }

    /**
     * 在 Playwright 线程上消费队列。必须在持有该平台 Page 的线程里调用。
     *
     * @return 实际执行了多少条
     */
    public static int drain(String platform, Page page) {
        Deque<Entry> q = QUEUES.get(platform);
        if (q == null || q.isEmpty()) {
            return 0;
        }
        int ran = 0;
        Entry entry;
        while ((entry = q.pollFirst()) != null) {
            if (entry.expired()) {
                entry.sink.completeExceptionally(new TimeoutException("面板请求已过期"));
                continue;
            }
            try {
                entry.body.apply(page);
                ran++;
            } catch (Throwable t) {
                // 单条失败（页面正在导航等）不影响后面的请求
            }
        }
        return ran;
    }

    /** 页面不可用时统一失败掉等待中的请求，让前端立刻拿到错误而不是干等超时 */
    public static void failPending(String platform, String reason) {
        Deque<Entry> q = QUEUES.get(platform);
        if (q == null) {
            return;
        }
        Entry entry;
        while ((entry = q.pollFirst()) != null) {
            entry.sink.completeExceptionally(new IllegalStateException(reason));
        }
    }
}
