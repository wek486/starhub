package com.starhub.core;

import com.starhub.common.ApiResponse;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

/** V0.14 notification center for the signed-in student (web, mini program and H5). */
@RestController
@RequestMapping("/api/v1/me/notifications")
class NoticeController {
    private final NoticeCenter notices;

    NoticeController(NoticeCenter notices) { this.notices = notices; }

    @GetMapping
    ApiResponse<NoticeCenter.Page> page(@AuthenticationPrincipal StudentSession student,
                                        @RequestParam(required = false) String kind,
                                        @RequestParam(required = false) String before,
                                        @RequestParam(required = false) Integer limit,
                                        @RequestAttribute String requestId) {
        return ApiResponse.ok(notices.page(student.userId(), kind, before, limit), requestId);
    }

    @GetMapping("/unread")
    ApiResponse<NoticeCenter.Unread> unread(@AuthenticationPrincipal StudentSession student, @RequestAttribute String requestId) {
        return ApiResponse.ok(notices.unread(student.userId()), requestId);
    }

    @PostMapping("/read")
    ApiResponse<NoticeCenter.Unread> read(@AuthenticationPrincipal StudentSession student,
                                          @RequestBody(required = false) NoticeCenter.Read form,
                                          @RequestAttribute String requestId) {
        return ApiResponse.ok(notices.read(student.userId(), form), requestId);
    }
}
