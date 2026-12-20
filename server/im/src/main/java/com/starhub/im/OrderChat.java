package com.starhub.im;

import com.starhub.common.ApiResponse;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

/** Order rooms have changing membership. Reauthorize every read and send, without the listing cache. */
@RestController
@RequestMapping("/api/v1/im/orders/{ref}")
class OrderChat {
    private final JdbcTemplate db;
    private final OrderDirectory directory;
    private final String key;

    OrderChat(JdbcTemplate db,OrderDirectory directory,@Value("${STARHUB_INTERNAL_KEY}") String key) {
        this.db=db;
        this.directory=directory;
        this.key=key;
    }

    record Message(String id,String role,boolean mine,String text,Instant created) {}
    record Page(String room,List<Message> messages) {}
    record Send(String room,String clientId,String text) {}

    private OrderDirectory.Access check(long user,String ref) {
        if (!ref.matches("[a-f0-9]{64}|[1-9][0-9]{0,17}"))
            throw new ResponseStatusException(BAD_REQUEST,"订单编号无效");
        try {
            return directory.check(key,user,ref).data();
        } catch (feign.FeignException.Forbidden denied) {
            throw new ResponseStatusException(FORBIDDEN,"会话已结束或当前无权访问");
        } catch (RuntimeException unavailable) {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE,"暂时无法确认订单状态");
        }
    }

    @GetMapping
    ApiResponse<Page> history(@RequestAttribute(ImGuard.STUDENT) StudentToken.Student me,
                              @PathVariable String ref,@RequestAttribute String requestId) {
        var a=check(me.userId(),ref);
        var messages=db.query("""
            SELECT id,sender_role,sender_id,content,created_at FROM dining_message
            WHERE room=? ORDER BY id DESC LIMIT 100
            """,(r,n)->new Message(r.getString(1),r.getString(2),r.getLong(3)==me.userId(),r.getString(4),
                r.getObject(5,LocalDateTime.class).toInstant(ZoneOffset.UTC)),a.room());
        return ApiResponse.ok(new Page(a.room(),messages.reversed()),requestId);
    }

    @PostMapping
    ApiResponse<Boolean> send(@RequestAttribute(ImGuard.STUDENT) StudentToken.Student me,@PathVariable String ref,
                              @RequestBody Send form,@RequestAttribute String requestId) {
        var a=check(me.userId(),ref);
        if (!a.room().equals(form.room())) throw new ResponseStatusException(CONFLICT,"配送员已变更，请重新进入会话");
        if (form.clientId()==null || !form.clientId().matches("[a-zA-Z0-9_-]{8,64}") ||
                form.text()==null || form.text().isBlank() || form.text().length()>500)
            throw new ResponseStatusException(BAD_REQUEST,"请输入 1～500 字");
        db.update("""
            INSERT INTO dining_message(room,sender_id,sender_role,client_id,content,created_at)
            VALUES(?,?,?,?,?,UTC_TIMESTAMP(3)) ON DUPLICATE KEY UPDATE id=id
            """,a.room(),me.userId(),a.role(),form.clientId(),form.text().strip());
        boolean same=db.queryForObject("SELECT room,content FROM dining_message WHERE sender_id=? AND client_id=?",
                (r,n)->a.room().equals(r.getString(1)) && form.text().strip().equals(r.getString(2)),me.userId(),form.clientId());
        if (!same) throw new ResponseStatusException(CONFLICT,"请求编号已使用");
        return ApiResponse.ok(true,requestId);
    }
}
