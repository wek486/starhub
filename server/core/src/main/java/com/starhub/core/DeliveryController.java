package com.starhub.core;

import com.starhub.common.ApiResponse;
import java.time.Duration;
import java.util.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;
import static org.springframework.http.HttpStatus.*;

@RestController
class DeliveryController {
    private final Errands errands;
    private final JdbcTemplate db;
    private final StringRedisTemplate redis;
    private final ObjectMapper json;

    DeliveryController(Errands errands,JdbcTemplate db,StringRedisTemplate redis,ObjectMapper json) {
        this.errands=errands;
        this.db=db;
        this.redis=redis;
        this.json=json;
    }

    @PostMapping("/internal/dining/dispatch")
    ApiResponse<String> dispatch(@RequestBody Errands.Dispatch form,@RequestAttribute String requestId) {
        return ApiResponse.ok(errands.dispatch(form,requestId),requestId);
    }

    record Status(String id,String state,int epoch,Long runnerId) {}

    @PostMapping("/internal/dining/status")
    ApiResponse<List<Status>> status(@RequestBody List<Long> ids,@RequestAttribute String requestId) {
        if (ids.isEmpty() || ids.size()>100) throw new ResponseStatusException(BAD_REQUEST,"批次大小无效");
        return ApiResponse.ok(db.query("SELECT id,state,epoch,runner_id FROM errand_task WHERE request_id LIKE 'dining:%' AND id IN ("+
                String.join(",",Collections.nCopies(ids.size(),"?"))+")",
                (r,n)->new Status(r.getString(1),r.getString(2),r.getInt(3),r.getObject(4,Long.class)),ids.toArray()),requestId);
    }

    record Fix(int epoch,Double latitude,Double longitude) {}
    record Position(double latitude,double longitude,long updatedAt) {}

    static String locationKey(Errands.Errand e,boolean write,int epoch) {
        if (!e.dining() || !"PICKED_UP".equals(e.state()) ||
                !(write?"runner":"requester").equals(e.role()) || (write && e.epoch()!=epoch))
            throw new ResponseStatusException(CONFLICT,"仅当前配送员和顾客可在取货后、送达前共享位置");
        return "starhub:dining:location:"+e.id()+":"+e.epoch();
    }

    @PostMapping("/api/v1/errands/{id}/location")
    ApiResponse<Boolean> share(@AuthenticationPrincipal StudentSession student,@PathVariable long id,
                               @RequestBody Fix fix,@RequestAttribute String requestId) {
        String key=locationKey(errands.detail(student.userId(),id),true,fix.epoch());
        if (fix.latitude()==null && fix.longitude()==null) {
            redis.delete(key);
        } else {
            if (fix.latitude()==null || fix.longitude()==null || !(Math.abs(fix.latitude())<=90 && Math.abs(fix.longitude())<=180))
                throw new ResponseStatusException(BAD_REQUEST,"无效坐标");
            var point=new Position(fix.latitude(),fix.longitude(),System.currentTimeMillis());
            redis.opsForValue().set(key,json.writeValueAsString(point),Duration.ofSeconds(35));
        }
        return ApiResponse.ok(true,requestId);
    }

    @GetMapping("/api/v1/errands/{id}/location")
    ApiResponse<Position> locate(@AuthenticationPrincipal StudentSession student,@PathVariable long id,
                                 @RequestAttribute String requestId) {
        String key=locationKey(errands.detail(student.userId(),id),false,0);
        String data=redis.opsForValue().get(key);
        return ApiResponse.ok(data==null?null:json.readValue(data,Position.class),requestId);
    }
}
