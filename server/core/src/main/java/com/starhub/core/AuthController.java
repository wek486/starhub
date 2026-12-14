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

    AuthController(SessionStore sessions, StudentMapper users, BCryptPasswordEncoder passwords, NoticeCenter notices,
                   @Value("${starhub.secure-cookie:true}") boolean secure) {
        this.sessions=sessions;
        this.notices=notices;
        this.users=users;
        this.passwords=passwords;
        this.dummy=passwords.encode(java.util.UUID.randomUUID().toString());
        this.secure=secure;
    }

    record Login(String username, String password, long campusId, String device) {}
    record Profile(String id,String username,long campusId,String campusName) {}
    record Grant(Profile user,String accessToken,int expiresIn) {}

    private Profile profile(StudentSession identity) {
        var account = users.byId(identity.userId());
        if (account==null) throw SessionStore.unauthorized();
        return new Profile(Long.toString(account.id()),account.username(),account.campusId(),account.campusName());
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
    public ApiResponse<Grant> login(@RequestBody Login form,HttpServletResponse response,@RequestAttribute String requestId) {
        if (form.username()==null || !form.username().matches("[A-Za-z0-9_]{1,64}") ||
                form.password()==null || form.password().isBlank() ||
                form.password().getBytes(java.nio.charset.StandardCharsets.UTF_8).length>72)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"账号或密码格式错误");
        sessions.throttle(form.username());
        var account=users.find(form.username());
        if (!passwords.matches(form.password(),account==null?dummy:account.passwordHash())
                || account==null || account.campusId()!=form.campusId())
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"校区、账号或密码不正确");
        String device=form.device()==null?"网页":form.device().strip();
        if (device.isEmpty() || device.length()>40) device="网页";
        var tokens=sessions.open(account.id(),device);
        notices.signIn(account.id(),tokens.session().sid(),device,false);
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
