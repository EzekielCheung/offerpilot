package com.offerpilot.worker.utils;

import com.offerpilot.application.service.ConfigService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 风控参数配置（可热更新，无需重编译）。
 *
 * <p><b>为什么要外置（2026-12-03）：</b>RiskGuard 里那些间隔/批量值原先全是
 * {@code static final} 常量，而注释里记满了"11-27 撞验证→调大、11-28 又撞→再调大"
 * 的实测过程。这类参数必须能按站点现状随时调，改一次要改代码+重编译+重启，
 * 既不现实也容易把上一轮的教训覆盖掉。现在统一放 config 表，键前缀
 * {@code RISK_}，缺省值保留在代码里兜底（数据库里没配/配错了都不会让投递失控）。</p>
 *
 * <p><b>热更新粒度：</b>三个 worker 都是 prototype，每轮 new 一个新 RiskGuard，
 * 构造时读一次配置 → 下一轮自动生效。不用额外的刷新线程或 TTL 缓存。
 * 正在跑的那一轮不中途改参数，避免"投一半节奏突然变了"这种更难排查的行为。</p>
 *
 * <p><b>读取容错：</b>config 表值非法（非数字、负数、0）时一律回落默认值并打 warn——
 * 风控参数配错了宁可保守，也不能变成 0 间隔狂发请求。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RiskConfig {

    private final ConfigService configService;

    /** config 表键前缀 */
    private static final String PREFIX = "RISK_";

    // ===== 键名（供前端/接口直接引用）=====
    public static final String KEY_JOB_WAIT_MIN = "RISK_JOB_WAIT_MIN_MS";
    public static final String KEY_JOB_WAIT_MAX = "RISK_JOB_WAIT_MAX_MS";
    public static final String KEY_PAGE_WAIT_MIN = "RISK_PAGE_WAIT_MIN_MS";
    public static final String KEY_PAGE_WAIT_MAX = "RISK_PAGE_WAIT_MAX_MS";
    public static final String KEY_KEYWORD_WAIT_MIN = "RISK_KEYWORD_WAIT_MIN_MS";
    public static final String KEY_KEYWORD_WAIT_MAX = "RISK_KEYWORD_WAIT_MAX_MS";
    public static final String KEY_BATCH_SIZE = "RISK_BATCH_SIZE";
    public static final String KEY_BATCH_REST_MIN = "RISK_BATCH_REST_MIN_MS";
    public static final String KEY_BATCH_REST_MAX = "RISK_BATCH_REST_MAX_MS";
    public static final String KEY_FAIL_THRESHOLD = "RISK_FAIL_BACKOFF_THRESHOLD";
    public static final String KEY_FAIL_BACKOFF_MS = "RISK_FAIL_BACKOFF_MS";
    public static final String KEY_STRICT_JOB_MIN = "RISK_STRICT_JOB_WAIT_MIN_MS";
    public static final String KEY_STRICT_JOB_MAX = "RISK_STRICT_JOB_WAIT_MAX_MS";
    public static final String KEY_STRICT_BATCH_SIZE = "RISK_STRICT_BATCH_SIZE";
    public static final String KEY_SCAN_MIN = "RISK_SCAN_WAIT_MIN_MS";
    public static final String KEY_SCAN_MAX = "RISK_SCAN_WAIT_MAX_MS";

    /** 一次性把全部风控参数读进 map，减少单轮多次查库 */
    public Map<String, String> snapshot() {
        return configService.getAllConfigsAsMap();
    }

    /** 从快照里取整数；缺失/非法/非正数回落默认值 */
    public static int intFrom(Map<String, String> snapshot, String key, int defaultValue) {
        String raw = snapshot.get(key);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        try {
            int v = Integer.parseInt(raw.trim());
            if (v <= 0) {
                log.warn("风控配置 {} = {} 非正数，回落默认值 {}", key, raw, defaultValue);
                return defaultValue;
            }
            return v;
        } catch (NumberFormatException e) {
            log.warn("风控配置 {} = '{}' 不是合法整数，回落默认值 {}", key, raw, defaultValue);
            return defaultValue;
        }
    }

    /** 从快照里取长整数；缺失/非法/非正数回落默认值 */
    public static long longFrom(Map<String, String> snapshot, String key, long defaultValue) {
        String raw = snapshot.get(key);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        try {
            long v = Long.parseLong(raw.trim());
            if (v <= 0) {
                log.warn("风控配置 {} = {} 非正数，回落默认值 {}", key, raw, defaultValue);
                return defaultValue;
            }
            return v;
        } catch (NumberFormatException e) {
            log.warn("风控配置 {} = '{}' 不是合法整数，回落默认值 {}", key, raw, defaultValue);
            return defaultValue;
        }
    }

    /** 供接口展示：列出所有风控键的当前值（没配的显示代码默认值） */
    public Map<String, String> currentValues() {
        Map<String, String> all = snapshot();
        Map<String, String> result = new java.util.LinkedHashMap<>();
        putIfPresent(result, all, KEY_JOB_WAIT_MIN, RiskGuard.JOB_WAIT_MIN_MS);
        putIfPresent(result, all, KEY_JOB_WAIT_MAX, RiskGuard.JOB_WAIT_MAX_MS);
        putIfPresent(result, all, KEY_PAGE_WAIT_MIN, RiskGuard.PAGE_WAIT_MIN_MS);
        putIfPresent(result, all, KEY_PAGE_WAIT_MAX, RiskGuard.PAGE_WAIT_MAX_MS);
        putIfPresent(result, all, KEY_KEYWORD_WAIT_MIN, RiskGuard.KEYWORD_WAIT_MIN_MS);
        putIfPresent(result, all, KEY_KEYWORD_WAIT_MAX, RiskGuard.KEYWORD_WAIT_MAX_MS);
        putIfPresent(result, all, KEY_BATCH_SIZE, RiskGuard.BATCH_SIZE);
        putIfPresent(result, all, KEY_BATCH_REST_MIN, RiskGuard.BATCH_REST_MIN_MS);
        putIfPresent(result, all, KEY_BATCH_REST_MAX, RiskGuard.BATCH_REST_MAX_MS);
        putIfPresent(result, all, KEY_FAIL_THRESHOLD, RiskGuard.FAIL_BACKOFF_THRESHOLD);
        putIfPresent(result, all, KEY_FAIL_BACKOFF_MS, RiskGuard.FAIL_BACKOFF_MS);
        putIfPresent(result, all, KEY_STRICT_JOB_MIN, RiskGuard.STRICT_JOB_WAIT_MIN_MS);
        putIfPresent(result, all, KEY_STRICT_JOB_MAX, RiskGuard.STRICT_JOB_WAIT_MAX_MS);
        putIfPresent(result, all, KEY_STRICT_BATCH_SIZE, RiskGuard.STRICT_BATCH_SIZE);
        putIfPresent(result, all, KEY_SCAN_MIN, RiskGuard.STRICT_SCAN_WAIT_MIN_MS);
        putIfPresent(result, all, KEY_SCAN_MAX, RiskGuard.STRICT_SCAN_WAIT_MAX_MS);
        return result;
    }

    private static void putIfPresent(Map<String, String> out, Map<String, String> all,
                                     String key, long defaultOrCodeValue) {
        String raw = all.get(key);
        out.put(key, raw == null || raw.isBlank() ? String.valueOf(defaultOrCodeValue) : raw);
    }
}
