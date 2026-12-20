package com.starhub.im;

import com.starhub.common.ApiResponse;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.*;

@FeignClient(name="starhub-marketing",url="${starhub.marketing.url}")
interface OrderDirectory {
    record Access(String room,String role) {}

    @GetMapping("/internal/marketing/order-chat/{ref}")
    ApiResponse<Access> check(@RequestHeader("X-Internal-Key") String key,
                              @RequestHeader("X-Operator-Id") long user,@PathVariable("ref") String ref);
}
