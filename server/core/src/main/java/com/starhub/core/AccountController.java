package com.starhub.core;

import com.starhub.common.ApiResponse;
import java.util.List;
import java.util.Map;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

/**
 * V0.24 account center. Students under /api/v1/me/** (signed in), password recovery under
 * /api/v1/auth/password/** (public), platform user management under /internal/admin/users (RuoYi).
 */
@RestController
class AccountController {
    private final Accounts accounts;
    private final AccountAdmin admin;
    private final LoginAudit audit;
    private final SessionStore sessions;

    AccountController(Accounts accounts, AccountAdmin admin, LoginAudit audit, SessionStore sessions) {
        this.accounts = accounts;
        this.admin = admin;
        this.audit = audit;
        this.sessions = sessions;
    }

    @GetMapping("/api/v1/me/account")
    ApiResponse<Accounts.Summary> summary(@AuthenticationPrincipal StudentSession s, @RequestAttribute String requestId) {
        return ApiResponse.ok(accounts.summary(s.userId()), requestId);
    }

    @PutMapping("/api/v1/me/profile")
    ApiResponse<Accounts.Summary> profile(@AuthenticationPrincipal StudentSession s, @RequestBody Accounts.ProfileForm form,
                                          @RequestAttribute String requestId) {
        return ApiResponse.ok(accounts.updateProfile(s.userId(), form), requestId);
    }

    @PutMapping("/api/v1/me/privacy")
    ApiResponse<Accounts.Summary> privacy(@AuthenticationPrincipal StudentSession s, @RequestBody Accounts.Privacy form,
                                          @RequestAttribute String requestId) {
        return ApiResponse.ok(accounts.updatePrivacy(s.userId(), form), requestId);
    }

    @PostMapping("/api/v1/me/password")
    ApiResponse<Accounts.Summary> password(@AuthenticationPrincipal StudentSession s, @RequestBody Accounts.PasswordForm form,
                                           @RequestAttribute String requestId) {
        return ApiResponse.ok(accounts.changePassword(s.userId(), s.sid(), form), requestId);
    }

    @PostMapping("/api/v1/auth/password/forgot")
    ApiResponse<Map<String, Object>> forgot(@RequestBody Accounts.Forgot form, @RequestAttribute String requestId) {
        accounts.forgot(form);
        return ApiResponse.ok(Map.of("message", "如果账号与邮箱匹配，验证码已发送，10 分钟内有效"), requestId);
    }

    @PostMapping("/api/v1/auth/password/reset")
    ApiResponse<Void> reset(@RequestBody Accounts.Reset form, @RequestAttribute String requestId) {
        accounts.reset(form);
        return ApiResponse.ok(null, requestId);
    }

    @PostMapping("/api/v1/me/email/code")
    ApiResponse<Accounts.EmailSent> emailCode(@AuthenticationPrincipal StudentSession s, @RequestBody Accounts.EmailRequest form,
                                              @RequestAttribute String requestId) {
        return ApiResponse.ok(accounts.emailCode(s.userId(), form), requestId);
    }

    @PostMapping("/api/v1/me/email/verify")
    ApiResponse<Accounts.Summary> emailVerify(@AuthenticationPrincipal StudentSession s, @RequestBody Accounts.Code form,
                                              @RequestAttribute String requestId) {
        return ApiResponse.ok(accounts.emailVerify(s.userId(), form), requestId);
    }

    @PostMapping("/api/v1/me/email/remove")
    ApiResponse<Accounts.Summary> emailRemove(@AuthenticationPrincipal StudentSession s, @RequestBody Accounts.Proof form,
                                              @RequestAttribute String requestId) {
        return ApiResponse.ok(accounts.emailRemove(s.userId(), form), requestId);
    }

    @PostMapping("/api/v1/me/wechat/unbind")
    ApiResponse<Accounts.Summary> unbind(@AuthenticationPrincipal StudentSession s, @RequestBody Accounts.Proof form,
                                         @RequestAttribute String requestId) {
        return ApiResponse.ok(accounts.unbindWechat(s.userId(), form), requestId);
    }

    @GetMapping("/api/v1/me/logins")
    ApiResponse<LoginAudit.Page> logins(@AuthenticationPrincipal StudentSession s, @RequestParam(required = false) String before,
                                        @RequestParam(required = false) Integer limit, @RequestAttribute String requestId) {
        accounts.require(s.userId());
        return ApiResponse.ok(audit.page(s.userId(), before, limit), requestId);
    }

    @PostMapping("/api/v1/me/sessions/revoke-others")
    ApiResponse<Map<String, Integer>> revokeOthers(@AuthenticationPrincipal StudentSession s, @RequestAttribute String requestId) {
        return ApiResponse.ok(Map.of("ended", sessions.revokeAll(s.userId(), s.sid())), requestId);
    }

    @GetMapping("/api/v1/users/{id}")
    ApiResponse<Accounts.PublicProfile> homepage(@AuthenticationPrincipal StudentSession s, @PathVariable long id,
                                                 @RequestAttribute String requestId) {
        return ApiResponse.ok(accounts.homepage(s.userId(), id), requestId);
    }

    @GetMapping("/api/v1/me/blocks")
    ApiResponse<List<Accounts.Blocked>> blocks(@AuthenticationPrincipal StudentSession s, @RequestAttribute String requestId) {
        return ApiResponse.ok(accounts.blockList(s.userId()), requestId);
    }

    @PutMapping("/api/v1/me/blocks/{id}")
    ApiResponse<List<Accounts.Blocked>> block(@AuthenticationPrincipal StudentSession s, @PathVariable long id,
                                              @RequestAttribute String requestId) {
        accounts.block(s.userId(), id);
        return ApiResponse.ok(accounts.blockList(s.userId()), requestId);
    }

    @DeleteMapping("/api/v1/me/blocks/{id}")
    ApiResponse<List<Accounts.Blocked>> unblock(@AuthenticationPrincipal StudentSession s, @PathVariable long id,
                                                @RequestAttribute String requestId) {
        accounts.unblock(s.userId(), id);
        return ApiResponse.ok(accounts.blockList(s.userId()), requestId);
    }

    @GetMapping("/api/v1/me/deletion")
    ApiResponse<Map<String, Object>> deletionCheck(@AuthenticationPrincipal StudentSession s, @RequestAttribute String requestId) {
        accounts.require(s.userId());
        return ApiResponse.ok(Map.of("blockers", accounts.deletionBlockers(s.userId()),
                "coolingDays", Accounts.DELETION_COOLING.toDays()), requestId);
    }

    @PostMapping("/api/v1/me/deletion")
    ApiResponse<Accounts.Summary> deletion(@AuthenticationPrincipal StudentSession s, @RequestBody Accounts.DeletionForm form,
                                           @RequestAttribute String requestId) {
        return ApiResponse.ok(accounts.requestDeletion(s.userId(), s.sid(), form), requestId);
    }

    @PostMapping("/api/v1/me/deletion/cancel")
    ApiResponse<Accounts.Summary> cancelDeletion(@AuthenticationPrincipal StudentSession s, @RequestAttribute String requestId) {
        return ApiResponse.ok(accounts.cancelDeletion(s.userId()), requestId);
    }

    // ---- RuoYi user management ----------------------------------------------------------------

    @GetMapping("/internal/admin/users")
    ApiResponse<AccountAdmin.Page> list(@RequestParam(required = false) String q, @RequestParam(required = false) String state,
                                        @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int size,
                                        @RequestAttribute String requestId) {
        return ApiResponse.ok(admin.list(q, state, page, size), requestId);
    }

    @GetMapping("/internal/admin/users/{id}")
    ApiResponse<AccountAdmin.Detail> detail(@PathVariable long id, @RequestAttribute String requestId) {
        return ApiResponse.ok(admin.detail(id), requestId);
    }

    @PostMapping("/internal/admin/users/{id}/{action}")
    ApiResponse<AccountAdmin.Detail> act(@AuthenticationPrincipal Long operator, @PathVariable long id, @PathVariable String action,
                                         @RequestBody AccountAdmin.Action form, @RequestAttribute String requestId) {
        var result = switch (action) {
            case "disable" -> admin.disable(id, operator, form);
            case "enable" -> admin.enable(id, operator, form);
            case "sign-out" -> admin.signOut(id, operator, form);
            case "reset-profile" -> admin.resetProfile(id, operator, form);
            case "unbind-wechat" -> admin.unbindWechat(id, operator, form);
            default -> throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.NOT_FOUND, "未知操作");
        };
        return ApiResponse.ok(result, requestId);
    }
}
