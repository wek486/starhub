package com.starhub.core;

import com.starhub.common.SearchContract;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;

// A blank URL delegates instance selection to Spring Cloud LoadBalancer.
@FeignClient(name="starhub-search", url="${starhub.search.url}")
interface SearchClient {
    @PostMapping("/internal/search/listings")
    SearchContract.Page listings(@RequestHeader("X-Internal-Key") String key, @RequestBody SearchContract.Query query);

    @PostMapping("/internal/search/suggest")
    Long[] suggest(@RequestHeader("X-Internal-Key") String key, @RequestBody SearchContract.Suggest request);

    @PostMapping("/internal/search/release")
    void release(@RequestHeader("X-Internal-Key") String key, @RequestBody SearchContract.Release request);
}
