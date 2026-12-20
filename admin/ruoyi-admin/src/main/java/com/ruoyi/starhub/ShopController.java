package com.ruoyi.starhub;

import com.ruoyi.common.annotation.Log;
import com.ruoyi.common.enums.BusinessType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/starhub/shops")
public class ShopController {
    private final MarketingProxy marketing;

    public ShopController(MarketingProxy marketing) { this.marketing = marketing; }

    @GetMapping
    @PreAuthorize("@ss.hasPermi('starhub:shops:list')")
    public ResponseEntity<byte[]> shops() {
        return marketing.call("GET", "dining-shops", null);
    }

    @PostMapping("/{id}/{enabled}")
    @PreAuthorize("@ss.hasPermi('starhub:shops:operate')")
    @Log(title = "门店点单开关", businessType = BusinessType.UPDATE)
    public ResponseEntity<byte[]> change(@PathVariable long id, @PathVariable boolean enabled) {
        return marketing.call("POST", "dining-shops/" + id + "/" + enabled, "{}");
    }

    @PostMapping("/geocode")
    @PreAuthorize("@ss.hasPermi('starhub:shops:operate')")
    public ResponseEntity<byte[]> geocode(@RequestBody String body) {
        return marketing.call("POST", "dining-shops/geocode", body);
    }

    @PostMapping("/{id}/location")
    @PreAuthorize("@ss.hasPermi('starhub:shops:operate')")
    @Log(title = "设置门店位置", businessType = BusinessType.UPDATE)
    public ResponseEntity<byte[]> location(@PathVariable long id, @RequestBody String body) {
        return marketing.call("POST", "dining-shops/" + id + "/location", body);
    }
}
