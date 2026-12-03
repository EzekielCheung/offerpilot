package com.offerpilot.worker.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 断点续跑闸门（DeliveryPauseGate）的并发行为。
 *
 * <p>盯三个最容易出错、而且出错后很难从日志看出来的场景：</p>
 * <ul>
 *   <li>暂停中的 worker 线程必须真的阻塞，而不是"标志位变了但继续跑"；</li>
 *   <li>恢复后要能自动放行，不需要重新点开始；</li>
 *   <li>暂停期间点停止必须立即打断——否则用户停不掉任务，只能杀进程。</li>
 * </ul>
 */
class DeliveryPauseGateTest {

    @Test
    @DisplayName("未暂停时闸门立即放行，不打心跳")
    void notPausedPassesThrough() {
        DeliveryPauseGate gate = new DeliveryPauseGate();
        AtomicInteger heartbeats = new AtomicInteger();
        boolean[] reached = {false};

        gate.awaitIfPaused("boss", () -> false, heartbeats::incrementAndGet);
        reached[0] = true;

        assertTrue(reached[0]);
        assertEquals(0, heartbeats.get());
    }

    @Test
    @DisplayName("暂停时阻塞，恢复后自动放行且期间持续打心跳")
    void pauseBlocksThenResumeReleases() throws Exception {
        DeliveryPauseGate gate = new DeliveryPauseGate();
        CountDownLatch enteredWait = new CountDownLatch(1);
        AtomicBoolean released = new AtomicBoolean(false);
        AtomicInteger heartbeats = new AtomicInteger();

        Thread worker = new Thread(() -> {
            // 用 heartbeat 回调反向通知"已进入等待循环"
            gate.awaitIfPaused("boss", () -> false, () -> {
                heartbeats.incrementAndGet();
                enteredWait.countDown();
            });
            released.set(true);
        }, "test-worker");
        gate.pause("boss");
        worker.start();

        // worker 应进入等待且不自行放行
        assertTrue(enteredWait.await(2, TimeUnit.SECONDS), "worker 未进入暂停等待");
        Thread.sleep(1100); // 跨过至少 2 个 500ms tick
        assertFalse(released.get(), "暂停期间不应放行");
        assertTrue(heartbeats.get() >= 2, "暂停期间应持续打心跳，实际 " + heartbeats.get());

        gate.resume("boss");
        worker.join(3000);
        assertTrue(released.get(), "恢复后 worker 应被放行");
        assertFalse(gate.isPaused("boss"));
    }

    @Test
    @DisplayName("暂停期间收到停止指令立即放行")
    void stopInterruptsPause() throws Exception {
        DeliveryPauseGate gate = new DeliveryPauseGate();
        AtomicBoolean shouldStop = new AtomicBoolean(false);
        AtomicBoolean released = new AtomicBoolean(false);

        Thread worker = new Thread(() -> {
            gate.awaitIfPaused("boss", shouldStop::get, () -> {});
            released.set(true);
        }, "test-worker");
        gate.pause("boss");
        worker.start();
        Thread.sleep(200);

        assertFalse(released.get());
        shouldStop.set(true); // 模拟用户点停止
        worker.join(3000);
        assertTrue(released.get(), "停止指令必须能打断暂停");
    }

    @Test
    @DisplayName("各平台暂停态互相独立")
    void platformsAreIndependent() {
        DeliveryPauseGate gate = new DeliveryPauseGate();
        gate.pause("boss");
        assertTrue(gate.isPaused("boss"));
        assertFalse(gate.isPaused("liepin"));
        assertFalse(gate.isPaused("zhilian"));
        gate.resume("boss");
        assertFalse(gate.isPaused("boss"));
    }

    @Test
    @DisplayName("clear 复位暂停态与计时，避免残留到下一轮")
    void clearResetsState() {
        DeliveryPauseGate gate = new DeliveryPauseGate();
        gate.pause("boss");
        assertTrue(gate.pausedForMillis("boss") >= 0);
        gate.clear("boss");
        assertFalse(gate.isPaused("boss"));
        assertEquals(0L, gate.pausedForMillis("boss"));
    }
}
