package com.starhub.marketing;

import com.starhub.common.ApiResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.http.*;

@RestController
@RequestMapping("/api/v1/marketing/dining")
@ConditionalOnProperty(name="starhub.dining.enabled", havingValue="true")
class DiningController {
    private final Dining dining;
    private final CampusLookup campuses;

    private final OrderAccess access;
    private final DiningAccounts accounts;
    private final tools.jackson.databind.ObjectMapper json;
    DiningController(Dining dining, CampusLookup campuses,OrderAccess access,DiningAccounts accounts,
                     tools.jackson.databind.ObjectMapper json) {
        this.accounts=accounts;
        this.json=json;
        this.access=access;
        this.dining=dining;
        this.campuses=campuses;
    }

    @ModelAttribute("actor")
    Dining.Actor actor(@RequestAttribute(MarketingGuard.STUDENT) StudentToken.Student me,
                       @RequestAttribute(MarketingGuard.TOKEN) String token) {
        return new Dining.Actor(me.userId(),campuses.campus(me,token));
    }

    @GetMapping
    ApiResponse<Dining.Home> home(@ModelAttribute(value="actor",binding=false) Dining.Actor actor,
                                  @RequestParam(required=false) Long shop, @RequestAttribute String requestId) {
        return ApiResponse.ok(dining.home(actor,shop),requestId);
    }

    @GetMapping("/items/{id}/photo")
    ResponseEntity<byte[]> photo(@ModelAttribute(value="actor",binding=false) Dining.Actor actor,
                                 @PathVariable long id) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.IMAGE_JPEG)
                .body(dining.photo(actor,id));
    }

    @PostMapping(value="/items",consumes=MediaType.MULTIPART_FORM_DATA_VALUE)
    ApiResponse<Boolean> publish(@ModelAttribute(value="actor",binding=false) Dining.Actor actor,
                                 @RequestParam long shop,@RequestParam String kind,@RequestParam String title,
                                 @RequestParam int cents,@RequestParam int stock,@RequestParam String pickup,
                                 @RequestParam boolean delivery,@RequestParam("file") MultipartFile file,
                                 @RequestParam(defaultValue="[]") String options,
                                 @RequestHeader("Idempotency-Key") String key,@RequestAttribute String requestId)
                                 throws java.io.IOException {
        var product=new Dining.Product(shop,kind,title,cents,stock,pickup,delivery);
        java.util.List<MenuOptions.Option> variants;
        try {
            variants=java.util.List.of(json.readValue(options,MenuOptions.Option[].class));
        } catch (RuntimeException ex) {
            throw new org.springframework.web.server.ResponseStatusException(HttpStatus.BAD_REQUEST,"请选择正确的商品规格");
        }
        try (var source=file.getInputStream()) {
            dining.publish(actor,product,key,DiningImage.normalize(source),variants);
        }
        return ApiResponse.ok(true,requestId);
    }

    @PostMapping("/items/{id}")
    ApiResponse<Boolean> list(@ModelAttribute(value="actor",binding=false) Dining.Actor actor,
                              @PathVariable long id, @RequestParam long shop, @RequestParam boolean listed,
                              @RequestAttribute String requestId) {
        dining.list(actor,shop,id,listed);
        return ApiResponse.ok(true,requestId);
    }

    @PostMapping("/orders")
    ApiResponse<String> place(@ModelAttribute(value="actor",binding=false) Dining.Actor actor,
                              @RequestHeader("Idempotency-Key") String key, @RequestBody Dining.Cart cart,
                              @RequestAttribute String requestId) {
        return ApiResponse.ok(dining.place(actor,cart,key),requestId);
    }

    @PostMapping("/orders/{id}/{action}")
    ApiResponse<Boolean> move(@ModelAttribute(value="actor",binding=false) Dining.Actor actor,
                              @PathVariable String id, @PathVariable String action, @RequestAttribute String requestId,
                              @RequestParam(required=false) Integer rewardCent) {
        dining.move(actor,id,action,requestId,rewardCent);
        return ApiResponse.ok(true,requestId);
    }

    @PostMapping("/orders/{id}/reviews")
    ApiResponse<Boolean> review(@ModelAttribute(value="actor",binding=false) Dining.Actor actor,
                                @PathVariable String id,@RequestBody Dining.Feedback feedback,
                                @RequestAttribute String requestId) {
        dining.review(actor,id,feedback);
        return ApiResponse.ok(true,requestId);
    }

    @GetMapping("/orders/{id}/pickup-code")
    ApiResponse<String> code(@ModelAttribute(value="actor",binding=false) Dining.Actor actor,
                             @PathVariable String id,@RequestAttribute String requestId) {
        return ApiResponse.ok(access.pickupCode(actor,id),requestId);
    }

    record Proof(String code) {}
    @PostMapping("/orders/{id}/verify")
    ApiResponse<Boolean> verify(@ModelAttribute(value="actor",binding=false) Dining.Actor actor,
                                @PathVariable String id,@RequestBody Proof proof,@RequestAttribute String requestId) {
        dining.move(actor,id,"verify",requestId,null,()->access.verify(id,proof.code()));
        return ApiResponse.ok(true,requestId);
    }

    @PostMapping("/orders/{id}/runner-review")
    ApiResponse<Boolean> rate(@ModelAttribute(value="actor",binding=false) Dining.Actor actor,
                              @PathVariable String id,@RequestBody OrderAccess.Rating form,@RequestAttribute String requestId) {
        access.rate(actor,id,form);
        return ApiResponse.ok(true,requestId);
    }

    @GetMapping("/runner-reviews")
    ApiResponse<OrderAccess.Summary> ratings(@ModelAttribute(value="actor",binding=false) Dining.Actor actor,
                                            @RequestAttribute String requestId) {
        return ApiResponse.ok(access.mine(actor.user()),requestId);
    }

    @GetMapping("/reviews")
    ApiResponse<java.util.List<Dining.Review>> reviews(@ModelAttribute(value="actor",binding=false) Dining.Actor actor,
                                @RequestParam long shop,@RequestParam long item,@RequestAttribute String requestId) {
        return ApiResponse.ok(dining.reviews(actor,shop,item),requestId);
    }

    @PostMapping("/items/{id}/options")
    ApiResponse<Boolean> options(@ModelAttribute(value="actor",binding=false) Dining.Actor actor,@PathVariable long id,
                                 @RequestParam long shop,@RequestBody java.util.List<MenuOptions.Option> options,
                                 @RequestAttribute String requestId) {
        dining.configure(actor,shop,id,options);
        return ApiResponse.ok(true,requestId);
    }

    @GetMapping("/report")
    ApiResponse<DiningAccounts.Report> report(@ModelAttribute(value="actor",binding=false) Dining.Actor actor,
            @RequestParam long shop,@RequestParam int days,@RequestAttribute String requestId) {
        return ApiResponse.ok(accounts.report(actor,shop,days),requestId);
    }

    @GetMapping("/refunds")
    ApiResponse<java.util.List<DiningAccounts.CaseRow>> cases(@ModelAttribute(value="actor",binding=false) Dining.Actor actor,
            @RequestParam(required=false) Long shop,@RequestParam(defaultValue="ALL") String filter,
            @RequestParam(defaultValue="1") int page,@RequestAttribute String requestId) {
        return ApiResponse.ok(accounts.cases(actor,shop,filter,page),requestId);
    }

    @GetMapping("/refunds/{id}")
    ApiResponse<DiningAccounts.Refund> refund(@ModelAttribute(value="actor",binding=false) Dining.Actor actor,
            @PathVariable String id,@RequestAttribute String requestId) {
        return ApiResponse.ok(accounts.refund(actor,id),requestId);
    }

    @PostMapping("/refunds/{id}")
    ApiResponse<Boolean> change(@ModelAttribute(value="actor",binding=false) Dining.Actor actor,@PathVariable String id,
            @RequestBody DiningAccounts.Request form,@RequestAttribute String requestId) {
        accounts.change(actor,id,form);
        return ApiResponse.ok(true,requestId);
    }

    @GetMapping("/income")
    ApiResponse<DiningAccounts.Income> income(@ModelAttribute(value="actor",binding=false) Dining.Actor actor,
            @RequestParam(defaultValue="ALL") String filter,@RequestParam(defaultValue="1") int page,
            @RequestAttribute String requestId) {
        return ApiResponse.ok(accounts.income(actor,filter,page),requestId);
    }

    @PostMapping("/earnings/{id}/{action:paid|received}")
    ApiResponse<Boolean> settle(@ModelAttribute(value="actor",binding=false) Dining.Actor actor,@PathVariable String id,
            @PathVariable String action,@RequestAttribute String requestId) {
        accounts.settle(actor,id,"received".equals(action));
        return ApiResponse.ok(true,requestId);
    }
}
