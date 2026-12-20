package com.starhub.marketing;

import com.starhub.common.ApiResponse;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;
import static org.springframework.http.HttpStatus.*;

@RestController
class ShopGeocoder {
    private final String key;
    private final ObjectMapper json;
    private final HttpClient client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    ShopGeocoder(@Value("${AMAP_WEB_SERVICE_KEY:}") String key,ObjectMapper json) {
        this.key=key;
        this.json=json;
    }

    record Address(String address) {}
    record Match(String address,String coordinates,String level) {}

    @PostMapping("/internal/marketing/dining-shops/geocode")
    ApiResponse<Match> geocode(@RequestBody Address form,@RequestAttribute String requestId) {
        if (key.isBlank()) throw new ResponseStatusException(SERVICE_UNAVAILABLE,"未配置高德服务，请手动填写坐标");
        if (form.address==null || form.address.isBlank() || form.address.length()>150)
            throw new ResponseStatusException(BAD_REQUEST,"请输入完整门店地址");
        try {
            var uri=URI.create("https://restapi.amap.com/v3/geocode/geo?address="+
                URLEncoder.encode(form.address,StandardCharsets.UTF_8)+"&key="+URLEncoder.encode(key,StandardCharsets.UTF_8));
            var res=client.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            var hit=json.readTree(res.body()).path("geocodes").path(0);
            String point=hit.path("location").asString("");
            if (!point.isBlank()) return ApiResponse.ok(new Match(hit.path("formatted_address").asString(""),
                    point,hit.path("level").asString("")),requestId);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (java.io.IOException | RuntimeException ignored) {
            // Never expose the upstream URI or key in an error response.
        }
        throw new ResponseStatusException(BAD_GATEWAY,"高德未返回可用坐标，请核对地址或手动填写");
    }
}
