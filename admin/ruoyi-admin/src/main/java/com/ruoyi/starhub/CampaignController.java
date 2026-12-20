package com.ruoyi.starhub;

import com.ruoyi.common.annotation.Log;
import com.ruoyi.common.enums.BusinessType;
import org.springframework.http.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/**
 * Limited-quantity campaigns. RuoYi checks the menu permission and records the operation log; the
 * marketing service executes every state command itself. The browser never sees the internal key.
 * V0.8: resume and rebuild carry a reason and are preceded by a read-only preflight check.
 */
@RestController
@RequestMapping("/starhub/campaigns")
public class CampaignController {
    private final MarketingProxy marketing;

    public CampaignController(MarketingProxy marketing) {
        this.marketing = marketing;
    }

    @GetMapping
    @PreAuthorize("@ss.hasPermi('starhub:campaign:list')")
    public ResponseEntity<byte[]> list() {
        return marketing.call("GET", "campaigns", null);
    }

    @GetMapping("/shops")
    @PreAuthorize("@ss.hasPermi('starhub:campaign:list')")
    public ResponseEntity<byte[]> shops() {
        return marketing.call("GET", "shops", null);
    }

    @GetMapping("/{id}/dining")
    @PreAuthorize("@ss.hasPermi('starhub:campaign:edit')")
    public ResponseEntity<byte[]> dining(@PathVariable long id) {
        return marketing.call("GET", "dining-shops/offers/" + id, null);
    }

    @PostMapping("/{id}/dining")
    @PreAuthorize("@ss.hasPermi('starhub:campaign:edit')")
    @Log(title = "点单满减设置", businessType = BusinessType.UPDATE)
    public ResponseEntity<byte[]> configureDining(@PathVariable long id, @RequestBody String body) {
        return marketing.call("POST", "dining-shops/offers/" + id, body);
    }

    @GetMapping("/{id}/diagnostics")
    @PreAuthorize("@ss.hasPermi('starhub:campaign:list')")
    public ResponseEntity<byte[]> diagnostics(@PathVariable long id) {
        return marketing.call("GET", "campaigns/" + id + "/diagnostics", null);
    }

    /** Read-only: what a resume or rebuild would check right now. */
    @GetMapping("/{id}/preflight")
    @PreAuthorize("@ss.hasPermi('starhub:campaign:warmup')")
    public ResponseEntity<byte[]> preflight(@PathVariable long id, @RequestParam String op) {
        if (!op.matches("rebuild|resume")) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return marketing.call("GET", "campaigns/" + id + "/preflight?op=" + op, null);
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    @PreAuthorize("@ss.hasPermi('starhub:campaign:edit')")
    @Log(title = "限量活动", businessType = BusinessType.INSERT)
    public ResponseEntity<byte[]> create(@RequestBody String body) {
        return marketing.call("POST", "campaigns", body);
    }

    @PutMapping(value = "/{id}", consumes = MediaType.APPLICATION_JSON_VALUE)
    @PreAuthorize("@ss.hasPermi('starhub:campaign:edit')")
    @Log(title = "限量活动", businessType = BusinessType.UPDATE)
    public ResponseEntity<byte[]> edit(@PathVariable long id, @RequestBody String body) {
        return marketing.call("PUT", "campaigns/" + id, body);
    }

    @PostMapping("/{id}/{command:warmup|pause}")
    @PreAuthorize("@ss.hasPermi('starhub:campaign:warmup')")
    @Log(title = "限量活动状态", businessType = BusinessType.OTHER)
    public ResponseEntity<byte[]> command(@PathVariable long id, @PathVariable String command) {
        return marketing.call("POST", "campaigns/" + id + "/" + command, "{}");
    }

    /** Body {"reason": "..."}; the marketing service re-runs every check under its lock before acting. */
    @PostMapping(value = "/{id}/{command:resume|rebuild}", consumes = MediaType.APPLICATION_JSON_VALUE)
    @PreAuthorize("@ss.hasPermi('starhub:campaign:warmup')")
    @Log(title = "限量活动恢复", businessType = BusinessType.OTHER)
    public ResponseEntity<byte[]> recover(@PathVariable long id, @PathVariable String command, @RequestBody String body) {
        return marketing.call("POST", "campaigns/" + id + "/" + command, body, 30);
    }
}
