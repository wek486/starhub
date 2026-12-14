package com.starhub.core;

import com.starhub.common.ApiResponse;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
public class OrderController {
    private final TradeOrders service;

    public OrderController(TradeOrders service) {
        this.service = service;
    }

    @PostMapping("/orders")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<TradeOrders.Order> reserve(@AuthenticationPrincipal StudentSession student,
            @RequestHeader(name="Idempotency-Key", required=false) String key,
            @RequestBody TradeOrders.Reserve form, @RequestAttribute String requestId) {
        return ApiResponse.ok(service.reserve(student.userId(),key,form,requestId),requestId);
    }

    @PostMapping("/orders/{id}/{action:cancel|handover|confirm}")
    public ApiResponse<TradeOrders.Order> act(@AuthenticationPrincipal StudentSession student,
            @PathVariable long id, @PathVariable String action,
            @RequestHeader(name="Idempotency-Key", required=false) String key,
            @RequestBody(required=false) TradeOrders.Action body, @RequestAttribute String requestId) {
        return ApiResponse.ok(service.act(student.userId(),id,action,key,body,requestId),requestId);
    }

    @GetMapping("/orders/{id}")
    public ApiResponse<TradeOrders.Order> detail(@AuthenticationPrincipal StudentSession student,
            @PathVariable long id,@RequestAttribute String requestId) {
        return ApiResponse.ok(service.detail(student.userId(),id),requestId);
    }

    @GetMapping("/me/orders")
    public ApiResponse<List<TradeOrders.Order>> mine(@AuthenticationPrincipal StudentSession student,
            @RequestParam(defaultValue="buyer") String side,@RequestAttribute String requestId) {
        return ApiResponse.ok(service.mine(student.userId(),side),requestId);
    }
}
