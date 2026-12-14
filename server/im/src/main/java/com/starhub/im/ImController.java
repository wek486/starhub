package com.starhub.im;

import com.starhub.common.ApiResponse;
import com.starhub.im.Views.*;
import java.util.List;
import org.springframework.web.bind.annotation.*;

/**
 * HTTP API of the chat. Every endpoint except health requires a Core access token (see {@link ImGuard});
 * the acting user always comes from that token.
 * <pre>
 * POST /api/v1/conversations                      {listingId}                → conversation (created: true|false)
 * GET  /api/v1/conversations?limit=50             conversations of my campus, latest activity first
 * GET  /api/v1/conversations/{id}                 one conversation with live listing facts and canSend
 * GET  /api/v1/conversations/{id}/messages?afterSeq=0&limit=50   ascending page after afterSeq (sync)
 * GET  /api/v1/conversations/{id}/messages?beforeSeq=91&limit=30 history page before beforeSeq (ascending)
 * POST /api/v1/conversations/{id}/messages        {clientMsgId, type: TEXT|LISTING_CARD, body} → {message, replayed}
 * POST /api/v1/conversations/{id}/read            {readSeq}                  → {readSeq, unread}
 * GET  /api/v1/im/unread                          {total, conversations}
 * POST /api/v1/im/tickets                         one-time socket ticket
 * GET  /api/v1/im/health                          public liveness
 * </pre>
 */
@RestController
class ImController {
    private final Chats chats;
    private final Tickets tickets;

    ImController(Chats chats, Tickets tickets) {
        this.chats = chats;
        this.tickets = tickets;
    }

    record Health(String service, String status) {}

    record Open(String listingId) {}

    record Send(String clientMsgId, String type, Object body) {}

    record Read(Long readSeq) {}

    record Ticket(String ticket, long expiresInMs, String path) {}

    @GetMapping("/api/v1/im/health")
    ApiResponse<Health> health(@RequestAttribute String requestId) {
        return ApiResponse.ok(new Health("starhub-im", "UP"), requestId);
    }

    @PostMapping("/api/v1/im/tickets")
    ApiResponse<Ticket> ticket(@RequestAttribute(ImGuard.STUDENT) StudentToken.Student student, @RequestAttribute String requestId) {
        return ApiResponse.ok(new Ticket(tickets.issue(student), tickets.ttlMs(), ImGuard.SOCKET), requestId);
    }

    @GetMapping("/api/v1/im/unread")
    ApiResponse<Unread> unread(@RequestAttribute(ImGuard.STUDENT) StudentToken.Student student, @RequestAttribute String requestId) {
        return ApiResponse.ok(chats.unread(student.userId()), requestId);
    }

    private static long id(String value) {
        if (value == null || !value.matches("[1-9][0-9]{0,18}"))
            throw new ApiErrors.Refusal(org.springframework.http.HttpStatus.BAD_REQUEST, "INVALID_LISTING", "商品编号不正确");
        return Long.parseLong(value);
    }

    @PostMapping("/api/v1/conversations")
    ApiResponse<ConversationView> open(@RequestAttribute(ImGuard.STUDENT) StudentToken.Student student,
                                       @RequestBody Open body, @RequestAttribute String requestId) {
        return ApiResponse.ok(chats.open(student.userId(), id(body.listingId())), requestId);
    }

    @GetMapping("/api/v1/conversations")
    ApiResponse<List<ConversationView>> list(@RequestAttribute(ImGuard.STUDENT) StudentToken.Student student,
                                             @RequestParam(defaultValue = "50") int limit, @RequestAttribute String requestId) {
        return ApiResponse.ok(chats.list(student.userId(), limit), requestId);
    }

    @GetMapping("/api/v1/conversations/{id}")
    ApiResponse<ConversationView> detail(@RequestAttribute(ImGuard.STUDENT) StudentToken.Student student,
                                         @PathVariable long id, @RequestAttribute String requestId) {
        return ApiResponse.ok(chats.view(student.userId(), id, false), requestId);
    }

    @GetMapping("/api/v1/conversations/{id}/messages")
    ApiResponse<Page> messages(@RequestAttribute(ImGuard.STUDENT) StudentToken.Student student, @PathVariable long id,
                               @RequestParam(required = false) Long afterSeq, @RequestParam(required = false) Long beforeSeq,
                               @RequestParam(required = false) Integer limit, @RequestAttribute String requestId) {
        return ApiResponse.ok(chats.messages(student.userId(), id, afterSeq, beforeSeq, limit), requestId);
    }

    @PostMapping("/api/v1/conversations/{id}/messages")
    ApiResponse<Sent> send(@RequestAttribute(ImGuard.STUDENT) StudentToken.Student student, @PathVariable long id,
                           @RequestBody Send body, @RequestAttribute String requestId) {
        return ApiResponse.ok(chats.send(student.userId(), id, body.clientMsgId(), body.type(), body.body()), requestId);
    }

    @PostMapping("/api/v1/conversations/{id}/read")
    ApiResponse<ReadResult> read(@RequestAttribute(ImGuard.STUDENT) StudentToken.Student student, @PathVariable long id,
                                 @RequestBody Read body, @RequestAttribute String requestId) {
        if (body.readSeq() == null)
            throw new ApiErrors.Refusal(org.springframework.http.HttpStatus.BAD_REQUEST, "INVALID_CURSOR", "缺少 readSeq");
        return ApiResponse.ok(chats.read(student.userId(), id, body.readSeq()), requestId);
    }
}
