package com.offerpilot.worker.service;

import com.offerpilot.application.service.ConfigService;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 任务运行状态持久化。
 *
 * <p><b>要解决的问题：</b>各平台 service 的 {@code isRunning} 是纯内存的
 * {@code volatile boolean}，进程一重启必然归 false。而前端按钮是按
 * {@code /status} 返回的 isRunning 渲染的——于是"停掉服务再起来"、
 * "改完配置重启"这些操作之后，按钮会无声地变回「开始投递」，
 * 用户完全不知道上次任务是正常跑完、被风控中断、还是被进程重启打断。
 * 实测 2026-11-26 一天里进程重启了 7 次，这种"按钮自己变回来"的感受主要来自这里。</p>
 *
 * <p><b>做法：</b>把每个平台最近一次运行的状态写进 config 表（键 {@code TASK_STATE_<platform>}），
 * 应用启动时若发现上次停在 {@code running}，说明是进程异常退出打断的，
 * 改写为 {@code interrupted} 并保留时间戳。前端读 {@code /status} 时就能拿到
 * "上次任务是 X 点被中断的"，而不是干巴巴一个"未运行"。</p>
 *
 * <p>存的是 config 表而不是新建表：这个仓库的建表脚本是 {@code sql.init.mode=never}
 * （库文件带表结构、不自动迁移），新增表在老库上会直接不存在；
 * config 表本身支持 upsert，零迁移成本。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TaskStateStore {

    private final ConfigService configService;

    /** 状态：正在运行 */
    public static final String STATE_RUNNING = "running";
    /** 状态：正常结束 */
    public static final String STATE_FINISHED = "finished";
    /** 状态：被用户手动点了「停止投递」 */
    public static final String STATE_STOPPED = "stopped";
    /** 状态：被进程重启等异常方式打断 */
    public static final String STATE_INTERRUPTED = "interrupted";

    private static final String KEY_PREFIX = "TASK_STATE_";
    /** 已知平台，启动自检时逐个扫一遍 */
    private static final String[] PLATFORMS = {"boss", "liepin", "zhilian"};

    /** 各平台本次运行是否已被启动自检标记为"上次是中断"（每个进程只提示一次） */
    private final Map<String, Boolean> interruptedNotified = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 启动自检：把上次残留的 {@code running} 改判为 {@code interrupted}。
     * <p>能在 {@code @PostConstruct} 里做，是因为前端轮询 {@code /status} 之前
     * 一定先经过了这里，不会出现"先报 running 再改口"的闪动。</p>
     */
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
                // 启动自检失败绝不能影响应用启动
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

    /** 任务结束：标记 finished 并记录收尾原因（截断，避免 config_value 过长） */
    public void markFinished(String platform, String reason) {
        markFinished(platform, STATE_FINISHED, reason);
    }

    /**
     * 任务结束，并显式指定收尾状态。
     *
     * <p><b>为什么要区分（2026-11-28）：</b>以前"自然跑完"和"用户点停止"都落成
     * {@code finished}，前端只看到 {@code isRunning=false}，一律渲染成「开始投递」。
     * 猎聘池子小、一轮 6 分钟就跑完，按钮每 6 分钟翻一次绿，
     * 用户完全分不清是"跑完了"还是"被停了"——这正是"经常停止投递"这个观感的来源。
     * 现在把 {@link #STATE_STOPPED} 单独记下来，前端就能显示第三种状态。</p>
     */
    public void markFinished(String platform, String state, String reason) {
        try {
            RunState st = read(platform);
            long startedAt = st != null && st.startedAt > 0 ? st.startedAt : System.currentTimeMillis();
            String r = reason == null ? "" : reason;
            if (r.length() > 120) {
                r = r.substring(0, 120);
            }
            write(platform, state, startedAt, System.currentTimeMillis(), r);
        } catch (Exception e) {
            log.debug("[{}] 写入结束状态失败：{}", platform, e.getMessage());
        }
    }

    /**
     * 本次进程启动后，该平台的上次运行是否属于"被打断"。
     * <p>只返回一次 true（读取后即消费），避免前端每 5 秒轮询都弹一次提示。</p>
     */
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

    // ===== 内部：<state>|<startedAt>|<finishedAt>|<reason> 的简单序列化 =====

    private void write(String platform, String state, long startedAt, long finishedAt, String reason) {
        String value = state + "|" + startedAt + "|" + finishedAt + "|" + (reason == null ? "" : reason);
        configService.updateConfig(KEY_PREFIX + platform, value);
    }

    private RunState read(String platform) {
        var entity = configService.getConfigByKey(KEY_PREFIX + platform);
        if (entity == null || entity.getConfigValue() == null || entity.getConfigValue().isBlank()) {
            return null;
        }
        String[] parts = entity.getConfigValue().split("\\|", 4);
        RunState st = new RunState();
        st.state = parts.length > 0 ? parts[0] : "";
        st.startedAt = parts.length > 1 ? parseLong(parts[1]) : 0L;
        st.finishedAt = parts.length > 2 ? parseLong(parts[2]) : 0L;
        st.reason = parts.length > 3 ? parts[3] : "";
        return st;
    }

    private static long parseLong(String s) {
        try {
            return Long.parseLong(s.trim());
        } catch (Exception e) {
            return 0L;
        }
    }

    /** 一次运行的快照 */
    public static class RunState {
        public String state;
        public long startedAt;
        public long finishedAt;
        public String reason;
    }
}
