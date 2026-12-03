package com.offerpilot.application.controller;

import com.offerpilot.application.service.DeliveryStatsService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 仪表盘统计接口：一次请求拿到三平台的投递数量与当前状态。
 *
 * <p>前端每 5 秒轮询一次。之所以做成单接口而不是让页面分别打三个 {@code /status}：
 * 三个平台的 {@code getStatus()} 会消费"中断"标记，且统计口径（今日/累计）本来就要
 * 跨表聚合，分开查反而更容易前后不一致。</p>
 */
@RestController
@RequestMapping("/api/stats")
@CrossOrigin(origins = "*")
@RequiredArgsConstructor
public class StatsController {

    private final DeliveryStatsService deliveryStatsService;

    /** GET - 投递数量 + 当前状态 */
    @GetMapping("/overview")
    public Map<String, Object> overview() {
        return deliveryStatsService.overview();
    }
}
