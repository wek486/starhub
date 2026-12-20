package com.starhub.core;

import com.starhub.common.ApiResponse;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

@RestController
@RequestMapping("/api/v1")
class WechatController {
    private final WechatExchange wechat;
    private final WechatAccounts accounts;
    private final SessionStore sessions;
    private final AuthController auth;
    private final StudentMapper users;
    private final BCryptPasswordEncoder passwords;
    private final NoticeCenter notices;
    private final TransactionTemplate tx;
    private final LoginAudit audit;

    WechatController(WechatExchange wechat,WechatAccounts accounts,SessionStore sessions,AuthController auth,
                     StudentMapper users,BCryptPasswordEncoder passwords,NoticeCenter notices,PlatformTransactionManager manager,
                     LoginAudit audit) {
        this.audit=audit;
        this.tx=new TransactionTemplate(manager);
        this.wechat=wechat;
        this.accounts=accounts;
        this.sessions=sessions;
        this.auth=auth;
        this.users=users;
        this.passwords=passwords;
        this.notices=notices;
    }

    record Login(String code,Long registrationCampus) {}
    record Result(boolean needsRegistration,AuthController.Grant grant) {}
    record Binding(String code,String password,Boolean replace) {}
    record Status(boolean configured,boolean bound,java.time.Instant boundAt) {}

    @PostMapping("/auth/wechat")
    ApiResponse<Result> login(@RequestBody Login form,jakarta.servlet.http.HttpServletRequest request,
                              HttpServletResponse response,@RequestAttribute String requestId) {
        String identity=wechat.exchange(form.code());
        Long id=accounts.resolve(identity,form.registrationCampus());
        if (id==null) return ApiResponse.ok(new Result(true,null),requestId);
        String device="微信小程序", network=ClientNetwork.of(request);
        var account=users.byId(id);
        if (account==null || "DELETED".equals(account.state())) throw SessionStore.unauthorized();
        if (!account.active()) {
            audit.failed(id,"WECHAT",device,network,"DISABLED");
            throw new ResponseStatusException(FORBIDDEN,AuthController.disabledMessage(account));
        }
        var tokens=sessions.open(id,device,"WECHAT",network);
        audit.succeeded(id,tokens.session().sid(),"WECHAT",device,network);
        return ApiResponse.ok(new Result(false,auth.grant(tokens,response)),requestId);
    }

    @GetMapping("/me/wechat")
    ApiResponse<Status> status(@AuthenticationPrincipal StudentSession session,@RequestAttribute String requestId) {
        return ApiResponse.ok(new Status(wechat.configured(),accounts.bound(session.userId()),accounts.boundAt(session.userId())),requestId);
    }

    @PostMapping("/me/wechat")
    ApiResponse<Status> bind(@AuthenticationPrincipal StudentSession session,@RequestBody Binding form,
                             @RequestAttribute String requestId) {
        var user=users.byId(session.userId());
        if (user==null || !user.active()) throw SessionStore.unauthorized();
        sessions.throttle(user.username());
        boolean replace=Boolean.TRUE.equals(form.replace());
        boolean wasBound=accounts.bound(user.id());
        if (form.password()==null || form.password().isBlank() ||
            form.password().getBytes(StandardCharsets.UTF_8).length>72 ||
            !passwords.matches(form.password(),user.passwordHash()))
            throw new ResponseStatusException(FORBIDDEN,"星集密码错误，请重新输入");
        String identity=wechat.exchange(form.code());
        tx.executeWithoutResult(ignored->{
            accounts.bind(user.id(),identity,replace);
            if (replace && wasBound)
                notices.add(user.id(),"SECURITY","已换绑微信","原来的微信不能再登录此账号，今后请使用当前微信。如非本人操作，请立即修改密码。",
                    "security",null);
            else
                notices.add(user.id(),"SECURITY","已绑定微信","今后可用微信登录此星集账号。如非本人操作，请联系管理员。",
                    "security","wechat-bind:"+user.id()+":"+identity.substring(0,12));
        });
        return ApiResponse.ok(new Status(true,true,accounts.boundAt(user.id())),requestId);
    }
}
