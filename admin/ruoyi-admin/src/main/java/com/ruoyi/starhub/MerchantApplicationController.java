package com.ruoyi.starhub;

import com.ruoyi.common.annotation.Log;
import com.ruoyi.common.enums.BusinessType;
import org.springframework.http.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/**
 * V0.13 shop applications. RuoYi checks the menu permission and writes its operation log; the marketing
 * service locks the application, creates the shop and the manager membership in one transaction.
 */
@RestController
@RequestMapping("/starhub/merchant-applications")
public class MerchantApplicationController {
    private final MarketingProxy marketing;

    public MerchantApplicationController(MarketingProxy marketing) {
        this.marketing = marketing;
    }

    @GetMapping
    @PreAuthorize("@ss.hasPermi('starhub:merchant:list')")
    public ResponseEntity<byte[]> list(@RequestParam(defaultValue = "PENDING") String state) {
        if (!state.matches("PENDING|APPROVED|REJECTED|WITHDRAWN")) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return marketing.call("GET", "merchant-applications?state=" + state, null);
    }

    /** Body {"approve": true|false, "reason": "..."}; a rejection needs a reason. */
    @PostMapping(value = "/{id}/review", consumes = MediaType.APPLICATION_JSON_VALUE)
    @PreAuthorize("@ss.hasPermi('starhub:merchant:review')")
    @Log(title = "商家入驻审核", businessType = BusinessType.UPDATE)
    public ResponseEntity<byte[]> review(@PathVariable long id, @RequestBody String body) {
        return marketing.call("POST", "merchant-applications/" + id + "/review", body);
    }
}
