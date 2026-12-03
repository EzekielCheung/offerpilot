package com.offerpilot.worker.service;

import com.offerpilot.worker.dto.JobProgressMessage;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 每个平台"最后一条进度消息"的内存快照，供仪表盘的「当前投递状态」使用。
 *
 * <p>为什么需要它：{@code /status} 只有"是否在跑 + 上次怎么结束的"，
 * 没有"此刻在干什么"（正在投递哪个岗位、刚跳过了什么）。这些信息原本只存在于
 * SSE 流和控制台日志里，页面上看不到 —— 用户只能盯着终端刷屏。</p>
 *
 * <p>只存在内存里，进程重启即清空：它是"实时状态"，不是历史记录，
 * 历史投递结果仍然在 {@code *_data} 表和任务状态里。</p>
 */
@Component
public class LiveActivityStore {

    /** 消息里可能带公司/岗位长文本，展示框放不下，超过这个长度就截断 */
    private static final int MAX_LENGTH = 160;

    private final Map<String, Entry> latest = new ConcurrentHashMap<>();

    /** 记录一条进度消息（忽略空消息，避免把状态刷成空白） */
    public void record(JobProgressMessage message) {
        if (message == null) {
            return;
        }
        record(message.getPlatform(), message.getType(), message.getMessage());
    }

    public void record(String platform, String type, String message) {
        if (platform == null || message == null) {
            return;
        }
        String text = message.trim();
        if (text.isEmpty()) {
            return;
        }
        // 多行消息只留首行：状态框是单行展示，换行会把布局撑开
        int lineBreak = text.indexOf('\n');
        if (lineBreak > 0) {
            text = text.substring(0, lineBreak);
        }
        if (text.length() > MAX_LENGTH) {
            text = text.substring(0, MAX_LENGTH) + "…";
        }
        latest.put(platform, new Entry(type == null ? "info" : type, text, System.currentTimeMillis()));
    }

    /** 平台换任务/退出登录时清掉，别让上一轮的消息冒充当前状态 */
    public void clear(String platform) {
        if (platform != null) {
            latest.remove(platform);
        }
    }

    /** 返回 null 表示该平台还没有任何进度消息 */
    public Map<String, Object> snapshot(String platform) {
        Entry entry = latest.get(platform);
        if (entry == null) {
            return null;
        }
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("type", entry.type);
        snapshot.put("message", entry.message);
        snapshot.put("at", entry.at);
        return snapshot;
    }

    private record Entry(String type, String message, long at) {
    }
}
