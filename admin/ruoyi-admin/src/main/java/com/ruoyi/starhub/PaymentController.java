package com.ruoyi.starhub;

import com.ruoyi.common.annotation.Log;
import com.ruoyi.common.enums.BusinessType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/starhub/payment")
public class PaymentController {
    private final MarketingProxy marketing;

    public PaymentController(MarketingProxy marketing) {
        this.marketing=marketing;
    }

    @GetMapping
    @PreAuthorize("@ss.hasPermi('starhub:payment:list')")
    public ResponseEntity<byte[]> list(@RequestParam(defaultValue="all") String tab,
            @RequestParam(defaultValue="") String keyword,@RequestParam(defaultValue="") String state,
            @RequestParam(defaultValue="7") int days,@RequestParam(defaultValue="1") int page) {
        return marketing.call("GET","payments?tab="+MarketingProxy.query(tab)+"&days="+days+"&page="+page
            +"&keyword="+MarketingProxy.query(keyword)+"&state="+MarketingProxy.query(state),null);
    }

    @PostMapping("/{id:[0-9a-f]{64}}/query")
    @PreAuthorize("@ss.hasPermi('starhub:payment:list') and @ss.hasPermi('starhub:payment:query')")
    @Log(title="支付主动查单",businessType=BusinessType.OTHER)
    public ResponseEntity<byte[]> query(@PathVariable String id) {
        return marketing.call("POST","payments/"+id+"/query","{}");
    }
}
