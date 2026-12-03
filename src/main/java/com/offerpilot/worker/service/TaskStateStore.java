package com.offerpilot.worker.service;

import com.offerpilot.application.service.PlatformStateStore;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 任务运行状态持久化（公共 API 稳定，内部改走结构化表）。
 *
 * <p><b>要解决的问题：</b>各平台 service 的 {@code isRunning} 是纯内存的
 * {@code volatile boolean}，进程一重启必然归 false。而前端按钮是按
 * {@code /status} 返回的 isRunning 渲染的——"停掉服务再起来"之后按钮会无声变回
 * 「开始投递」，用户不知道上次是正常跑完、被风控中断、还是被进程重启打断。</p>
 *
 * <p><b>做法：</b>把每个平台最近一次运行的状态落进 {@code platform_run_state} 表
 * （2026-12-03 从通用 config 表的管道字符串迁来，字段独立、reason 不再转义）。
 * 应用启动时若发现上次停在 {@code running}，改判为 {@code interrupted} 并保留时间戳。</p>
 *
 * <p>本类保留全部原有公共方法签名与 {@link RunState} 结构，调用方零改动。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TaskStateStore {

    private final PlatformStateStore store;

    /** 状态：正在运行 */
    public static final String STATE_RUNNING = "running";
    /** 状态：正常结束 */
    public static final String STATE_FINISHED = "finished";
    /** 状态：被用户手动点了「停止投递」 */
    public static final String STATE_STOPPED = "stopped";
    /** 状态：被进程重启等异常方式打断 */
    public static final String STATE_INTERRUPTED = "interrupted";

    private static final String[] PLATFORMS = {"boss", "liepin", "zhilian"};

    /** 各平台本次运行是否已被启动自检标记为"上次是中断"（每个进程只提示一次） */
    private final Map<String, Boolean> interruptedNotified = new ConcurrentHashMap<>();

    /** 启动自检：把上次残留的 running 改判为 interrupted */
    @PostConstruct
    public void recoverStaleRunningState() {
        for (String platform : PLATFORMS) {
            try {
                RunState st = read(platform);
                if (st == null || !STATE_RUNNING.equals(st.state)) {
                    continue;
                }
                log.warn("[{}] 检测到上次任务停留在运行中（进程被重启打断），已改判为 interrupted", platform);
                write(platform, STATE_INTERRUPTED, st.startedAt, System.currentTimeMillis(),
                        "上次任务被进程重启打断");
                interruptedNotified.put(platform, Boolean.TRUE);
            } catch (Exception e) {
                log.debug("[{}] 启动自检读取任务状态失败：{}", platform, e.getMessage());
            }
        }
    }

    /** 任务开始：标记 running */
    public void markRunning(String platform) {
        try {
            write(platform, STATE_RUNNING, System.currentTimeMillis(), 0L, "");
            interruptedNotified.remove(platform);
        } catch (Exception e) {
            log.debug("[{}] 写入运行状态失败：{}", platform, e.getMessage());
        }
    }

    /** 任务结束：标记 finished 并记录收尾原因 */
    public void markFinished(String platform, String reason) {
        markFinished(platform, STATE_FINISHED, reason);
    }

    /** 任务结束，并显式指定收尾状态（区分自然跑完 / 手动停止） */
    public void markFinished(String platform, String state, String reason) {
        try {
            RunState st = read(platform);
            long startedAt = st != null && st.startedAt > 0 ? st.startedAt : System.currentTimeMillis();
            write(platform, state, startedAt, System.currentTimeMillis(), reason);
        } catch (Exception e) {
            log.debug("[{}] 写入结束状态失败：{}", platform, e.getMessage());
        }
    }

    /** 本次进程启动后，该平台的上次运行是否属于"被打断"（读取后即消费，只返回一次 true） */
    public boolean consumeInterruptedFlag(String platform) {
        return Boolean.TRUE.equals(interruptedNotified.remove(platform));
    }

    /** 读取上一次的运行状态（供 /status 暴露给前端） */
    public RunState lastRun(String platform) {
        try {
            return read(platform);
        } catch (Exception e) {
            return null;
        }
    }

    // ===== 内部：委托结构化存储 =====

    private void write(String platform, String state, long startedAt, long finishedAt, String reason) {
        store.saveRunState(platform, state, startedAt, finishedAt, reason);
    }

    private RunState read(String platform) {
        PlatformStateStore.RunState src = store.readRunState(platform);
        if (src == null) {
            return null;
        }
        RunState st = new RunState();
        st.state = src.state;
        st.startedAt = src.startedAt;
        st.finishedAt = src.finishedAt;
        st.reason = src.reason;
        return st;
    }

    /** 一次运行的快照（保持原有结构） */
    public static class RunState {
        public String state;
        public long startedAt;
        public long finishedAt;
        public String reason;
    }
}
