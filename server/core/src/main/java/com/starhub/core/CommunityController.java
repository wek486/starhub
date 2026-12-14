package com.starhub.core;

import com.starhub.common.ApiResponse;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

/** V0.12 community and campus events. Students under /api/v1, moderation under /internal/admin. */
@RestController
public class CommunityController {
    private final Community community;
    private final CampusEvents events;

    public CommunityController(Community community, CampusEvents events) {
        this.community = community;
        this.events = events;
    }

    // ---- posts -----------------------------------------------------------------------------------

    @PostMapping("/api/v1/posts")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<Community.Post> post(@AuthenticationPrincipal StudentSession s,
            @RequestHeader(name="Idempotency-Key", required=false) String key,
            @RequestBody Community.NewPost form, @RequestAttribute String requestId) {
        return ApiResponse.ok(community.create(s.userId(), key, form), requestId);
    }

    @GetMapping("/api/v1/posts")
    public ApiResponse<Community.Page> feed(@AuthenticationPrincipal StudentSession s,
            @RequestParam(required=false) String kind, @RequestParam(required=false) String cursor,
            @RequestAttribute String requestId) {
        return ApiResponse.ok(community.feed(s.userId(), kind, cursor), requestId);
    }

    @GetMapping("/api/v1/me/posts")
    public ApiResponse<List<Community.Post>> myPosts(@AuthenticationPrincipal StudentSession s,
            @RequestAttribute String requestId) {
        return ApiResponse.ok(community.mine(s.userId()), requestId);
    }

    @GetMapping("/api/v1/posts/{id}")
    public ApiResponse<Community.Detail> detail(@AuthenticationPrincipal StudentSession s, @PathVariable long id,
            @RequestAttribute String requestId) {
        return ApiResponse.ok(community.detail(s.userId(), id), requestId);
    }

    @PostMapping("/api/v1/posts/{id}/comments")
    public ApiResponse<Community.Detail> comment(@AuthenticationPrincipal StudentSession s, @PathVariable long id,
            @RequestHeader(name="Idempotency-Key", required=false) String key,
            @RequestBody Community.NewComment form, @RequestAttribute String requestId) {
        return ApiResponse.ok(community.comment(s.userId(), id, key, form), requestId);
    }

    @PostMapping("/api/v1/posts/{id}/resolve")
    public ApiResponse<Community.Post> resolve(@AuthenticationPrincipal StudentSession s, @PathVariable long id,
            @RequestAttribute String requestId) {
        return ApiResponse.ok(community.resolve(s.userId(), id), requestId);
    }

    @PostMapping("/api/v1/posts/{id}/archive")
    public ApiResponse<Community.Post> archive(@AuthenticationPrincipal StudentSession s, @PathVariable long id,
            @RequestAttribute String requestId) {
        return ApiResponse.ok(community.archive(s.userId(), id), requestId);
    }

    @PostMapping("/api/v1/posts/{id}/reports")
    public ApiResponse<Community.Detail> report(@AuthenticationPrincipal StudentSession s, @PathVariable long id,
            @RequestBody Community.Report form, @RequestAttribute String requestId) {
        return ApiResponse.ok(community.report(s.userId(), id, form), requestId);
    }

    @GetMapping("/internal/admin/posts")
    public ApiResponse<List<Community.Post>> queue(@RequestParam(defaultValue="hidden") String filter,
            @RequestAttribute String requestId) {
        return ApiResponse.ok(community.queue(filter), requestId);
    }

    @PostMapping("/internal/admin/posts/{id}/moderate")
    public ApiResponse<Community.Post> moderate(@AuthenticationPrincipal Long operator, @PathVariable long id,
            @RequestBody Community.Moderate form, @RequestAttribute String requestId) {
        return ApiResponse.ok(community.moderate(operator, id, form), requestId);
    }

    // ---- events ----------------------------------------------------------------------------------

    @PostMapping("/api/v1/events")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<CampusEvents.Event> create(@AuthenticationPrincipal StudentSession s,
            @RequestHeader(name="Idempotency-Key", required=false) String key,
            @RequestBody CampusEvents.NewEvent form, @RequestAttribute String requestId) {
        return ApiResponse.ok(events.create(s.userId(), key, form), requestId);
    }

    @GetMapping("/api/v1/events")
    public ApiResponse<List<CampusEvents.Event>> upcoming(@AuthenticationPrincipal StudentSession s,
            @RequestAttribute String requestId) {
        return ApiResponse.ok(events.upcoming(s.userId()), requestId);
    }

    @GetMapping("/api/v1/me/events")
    public ApiResponse<List<CampusEvents.Event>> myEvents(@AuthenticationPrincipal StudentSession s,
            @RequestAttribute String requestId) {
        return ApiResponse.ok(events.mine(s.userId()), requestId);
    }

    @GetMapping("/api/v1/events/{id}")
    public ApiResponse<CampusEvents.Event> event(@AuthenticationPrincipal StudentSession s, @PathVariable long id,
            @RequestAttribute String requestId) {
        return ApiResponse.ok(events.detail(s.userId(), id), requestId);
    }

    @PostMapping("/api/v1/events/{id}/enrollment")
    public ApiResponse<CampusEvents.Event> enroll(@AuthenticationPrincipal StudentSession s, @PathVariable long id,
            @RequestAttribute String requestId) {
        return ApiResponse.ok(events.enroll(s.userId(), id), requestId);
    }

    @DeleteMapping("/api/v1/events/{id}/enrollment")
    public ApiResponse<CampusEvents.Event> cancel(@AuthenticationPrincipal StudentSession s, @PathVariable long id,
            @RequestAttribute String requestId) {
        return ApiResponse.ok(events.cancel(s.userId(), id), requestId);
    }

    @PostMapping("/api/v1/events/{id}/checkin")
    public ApiResponse<CampusEvents.Event> checkIn(@AuthenticationPrincipal StudentSession s, @PathVariable long id,
            @RequestBody CampusEvents.CheckIn form, @RequestAttribute String requestId) {
        return ApiResponse.ok(events.checkIn(s.userId(), id, form), requestId);
    }

    @GetMapping("/api/v1/events/{id}/roster")
    public ApiResponse<List<CampusEvents.Attendee>> roster(@AuthenticationPrincipal StudentSession s,
            @PathVariable long id, @RequestAttribute String requestId) {
        return ApiResponse.ok(events.roster(s.userId(), id), requestId);
    }
}
