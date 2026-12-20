package com.starhub.core;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;
import static org.springframework.http.HttpStatus.*;

/** Only the server exchanges a wx.login code. Never log the URL or the response. */
@Component
class WechatExchange {
    private final String appId,secret;
    private final ObjectMapper json;
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    WechatExchange(@Value("${STARHUB_WECHAT_APP_ID:}") String appId,
                   @Value("${STARHUB_WECHAT_APP_SECRET:}") String secret,ObjectMapper json) {
        this.appId=appId;
        this.secret=secret;
        this.json=json;
    }

    boolean configured() { return !appId.isBlank() && !secret.isBlank(); }

    private static String encode(String s) { return URLEncoder.encode(s,StandardCharsets.UTF_8); }
    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(SERVICE_UNAVAILABLE,"微信登录暂不可用，请稍后重试或使用账号登录");
    }

    String exchange(String code) {
        if (!configured()) throw new ResponseStatusException(SERVICE_UNAVAILABLE,"微信登录未配置，请使用账号登录");
        if (code==null || code.isBlank() || code.length()>256)
            throw new ResponseStatusException(BAD_REQUEST,"请重新获取微信登录凭证");
        try {
            var uri=URI.create("https://api.weixin.qq.com/sns/jscode2session?appid="+encode(appId)
                +"&secret="+encode(secret)+"&js_code="+encode(code)+"&grant_type=authorization_code");
            var response=http.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5)).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode()!=200) throw unavailable();
            return identity(response.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (ResponseStatusException e) { throw e; }
        catch (Exception e) { throw unavailable(); }
    }

    String identity(String body) {
        var result=json.readTree(body);
        int err=result.path("errcode").asInt(0);
        if (err==40029 || err==40163) throw new ResponseStatusException(UNAUTHORIZED,"微信凭证已失效，请重新点击登录");
        if (err==45011) throw new ResponseStatusException(TOO_MANY_REQUESTS,"微信登录过于频繁，请稍后重试");
        var openid=result.path("openid");
        if (err!=0 || !openid.isString() || openid.asString().isBlank()) throw unavailable();
        try {
            byte[] bytes=(appId+"|"+openid.asString()).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
