package com.starhub.core;

import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import java.util.List;
import com.starhub.common.ApiResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1")
public class AuthController {
    private final SessionStore sessions;
    private final NoticeCenter notices;
    private final StudentMapper users;
    private final BCryptPasswordEncoder passwords;
    private final String dummy;
    private final boolean secure;
    private final LoginAudit audit;
    private final org.springframework.jdbc.core.JdbcTemplate db;

    AuthController(SessionStore sessions, StudentMapper users, BCryptPasswordEncoder passwords, NoticeCenter notices,
                   @Value("${starhub.secure-cookie:true}") boolean secure, LoginAudit audit,
                   org.springframework.jdbc.core.JdbcTemplate db) {
        this.audit=audit;
        this.db=db;
        this.sessions=sessions;
        this.notices=notices;
        this.users=users;
        this.passwords=passwords;
        this.dummy=passwords.encode(java.util.UUID.randomUUID().toString());
        this.secure=secure;
    }

    record Login(String username, String password, long campusId, String device) {}
    /** V0.24: nickname ("" = show username) and avatar (media id or null) join the signed-in profile. */
    record Profile(String id,String username,long campusId,String campusName,String nickname,String avatar,
                   java.time.Instant deleteAfter) {}
    record Grant(Profile user,String accessToken,int expiresIn) {}

    private Profile profile(StudentSession identity) {
        var account = users.byId(identity.userId());
        if (account==null || !account.active()) throw SessionStore.unauthorized();
        var extra = db.queryForList("SELECT nickname,avatar_id FROM user_profile WHERE user_id=?",account.id());
        String nickname = extra.isEmpty() ? "" : (String) extra.getFirst().get("nickname");
        String avatar = extra.isEmpty() ? null : (String) extra.getFirst().get("avatar_id");
        return new Profile(Long.toString(account.id()),account.username(),account.campusId(),account.campusName(),
                nickname,avatar,Accounts.utc(account.deleteAfter()));
    }

    static String disabledMessage(StudentMapper.Account account) {
        String reason = account.disabledReason()==null || account.disabledReason().isBlank() ? "" : "：" + account.disabledReason();
        return "账号已被平台停用" + reason + "。如有疑问请联系管理员";
    }

    private void cookie(HttpServletResponse response, String value) {
        response.addHeader(HttpHeaders.SET_COOKIE, ResponseCookie.from("sh_refresh",value)
                .httpOnly(true).secure(secure).sameSite("Strict").path("/api/v1/auth")
                .maxAge(value.isEmpty()? Duration.ZERO:SessionStore.LIFETIME).build().toString());
    }

    Grant grant(SessionStore.Tokens tokens,HttpServletResponse response) {
        Profile profile=profile(tokens.session());
        cookie(response,tokens.refresh());
        return new Grant(profile,tokens.access(),SessionStore.ACCESS_SECONDS);
    }

    @PostMapping("/auth/login")
    public ApiResponse<Grant> login(@RequestBody Login form,jakarta.servlet.http.HttpServletRequest request,
                                    HttpServletResponse response,@RequestAttribute String requestId) {
        if (form.username()==null || !form.username().matches("[A-Za-z0-9_]{1,64}") ||
                form.password()==null || form.password().isBlank() ||
                form.password().getBytes(java.nio.charset.StandardCharsets.UTF_8).length>72)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"账号或密码格式错误");
        sessions.throttle(form.username());
        var account=users.find(form.username());
        String device=form.device()==null?"网页":form.device().strip();
        if (device.isEmpty() || device.length()>40) device="网页";
        String network=ClientNetwork.of(request);
        boolean matches=passwords.matches(form.password(),account==null?dummy:account.passwordHash());
        if (account==null || "DELETED".equals(account.state()))
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"校区、账号或密码不正确");
        if (!matches || account.campusId()!=form.campusId()) {
            audit.failed(account.id(),"PASSWORD",device,network,matches?"WRONG_CAMPUS":"BAD_PASSWORD");
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"校区、账号或密码不正确");
        }
        if (!account.active()) {
            audit.failed(account.id(),"PASSWORD",device,network,"DISABLED");
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,disabledMessage(account));
        }
        var tokens=sessions.open(account.id(),device,"PASSWORD",network);
        audit.succeeded(account.id(),tokens.session().sid(),"PASSWORD",device,network);
        return ApiResponse.ok(grant(tokens,response),requestId);
    }

    @PostMapping("/auth/refresh")
    public ApiResponse<Grant> refresh(@CookieValue(value="sh_refresh",required=false) String refresh,
                                     HttpServletResponse response,@RequestAttribute String requestId) {
        return ApiResponse.ok(grant(sessions.rotate(refresh),response),requestId);
    }

    @GetMapping("/me")
    public ApiResponse<Profile> me(@AuthenticationPrincipal StudentSession session,@RequestAttribute String requestId) {
        return ApiResponse.ok(profile(session),requestId);
    }

    @GetMapping("/me/sessions")
    public ApiResponse<List<SessionStore.Device>> devices(@AuthenticationPrincipal StudentSession session,
                                                          @RequestAttribute String requestId) {
        return ApiResponse.ok(sessions.devices(session),requestId);
    }

    @DeleteMapping("/me/sessions/{sid}")
    public ApiResponse<Void> revoke(@AuthenticationPrincipal StudentSession session,@PathVariable String sid,
                                    HttpServletResponse response,@RequestAttribute String requestId) {
        sessions.revoke(session,sid);
        if(session.sid().equals(sid)) cookie(response,"");
        return ApiResponse.ok(null,requestId);
    }

    @PostMapping("/auth/logout")
    public ApiResponse<Void> logout(@AuthenticationPrincipal StudentSession session,HttpServletResponse response,
                                    @RequestAttribute String requestId) {
        sessions.revoke(session,session.sid());
        cookie(response,"");
        return ApiResponse.ok(null,requestId);
    }
}
