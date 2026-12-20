package com.starhub.core;

import com.starhub.common.ApiResponse;
import com.starhub.common.HandoffCodes;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

@RestController
class DeliveryCodes {
    private final String key;
    private final StringRedisTemplate redis;

    private final JdbcTemplate db;
    DeliveryCodes(@Value("${STARHUB_INTERNAL_KEY}") String key,StringRedisTemplate redis,JdbcTemplate db) {
        this.db=db;
        this.key=key;
        this.redis=redis;
    }

    void verify(Errands.Errand e,String action,String code) {
        String attempts="starhub:handoff:"+action+":"+e.id()+":"+e.epoch();
        long n=redis.opsForValue().increment(attempts);
        if (n==1) redis.expire(attempts,Duration.ofMinutes(1));
        if (n>6) throw new ResponseStatusException(TOO_MANY_REQUESTS,"尝试过多，请稍后重试");
        if (!HandoffCodes.matches(HandoffCodes.issue(key,action,e.id(),e.epoch()),code))
            throw new ResponseStatusException(BAD_REQUEST,"交接码不正确，请当面核对");
    }

    @GetMapping("/api/v1/errands/{id}/receipt-code")
    ApiResponse<String> receipt(@AuthenticationPrincipal StudentSession student,@PathVariable long id,
            @RequestAttribute String requestId) {
        var e=db.query("SELECT epoch FROM errand_task WHERE id=? AND requester_id=? AND state='PICKED_UP' AND request_id LIKE 'dining:%'",
            (r,n)->r.getInt(1),id,student.userId()).stream().findFirst()
            .orElseThrow(()->new ResponseStatusException(NOT_FOUND,"当前不可查看收货码"));
        return ApiResponse.ok(HandoffCodes.issue(key,"deliver",String.valueOf(id),e),requestId);
    }

}
