package com.starhub.core;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;
import static org.springframework.http.HttpStatus.UNAUTHORIZED;

/** Test classpath only. Simulates single-use WeChat codes for the isolated integration test. */
@Component
@Primary
@Profile("wechat-fixture")
class WechatFixture extends WechatExchange {
    private final Set<String> used=ConcurrentHashMap.newKeySet();

    WechatFixture(ObjectMapper json) { super("wx-test","test-only",json); }

    @Override String exchange(String code) {
        if (code==null || !code.matches("[abc]-[0-9]+") || !used.add(code))
            throw new ResponseStatusException(UNAUTHORIZED,"登录凭证无效");
        return identity("{\"openid\":\"test-user-"+code.charAt(0)+"\",\"session_key\":\"fixture\"}");
    }
}
