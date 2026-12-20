package com.starhub.marketing;

import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;

class DiningTest {
    TestDb t;
    Dining d;
    Dining.Actor buyer=new Dining.Actor(11,1), manager=new Dining.Actor(3,1);
    Dining.Cart cart=new Dining.Cart(1,Map.of(1L,1),"",null,1200);

    static void migrate(TestDb t) throws Exception {
        for (int version:List.of(17,18,19,20,21,22)) for (String sql:Files.readString(Path.of("../../infra/marketing-v"+version+".sql")).split(";")) {
            if (!sql.isBlank() && !sql.startsWith("USE")) t.db.execute(sql);
        }
    }
    @BeforeEach void setup() throws Exception {
        t=new TestDb();
        migrate(t);
        t.db.update("UPDATE shop_member SET role='MANAGER' WHERE user_id=3");
        d=new Dining(t.db,new Merchants(t.db,t.tx,Faults.none()),t.tx);
        d.publish(manager,new Dining.Product(1,"FOOD","面",1200,1,"东门",true),"item-0001",new byte[]{1,2});
        assertThrows(ResponseStatusException.class,()->d.photo(buyer,1));
        assertTrue(d.home(buyer,null).items().isEmpty());
        assertThrows(ResponseStatusException.class,()->d.place(buyer,cart,"order-001"));
        new DiningAdminController(t.db).change(1,true,1L,"trace");
    }
    @AfterEach void close() throws Exception { t.close(); }

    private String checkout() {
        d.payments=new DiningPayments(t.db,t.tx,"s".repeat(32),1);
        String id=d.place(buyer,cart,"order-001");
        assertEquals("WAIT_PAYMENT",d.home(buyer,null).orders().getFirst().state());
        assertTrue(d.home(manager,1L).orders().isEmpty());
        assertThrows(ResponseStatusException.class,()->d.move(manager,id,"accept","t"));
        assertThrows(ResponseStatusException.class,()->d.move(manager,id,"mock-pay","t"));
        return id;
    }

    private void finish(String id,int amount) {
        var cmd=new DiningPayments.Command(id,11,1200,amount==0?null:"refund-1",amount);
        var result=new DiningPayments.Result(id,1200,amount);
        d.payments.complete(cmd,result);
        d.payments.complete(cmd,result);
    }

    @Test void onlineRefund() {
        String id=checkout();
        d.move(buyer,id,"mock-pay","t");
        d.move(buyer,id,"mock-pay","t");
        assertThrows(ResponseStatusException.class,()->d.move(manager,id,"accept","t"));
        finish(id,0);
        d.move(manager,id,"accept","t");
        d.move(manager,id,"ready","t");
        d.move(manager,id,"verify","t",null,()->{});
        var accounts=new DiningAccounts(t.db,d,t.tx);
        accounts.change(buyer,id,new DiningAccounts.Request("apply",500,"少送"));
        accounts.change(manager,id,new DiningAccounts.Request("approve",0,""));
        assertEquals("PROCESSING",accounts.refund(buyer,id).state());
        assertThrows(ResponseStatusException.class,()->accounts.change(manager,id,new DiningAccounts.Request("pay",0,"")));
        finish(id,500);
        assertEquals("PARTIALLY_REFUNDED",d.home(buyer,null).orders().getFirst().paymentState());
        assertEquals("REFUNDED",accounts.refund(buyer,id).state());
        assertEquals(3,accounts.refund(buyer,id).history().size());
    }

    @Test void latePayment() {
        String id=checkout();
        d.move(buyer,id,"mock-pay","t");
        t.db.update("UPDATE dining_order SET created_at=TIMESTAMPADD(MINUTE,-16,UTC_TIMESTAMP(3))");
        d.expire();
        finish(id,0);
        assertEquals("REFUNDING",d.home(buyer,null).orders().getFirst().paymentState());
        finish(id,1200);
        assertEquals("CANCELLED",d.home(buyer,null).orders().getFirst().state());
        assertEquals(1,d.home(buyer,null).items().getFirst().stock());
    }

    @Test void unpaidExpiry() {
        String id=checkout();
        t.db.update("UPDATE dining_order SET created_at=TIMESTAMPADD(MINUTE,-16,UTC_TIMESTAMP(3))");
        assertThrows(ResponseStatusException.class,()->d.move(buyer,id,"mock-pay","t"));
        d.expire();
        assertEquals("CLOSED",d.home(buyer,null).orders().getFirst().paymentState());
    }

    @Test void paidAcceptanceDeadlineAndRefund() {
        String id=checkout();
        d.move(buyer,id,"mock-pay","t");
        finish(id,0);
        t.db.update("UPDATE dining_order SET created_at=TIMESTAMPADD(MINUTE,-16,UTC_TIMESTAMP(3))");
        d.expire();
        assertEquals("PENDING",d.home(buyer,null).orders().getFirst().state());
        t.db.update("UPDATE dining_payment SET paid_at=TIMESTAMPADD(MINUTE,-16,UTC_TIMESTAMP(3))");
        assertThrows(ResponseStatusException.class,()->d.move(manager,id,"accept","t"));
        d.expire();
        d.expire();
        assertEquals("REFUNDING",d.home(buyer,null).orders().getFirst().paymentState());
        assertEquals(1,d.home(buyer,null).items().getFirst().stock());
    }

    @Test void buyerCancellation() {
        String id=checkout();
        d.move(buyer,id,"mock-pay","t");
        finish(id,0);
        d.move(buyer,id,"cancel","t");
        assertThrows(ResponseStatusException.class,()->d.move(buyer,id,"cancel","t"));
        finish(id,1200);
        assertEquals("REFUNDED",d.home(buyer,null).orders().getFirst().paymentState());
    }

    @Test void paymentCenterCountsConfirmedAmountsAndIdentifiesFailures() {
        String id=checkout();
        var center=new PaymentAdminController(t.db,t.tx,Optional.of(d.payments));
        var first=center.list("all",7,1,id.substring(56),"UNPAID","trace").data();
        assertEquals(1,first.total());
        assertEquals(0,first.stats().paid());
        d.move(buyer,id,"mock-pay","t");
        d.payments.relay(); // test client targets a closed port
        var issues=center.list("issue",0,1,"","","trace").data();
        assertEquals(1,issues.total());
        assertEquals(1,issues.rows().getFirst().failures());
        finish(id,0);
        d.move(buyer,id,"cancel","t");
        var pending=center.list("refund",7,1,"","","trace").data();
        assertEquals(1,pending.total());
        assertEquals(1200,pending.stats().paid());
        assertEquals(0,pending.stats().refunded());
        assertEquals(0,pending.stats().problems());
        finish(id,1200);
        assertEquals(1200,center.list("refund",7,1,"","","trace").data().stats().refunded());
        assertThrows(ResponseStatusException.class,()->center.list("all",7,0,"","","trace"));
    }

    @Test void manualCheckFlagsAndClearsMismatchWithoutMovingMoney() {
        String id=checkout();
        d.move(buyer,id,"mock-pay","t");
        finish(id,0);
        var channel=new DiningPayments(t.db,t.tx,"s".repeat(32),1) {
            long amount=1100;
            @Override Entry lookup(String orderId) {
                return new Entry(true,orderId,"11",amount,0,null,null,null);
            }
        };
        var center=new PaymentAdminController(t.db,t.tx,Optional.of(channel));
        assertEquals("MISMATCH",center.query(id,1L,"trace").data().verdict());
        var issues=center.list("issue",7,1,"","","trace").data();
        assertEquals(1,issues.total());
        assertEquals(1200,issues.stats().paid());
        channel.amount=1200;
        assertEquals("MATCH",center.query(id,1L,"trace").data().verdict());
        assertEquals(0,center.list("issue",7,1,"","","trace").data().total());
        assertEquals("PAID",d.home(buyer,null).orders().getFirst().paymentState());
    }

    @Test void rejectedAfterPayment() {
        String id=checkout();
        d.move(buyer,id,"mock-pay","t");
        finish(id,0);
        d.move(manager,id,"cancel","t");
        assertEquals("REFUNDING",d.home(buyer,null).orders().getFirst().paymentState());
        finish(id,1200);
        assertEquals("REFUNDED",d.home(buyer,null).orders().getFirst().paymentState());
    }

    @Test void pickup() {
        String id=d.place(buyer,cart,"order-001");
        assertEquals(id,d.place(buyer,cart,"order-001"));
        assertThrows(ResponseStatusException.class,()->d.move(buyer,id,"accept","t"));
        assertThrows(ResponseStatusException.class,()->d.home(buyer,1L));
        d.move(manager,id,"accept","t");
        d.move(manager,id,"ready","t");
        assertEquals("READY",d.home(buyer,null).orders().getFirst().state());
        d.move(manager,id,"verify","t",null,()->{});
        assertEquals("DONE",d.home(manager,1L).orders().getFirst().state());
        assertEquals(1,d.home(buyer,null).items().getFirst().sold());
    }

    @Test void reviewsAreVerifiedAndSeparate() {
        String id=d.place(buyer,cart,"order-001");
        var meal=new Dining.Feedback(1,4,"口味不错");
        assertThrows(ResponseStatusException.class,()->d.review(buyer,id,meal));
        d.move(manager,id,"accept","t");
        d.move(manager,id,"ready","t");
        d.move(manager,id,"verify","t",null,()->{});
        assertThrows(ResponseStatusException.class,()->d.review(manager,id,meal));
        assertThrows(ResponseStatusException.class,()->d.review(buyer,id,new Dining.Feedback(2,5,"")));
        d.review(buyer,id,meal);
        d.review(buyer,id,new Dining.Feedback(0,5,"服务很好"));
        assertThrows(ResponseStatusException.class,()->d.review(buyer,id,meal));
        var home=d.home(buyer,null);
        assertEquals(4,home.items().getFirst().score());
        assertEquals(5,home.items().getFirst().shopScore());
        assertTrue(home.orders().getFirst().reviewed());
        assertTrue(home.orders().getFirst().lines().getFirst().reviewed());
        assertTrue(d.reviews(new Dining.Actor(2,2),1,1).isEmpty());
        assertEquals("口味不错",d.reviews(buyer,1,1).getFirst().comment());
    }

    @Test void normalizeImage() throws Exception {
        var bytes=new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(1440,960,1),"png",bytes);
        var jpeg=DiningImage.normalize(new java.io.ByteArrayInputStream(bytes.toByteArray()));
        assertEquals(720,javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(jpeg)).getWidth());
        assertThrows(ResponseStatusException.class,()->DiningImage.normalize(new java.io.ByteArrayInputStream(new byte[]{1})));
    }

    @Test void pauseAndLocation() {
        assertArrayEquals(new byte[]{1,2},d.photo(buyer,1));
        assertThrows(ResponseStatusException.class,()->d.photo(new Dining.Actor(2,2),1));
        var admin=new DiningAdminController(t.db);
        admin.location(1,new DiningAdminController.Point(116.4,39.9),1L,"trace");
        assertEquals(116.4,d.home(buyer,null).items().getFirst().lng());
        String id=d.place(buyer,cart,"order-001");
        admin.change(1,false,1L,"trace");
        assertTrue(d.home(buyer,null).items().isEmpty());
        d.move(manager,id,"accept","t");
        d.move(manager,id,"ready","t");
        d.move(manager,id,"verify","t",null,()->{});
        assertEquals("DONE",d.home(buyer,null).orders().getFirst().state());
    }

    @Test void rollbackAndTimeout() {
        assertThrows(ResponseStatusException.class,()->d.place(new Dining.Actor(2,2),cart,"order-001"));
        assertThrows(ResponseStatusException.class,()->d.place(buyer,new Dining.Cart(1,cart.items(),"",null,1),"order-001"));
        String id=d.place(buyer,cart,"order-001");
        t.db.update("UPDATE dining_order SET created_at=TIMESTAMPADD(MINUTE,-16,UTC_TIMESTAMP(3))");
        assertThrows(ResponseStatusException.class,()->d.move(manager,id,"accept","t"));
        d.expire();
        d.expire();
        assertEquals(1,t.count("SELECT stock FROM dining_item"));
    }

    @Test void lastPortion() throws Exception {
        try (var pool=Executors.newFixedThreadPool(8)) {
            var results=new ArrayList<Future<Boolean>>();
            for (int i=0;i<16;i++) {
                int user=100+i;
                results.add(pool.submit(()->{
                    try { d.place(new Dining.Actor(user,1),cart,"order-001"); return true; }
                    catch (ResponseStatusException e) { return false; }
                }));
            }
            int won=0;
            for (var result:results) if (result.get()) won++;
            assertEquals(1,won);
            assertEquals(0,t.count("SELECT stock FROM dining_item"));
        }
    }

    @Test void deliveryAndCoupon() {
        Instant now=Instant.now();
        t.campaign(88,1,10,9,now.minusSeconds(60),now.plusSeconds(300),now.plusSeconds(500));
        t.voucher(91,88,11,"ABCDEFGH2345",now.plusSeconds(500));
        var admin=new DiningAdminController(t.db);
        admin.configure(88,new DiningAdminController.Rule(0,0),"trace");
        assertTrue(d.home(buyer,null).offers().isEmpty());
        admin.configure(88,new DiningAdminController.Rule(1000,200),"trace");
        assertEquals(200,admin.rule(88,"trace").data().discount());
        var delivery=new Dining.Cart(1,cart.items(),"北门",91L,1000);
        String first=d.place(buyer,delivery,"order-001");
        d.move(buyer,first,"cancel","t");
        String id=d.place(buyer,delivery,"order-002");
        t.db.update("UPDATE voucher SET expires_at=TIMESTAMPADD(MINUTE,-1,UTC_TIMESTAMP(3))");
        assertThrows(ResponseStatusException.class,()->d.move(manager,id,"accept","t"));
        assertEquals("PENDING",d.home(manager,1L).orders().getFirst().state());
        t.db.update("UPDATE voucher SET expires_at=TIMESTAMPADD(MINUTE,5,UTC_TIMESTAMP(3))");
        d.move(manager,id,"accept","t");
        assertEquals(1,t.count("SELECT COUNT(*) FROM voucher_redemption"));
        d.move(manager,id,"ready","t",300);
        assertEquals("DISPATCHING",d.home(buyer,null).orders().getFirst().state());
    }

    @Test void lostDispatchReplyAndUnclaimedRetry() {
        class FakeCore implements CoreClient {
            final List<Dispatch> sent=new ArrayList<>();
            String state="EXPIRED";
            public com.starhub.common.ApiResponse<Profile> me(String token) { throw new AssertionError(); }
            public com.starhub.common.ApiResponse<String> dispatch(String key,Dispatch form) {
                sent.add(form);
                if (sent.size()==1) throw new IllegalStateException("reply lost");
                return com.starhub.common.ApiResponse.ok("100"+form.attempt(),"trace");
            }
            public com.starhub.common.ApiResponse<List<Status>> status(String key,List<Long> ids) {
                return com.starhub.common.ApiResponse.ok(List.of(new Status(ids.getFirst().toString(),state,1,4L)),"trace");
            }
        }
        var core=new FakeCore();
        var relay=new DeliveryRelay(t.db,d,core,"test",t.tx);
        var id=d.place(buyer,new Dining.Cart(1,cart.items(),"北门",null,1200),"delivery-01");
        d.move(manager,id,"accept","t");
        d.move(manager,id,"ready","t",300);
        t.db.update("UPDATE dining_delivery SET next_sync=TIMESTAMPADD(SECOND,-1,UTC_TIMESTAMP(3))");
        relay.sync();

        t.db.update("UPDATE dining_delivery SET next_sync=TIMESTAMPADD(SECOND,-1,UTC_TIMESTAMP(3))");
        relay.sync();
        assertEquals(core.sent.getFirst(),core.sent.getLast());
        t.db.update("UPDATE dining_delivery SET next_sync=TIMESTAMPADD(SECOND,-1,UTC_TIMESTAMP(3))");
        relay.sync();
        assertEquals("UNCLAIMED",d.home(buyer,null).orders().getFirst().state());
        d.move(manager,id,"ready","t",400);
        t.db.update("UPDATE dining_delivery SET next_sync=TIMESTAMPADD(SECOND,-1,UTC_TIMESTAMP(3))");
        relay.sync();
        assertEquals(2,core.sent.getLast().attempt());
        assertEquals(400,core.sent.getLast().rewardCent());
        assertThrows(ResponseStatusException.class,()->d.move(buyer,id,"confirm","t"));
        core.state="COMPLETED";
        t.db.update("UPDATE dining_delivery SET next_sync=TIMESTAMPADD(SECOND,-1,UTC_TIMESTAMP(3))");
        relay.sync();
        t.db.update("UPDATE dining_delivery SET next_sync=TIMESTAMPADD(SECOND,-1,UTC_TIMESTAMP(3))");
        relay.sync();
        assertEquals(1,d.home(buyer,null).items().getFirst().sold());
        var accounts=new DiningAccounts(t.db,d,t.tx);
        var runner=new Dining.Actor(4,1);
        assertEquals(400,accounts.income(runner).outstanding());
        assertEquals(0,accounts.income(buyer).count());
        assertThrows(ResponseStatusException.class,()->accounts.settle(buyer,id,true));
        accounts.settle(manager,id,false);
        assertEquals(0,accounts.income(runner).received());
        accounts.settle(runner,id,true);
        assertThrows(ResponseStatusException.class,()->accounts.settle(runner,id,true));
        assertEquals(400,accounts.income(runner).today());
        assertEquals(0,accounts.income(runner,"OPEN",1).matches());
        assertEquals(1,accounts.income(runner,"RECEIVED",1).matches());
        assertTrue(accounts.income(runner,"ALL",2).jobs().isEmpty());
        assertEquals(400,accounts.report(manager,1,7).rewards());
    }

    @Test void combinationsAndAfterSales() {
        var accounts=new DiningAccounts(t.db,d,t.tx);
        var options=List.of(new MenuOptions.Option(null,"SIZE","标准",0),new MenuOptions.Option(null,"SIZE","大份",300),
            new MenuOptions.Option(null,"TASTE","不辣",0),new MenuOptions.Option(null,"TASTE","微辣",0));
        d.publish(manager,new Dining.Product(1,"FOOD","炒饭",1000,4,"东门",false),"item-0002",new byte[]{1},options);
        assertEquals(4,d.home(buyer,null).items().getFirst().options().size());
        var items=Map.of(2L,2);
        var picks=Map.of(2L,List.of(new MenuOptions.Pick(1,3,1),new MenuOptions.Pick(2,4,1)));
        assertThrows(ResponseStatusException.class,()->d.place(buyer,new Dining.Cart(1,items,"",null,2000,picks),"spec-0001"));
        assertThrows(ResponseStatusException.class,()->d.place(buyer,new Dining.Cart(1,items,"",null,2000),"spec-0001"));
        var id=d.place(buyer,new Dining.Cart(1,items,"",null,2300,picks),"spec-0001");
        d.configure(manager,1,2,List.of());
        var selections=d.home(manager,1L).orders().getFirst().lines().getFirst().selections();
        assertEquals(2,selections.size());
        assertEquals("大份 · 微辣",selections.getLast().description());
        var request=new DiningAccounts.Request("apply",500,"少了一份配菜");
        assertThrows(ResponseStatusException.class,()->accounts.change(buyer,id,request));
        d.move(manager,id,"accept","t");
        d.move(manager,id,"ready","t");
        d.move(manager,id,"verify","t",null,()->{});
        assertThrows(ResponseStatusException.class,()->accounts.report(buyer,1,7));
        assertThrows(ResponseStatusException.class,()->accounts.change(buyer,id,new DiningAccounts.Request("apply",2301,"金额超限")));
        accounts.change(buyer,id,request);
        assertEquals(1,accounts.cases(manager,1L,"MINE",1).size());
        assertTrue(accounts.cases(manager,null,"ALL",1).isEmpty());
        assertThrows(ResponseStatusException.class,()->accounts.cases(buyer,1L,"ALL",1));
        assertThrows(ResponseStatusException.class,()->accounts.change(buyer,id,request));
        var approve=new DiningAccounts.Request("approve",0,"");
        assertThrows(ResponseStatusException.class,()->accounts.change(buyer,id,approve));
        accounts.change(manager,id,approve);
        accounts.change(manager,id,new DiningAccounts.Request("pay",0,"线下退还"));
        assertEquals(0,accounts.report(manager,1,1).refunds());
        var receive=new DiningAccounts.Request("receive",0,"");
        accounts.change(buyer,id,receive);
        assertThrows(ResponseStatusException.class,()->accounts.change(buyer,id,receive));
        var report=accounts.report(manager,1,30);
        assertEquals(2300,report.total());
        assertEquals(2300,report.popular().getFirst().gross());
        assertEquals(500,report.refunds());
        assertEquals(4,accounts.refund(buyer,id).history().size());
        assertEquals(2,t.count("SELECT stock FROM dining_item WHERE id=2"));
    }

    @Test void refundRecheckCannotTriggerASecondPayout() {
        var accounts=new DiningAccounts(t.db,d,t.tx);
        String id=d.place(buyer,cart,"refund-001");
        d.move(manager,id,"accept","t");
        d.move(manager,id,"ready","t");
        d.move(manager,id,"verify","t",null,()->{});
        accounts.change(buyer,id,new DiningAccounts.Request("apply",1200,"错餐"));
        assertThrows(ResponseStatusException.class,()->accounts.change(manager,id,new DiningAccounts.Request("reject",0,"")));
        accounts.change(manager,id,new DiningAccounts.Request("reject",0,"请核对订单"));
        accounts.change(buyer,id,new DiningAccounts.Request("dispute",0,"确认错餐"));
        accounts.change(manager,id,new DiningAccounts.Request("approve",0,"核实"));
        var pay=new DiningAccounts.Request("pay",0,"退款");
        accounts.change(manager,id,pay);
        accounts.change(buyer,id,new DiningAccounts.Request("dispute",0,"未到账"));
        assertEquals("CHECK_PAYMENT",accounts.refund(manager,id).state());
        assertThrows(ResponseStatusException.class,()->accounts.change(manager,id,pay));
        assertThrows(ResponseStatusException.class,()->accounts.change(manager,id,new DiningAccounts.Request("approve",0,"")));
        accounts.change(manager,id,new DiningAccounts.Request("recheck",0,"已核对原退款记录"));
        accounts.change(buyer,id,new DiningAccounts.Request("receive",0,""));
        assertEquals(1200,accounts.report(manager,1,1).refunds());
    }

    @Test void refundWithdraw() {
        var accounts=new DiningAccounts(t.db,d,t.tx);
        String id=d.place(buyer,cart,"refund-002");
        d.move(manager,id,"accept","t");
        d.move(manager,id,"ready","t");
        d.move(manager,id,"verify","t",null,()->{});
        accounts.change(buyer,id,new DiningAccounts.Request("apply",500,"缺少配菜"));
        accounts.change(buyer,id,new DiningAccounts.Request("withdraw",0,"已补送"));
        assertEquals("WITHDRAWN",accounts.refund(buyer,id).state());
        assertTrue(accounts.cases(manager,1L,"OPEN",1).isEmpty());
        assertEquals(0,accounts.report(manager,1,1).refunds());
    }
}
