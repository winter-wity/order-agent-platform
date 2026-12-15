package com.fitllm.orderagent.controller;

import com.fitllm.orderagent.common.ApiResponse;
import com.fitllm.orderagent.service.OrderWriteService;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 订单写入接口（与统计读链路形成完整读写闭环，支撑事务、防超卖、幂等与缓存失效验证）。
 */
@RestController
@RequestMapping("/api/orders")
public class OrderWriteController {

    private final OrderWriteService orderWriteService;

    public OrderWriteController(OrderWriteService orderWriteService) {
        this.orderWriteService = orderWriteService;
    }

    @PostMapping("/create")
    public ApiResponse<OrderWriteService.CreateOrderResult> createOrder(
            @RequestBody OrderWriteService.CreateOrderCommand command) {
        return ApiResponse.success(orderWriteService.createOrder(command));
    }
}
