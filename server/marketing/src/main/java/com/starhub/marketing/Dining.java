package com.starhub.marketing;

import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

@Service
@ConditionalOnProperty(name="starhub.dining.enabled", havingValue="true")
class Dining {
    record Actor(long user, long campus) {}
    record Item(long id, String shop, String name, String kind, String title, int cents, int stock,
                String pickup, boolean delivery, boolean listed, long sold, Double lng, Double lat,
                double score,int reviews,double shopScore,int shopReviews,List<MenuOptions.Option> options) {}
    record Product(long shop, String kind, String title, int cents, int stock, String pickup, boolean delivery) {}
    record Offer(String id, String shop, String title, int minimum, int discount) {}
    record Cart(long shop, Map<Long,Integer> items, String destination, Long voucher, int expected,
                Map<Long,List<MenuOptions.Pick>> choices) {
        Cart(long shop,Map<Long,Integer> items,String destination,Long voucher,int expected) {
            this(shop,items,destination,voucher,expected,Map.of());
        }
    }
    record Line(long item, String title, int cents, int qty, boolean reviewed,List<MenuOptions.Selection> selections) {}
    record Receipt(String id, String shop, String name, String state, String destination, String pickup,
                   int total, int discount, List<Line> lines, String created, boolean reviewed,
                   String errandId, String deliveryState, Integer rewardCent, Integer runnerStars,
                   String refundState,boolean rewardPaid,boolean rewardReceived,String paymentState) {}
    record Home(List<Item> items, List<Offer> offers, List<Receipt> orders, List<Merchants.Shop> shops,boolean mockWechat) {}
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    DiningPayments payments;
    private final JdbcTemplate db;
    private final Merchants merchants;
    private final TransactionTemplate tx;
    private final MenuOptions options;

    Dining(JdbcTemplate db, Merchants merchants, PlatformTransactionManager manager) {
        this.db = db;
        options=new MenuOptions(db);
        this.merchants = merchants;
        tx = new TransactionTemplate(manager);
    }

    private static void check(boolean ok, String reason) {
        if (!ok) throw new ResponseStatusException(CONFLICT, reason);
    }

    void staff(Actor a, long shop, boolean manager) {
        var roles = db.query("""
            SELECT m.role FROM shop_member m JOIN shop s ON s.id=m.shop_id
            WHERE m.user_id=? AND m.shop_id=? AND s.campus_id=? AND m.state='ACTIVE' AND s.state='ACTIVE'
            FOR UPDATE
            """, (r,n) -> r.getString(1), a.user, shop, a.campus);
        if (roles.isEmpty() || manager && !roles.contains("MANAGER"))
            throw new ResponseStatusException(FORBIDDEN, "没有该门店的操作权限");
    }

    void publish(Actor a, Product p, String key, byte[] photo) {
        publish(a,p,key,photo,List.of());
    }

    void publish(Actor a, Product p, String key, byte[] photo,List<MenuOptions.Option> variants) {
        if (key==null || !key.matches("[a-zA-Z0-9_-]{8,100}") || photo==null || photo.length==0)
            throw new ResponseStatusException(BAD_REQUEST,"请上传商品图并提供请求编号");
        if (p.title == null || p.title.isBlank() || p.title.length()>60 || p.pickup == null ||
            p.pickup.isBlank() || p.pickup.length()>80 || p.cents<1 || p.cents>100000 ||
            p.stock<1 || p.stock>10000 || !("FOOD".equals(p.kind) || "GROCERY".equals(p.kind)))
            throw new ResponseStatusException(BAD_REQUEST, "请检查商品名称、类别、价格、库存和自提点");
        tx.executeWithoutResult(t -> {
            staff(a,p.shop,true);
            String request=Merchants.sha256(a.user+"|"+p.shop+"|"+key);
            if (!db.queryForList("SELECT id FROM dining_item WHERE request_key=?",Long.class,request).isEmpty()) return;
            db.update("""
                INSERT INTO dining_item(shop_id,kind,title,cents,stock,pickup,delivery,photo,request_key)
                VALUES(?,?,?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE id=id
                """, p.shop,p.kind,p.title.strip(),p.cents,p.stock,p.pickup.strip(),p.delivery,photo,
                    request);
            if (!variants.isEmpty()) options.replace(db.queryForObject("SELECT id FROM dining_item WHERE request_key=?",Long.class,request),variants);
        });
    }

    void configure(Actor a,long shop,long item,List<MenuOptions.Option> variants) {
        tx.executeWithoutResult(t->{
            staff(a,shop,true);
            check(!db.queryForList("SELECT id FROM dining_item WHERE id=? AND shop_id=? FOR UPDATE",
                Long.class,item,shop).isEmpty(),"商品不属于本店");
            options.replace(item,variants);
        });
    }

    byte[] photo(Actor a, long id) {
        return db.query("""
            SELECT i.photo FROM dining_item i JOIN shop s ON s.id=i.shop_id
            LEFT JOIN dining_store x ON x.shop_id=s.id WHERE i.id=? AND s.campus_id=? AND s.state='ACTIVE'
            AND ((i.listed=TRUE AND x.enabled=TRUE) OR EXISTS
            (SELECT 1 FROM shop_member m WHERE m.shop_id=s.id AND m.user_id=? AND m.state='ACTIVE'))
            """,(r,n)->r.getBytes(1),id,a.campus,a.user).stream().findFirst()
            .orElseThrow(()->new ResponseStatusException(NOT_FOUND,"商品图不可见"));
    }

    void list(Actor a, long shop, long item, boolean listed) {
        tx.executeWithoutResult(t -> {
            staff(a,shop,true);
            check(db.update("UPDATE dining_item SET listed=? WHERE id=? AND shop_id=?",listed,item,shop)==1,
                    "商品不存在或状态已更新");
        });
    }

    private static final String OFFERS = """
        SELECT v.id,c.shop_id,c.title,o.minimum_cents,o.discount_cents FROM voucher v
        JOIN campaign c ON c.id=v.campaign_id JOIN dining_offer o ON o.campaign_id=c.id
        WHERE v.user_id=? AND c.campus_id=? AND o.discount_cents>0 AND v.state='ISSUED' AND v.expires_at>UTC_TIMESTAMP(3)
        AND NOT EXISTS (SELECT 1 FROM dining_order d WHERE d.pending_voucher=v.id)
        """;
    private List<Offer> offers(Actor a) {
        return db.query(OFFERS,(r,n)->new Offer(r.getString(1),r.getString(2),r.getString(3),
                r.getInt(4),r.getInt(5)),a.user,a.campus);
    }

    Home home(Actor a, Long shop) {
        if (shop != null) tx.executeWithoutResult(t -> staff(a,shop,false));
        var items = db.query("""
            SELECT i.id,s.id,s.name,i.kind,i.title,i.cents,i.stock,i.pickup,i.delivery,i.listed,i.sold,x.longitude,x.latitude,
                   (SELECT AVG(stars) FROM dining_review WHERE shop_id=s.id AND item_id=i.id),
                   (SELECT COUNT(*) FROM dining_review WHERE shop_id=s.id AND item_id=i.id),
                   (SELECT AVG(stars) FROM dining_review WHERE shop_id=s.id AND item_id=0),
                   (SELECT COUNT(*) FROM dining_review WHERE shop_id=s.id AND item_id=0)
            FROM dining_item i JOIN shop s ON s.id=i.shop_id LEFT JOIN dining_store x ON x.shop_id=s.id
            WHERE s.campus_id=? AND s.state='ACTIVE' AND
            """ + (shop==null ? " i.listed=TRUE AND x.enabled=TRUE" : " s.id=?") + " ORDER BY s.id,i.id DESC",
            (r,n)->new Item(r.getLong(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5),
                    r.getInt(6),r.getInt(7),r.getString(8),r.getBoolean(9),r.getBoolean(10),r.getLong(11),
                    r.getObject(12,Double.class),r.getObject(13,Double.class),
                    r.getDouble(14),r.getInt(15),r.getDouble(16),r.getInt(17),new ArrayList<>()),
            shop==null ? new Object[]{a.campus} : new Object[]{a.campus,shop});
        options.populate(items);
        var orders = db.query("""
            SELECT d.id,s.id,s.name,d.state,d.destination,d.pickup,d.total,d.discount,d.created_at,
                   EXISTS (SELECT 1 FROM dining_review WHERE order_id=d.id AND item_id=0),
                   x.errand_id,x.state,x.reward_cent,v.stars,f.state,e.paid_at IS NOT NULL,e.received_at IS NOT NULL,p.state
            FROM dining_order d JOIN shop s ON s.id=d.shop_id LEFT JOIN dining_delivery x ON x.order_id=d.id
            LEFT JOIN dining_payment p ON p.order_id=d.id
            LEFT JOIN dining_runner_review v ON v.order_id=d.id
            LEFT JOIN dining_refund f ON f.order_id=d.id LEFT JOIN dining_earning e ON e.order_id=d.id
            WHERE d.campus_id=? AND
            """ + (shop==null ? " d.buyer=?" : " d.shop_id=? AND d.state NOT IN ('WAIT_PAYMENT','PAYING')") +
            " ORDER BY CASE WHEN d.state='PENDING' THEN 0 WHEN f.state IN ('REQUESTED','APPROVED','PAID','DISPUTED') THEN 1 WHEN d.state IN ('DONE','CANCELLED') THEN 3 ELSE 2 END,d.created_at DESC LIMIT 100",
            (r,n)->new Receipt(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5),
                    r.getString(6),r.getInt(7),r.getInt(8),new ArrayList<>(),Campaigns.utc(r,"created_at").toString(),r.getBoolean(10),
                    r.getString(11),r.getString(12),r.getObject(13,Integer.class),r.getObject(14,Integer.class),
                    r.getString(15),r.getBoolean(16),r.getBoolean(17),r.getString(18)),
            a.campus,shop==null ? a.user : shop);
        if (!orders.isEmpty()) {
            Map<String,Receipt> lookup = new HashMap<>();
            orders.forEach(o->lookup.put(o.id,o));
            db.query("SELECT l.order_id,l.title,l.cents,l.qty,l.item_id,r.stars FROM dining_line l "+
                "LEFT JOIN dining_review r ON l.order_id=r.order_id AND l.item_id=r.item_id WHERE l.order_id IN ("+
                String.join(",",Collections.nCopies(orders.size(),"?"))+")", r -> {
                    lookup.get(r.getString(1)).lines.add(new Line(r.getLong(5),r.getString(2),r.getInt(3),r.getInt(4),r.getInt(6)>0,new ArrayList<>()));
                },lookup.keySet().toArray());
            db.query("SELECT order_id,item_id,description,cents,qty FROM dining_selection WHERE order_id IN ("+
                String.join(",",Collections.nCopies(orders.size(),"?"))+") ORDER BY id",r->{
                    long item=r.getLong(2);
                    for (Line line:lookup.get(r.getString(1)).lines) if (line.item==item)
                        line.selections.add(new MenuOptions.Selection(r.getString(3),r.getInt(4),r.getInt(5)));
                },lookup.keySet().toArray());
        }
        return new Home(items,shop==null ? offers(a) : List.of(),orders,merchants.shops(a.user),payments!=null);
    }

    record Feedback(long item, int stars, String comment) {}
    record Review(int stars, String comment, String created) {}

    void review(Actor a,String id,Feedback f) {
        if (f.item<0 || f.stars<1 || f.stars>5 || f.comment==null || f.comment.length()>200)
            throw new ResponseStatusException(BAD_REQUEST,"请选择 1 至 5 星，评价最多 200 字");
        try {
            check(db.update("""
                INSERT INTO dining_review(order_id,shop_id,item_id,stars,comment_text,created_at)
                SELECT d.id,d.shop_id,?,?,?,UTC_TIMESTAMP(3) FROM dining_order d
                WHERE d.id=? AND d.state='DONE' AND d.buyer=? AND d.campus_id=?
                AND (?=0 OR EXISTS (SELECT 1 FROM dining_line l WHERE l.order_id=d.id AND l.item_id=?))
                """,f.item,f.stars,f.comment.strip(),id,a.user,a.campus,f.item,f.item)==1,"只能评价本人已完成订单中的门店或商品");
        } catch (DuplicateKeyException e) {
            throw new ResponseStatusException(CONFLICT,"本单已评价过该门店或商品");
        }
    }

    List<Review> reviews(Actor a,long shop,long item) {
        return db.query("""
            SELECT r.stars,r.comment_text,r.created_at FROM dining_review r
            JOIN shop s ON s.id=r.shop_id JOIN dining_store x ON x.shop_id=s.id
            WHERE s.campus_id=? AND s.state='ACTIVE' AND x.enabled=TRUE AND s.id=? AND r.item_id=?
            AND (?=0 OR EXISTS (SELECT 1 FROM dining_item i WHERE i.id=r.item_id AND i.listed=TRUE))
            ORDER BY r.created_at DESC LIMIT 30
            """,(r,n)->new Review(r.getInt(1),r.getString(2),Campaigns.utc(r,"created_at").toString()),
                a.campus,shop,item,item);
    }

    String place(Actor a, Cart c, String key) {
        if (key==null || !key.matches("[a-zA-Z0-9_-]{8,100}") || c.items==null || c.items.isEmpty() ||
            c.items.size()>20 || c.items.values().stream().anyMatch(q->q==null || q<1 || q>50) ||
            c.destination==null || c.destination.length()>100)
            throw new ResponseStatusException(BAD_REQUEST,"请检查购物车和配送地点");
        var sorted = new TreeMap<>(c.items);
        var choices=c.choices==null ? new TreeMap<Long,List<MenuOptions.Pick>>() : new TreeMap<>(c.choices);
        check(sorted.keySet().containsAll(choices.keySet()),"购物车选项与商品不一致");
        String id = Merchants.sha256(a.user+"|"+key);
        String hash = Merchants.sha256(c.shop+"|"+sorted+"|"+c.voucher+"|"+c.expected+"|"+
                (choices.isEmpty()?"":"choices:"+choices+"|")+c.destination);
        try {
            return tx.execute(t -> {
                db.update("""
                    INSERT INTO dining_order(id,fingerprint,buyer,shop_id,campus_id,destination,pickup,voucher_id,created_at)
                    VALUES(?,?,?,?,?,?,'',?,UTC_TIMESTAMP(3)) ON DUPLICATE KEY UPDATE id=id
                    """,id,hash,a.user,c.shop,a.campus,c.destination.strip(),c.voucher);
                boolean replay = db.queryForObject("SELECT fingerprint,state FROM dining_order WHERE id=? FOR UPDATE",
                    (r,n)->{
                        check(hash.equals(r.getString(1)),"请为新订单使用新的请求编号");
                        return !"NEW".equals(r.getString(2));
                    },id);
                if (replay) return id;
                check(!db.queryForList("""
                    SELECT s.id FROM shop s JOIN dining_store x ON x.shop_id=s.id
                    WHERE s.id=? AND s.campus_id=? AND s.state='ACTIVE' AND x.enabled=TRUE FOR UPDATE
                    """,Long.class,c.shop,a.campus).isEmpty(),"门店暂停接单");
                check(merchants.shops(a.user).stream().noneMatch(s->s.shopId().equals(""+c.shop)),"不能在自己的门店下单");
                int subtotal=0;
                String pickup=null;
                for (var entry : sorted.entrySet()) {
                    long item=entry.getKey();
                    int qty=entry.getValue();
                    check(db.update("""
                        UPDATE dining_item SET stock=stock-? WHERE id=? AND shop_id=? AND listed=TRUE AND stock>=?
                        AND (delivery=TRUE OR ?=TRUE)
                        """,qty,item,c.shop,qty,c.destination.isBlank())==1,"商品缺货、已下架或不支持配送");
                    db.update("""
                        INSERT INTO dining_line(order_id,item_id,title,cents,qty)
                        SELECT ?,id,title,cents,? FROM dining_item WHERE id=?
                        """,id,qty,item);
                    String point=db.queryForObject("SELECT pickup FROM dining_item WHERE id=?",String.class,item);
                    check(pickup==null || pickup.equals(point),"不同自提点请分开下单");
                    pickup=point;
                    int base=db.queryForObject("SELECT cents FROM dining_item WHERE id=?",Integer.class,item);
                    subtotal+=options.snapshot(id,item,base,qty,choices.get(item));
                }
                int discount=0;
                if (c.voucher!=null) {
                    var offer=offers(a).stream().filter(o->o.id.equals(""+c.voucher) && o.shop.equals(""+c.shop))
                        .findFirst().orElseThrow(()->new ResponseStatusException(CONFLICT,"优惠券不可用"));
                    check(subtotal>=offer.minimum,"未达到用券门槛");
                    discount=offer.discount;
                }
                check(c.expected==subtotal-discount,"金额有变化，请刷新后重新确认");
                check(c.expected>=0,"应付金额无效");
                boolean pay=payments!=null && c.expected>0;
                db.update("UPDATE dining_order SET state=?,pickup=?,total=?,discount=?,pending_voucher=? WHERE id=?",
                    pay?"WAIT_PAYMENT":"PENDING",pickup,c.expected,discount,c.voucher,id);
                if (pay) db.update("INSERT INTO dining_payment(order_id,state,retry_at) VALUES(?,'UNPAID',UTC_TIMESTAMP(3))",id);
                return id;
            });
        } catch (DuplicateKeyException e) {
            throw new ResponseStatusException(CONFLICT,"优惠券已在其他订单使用");
        }
    }

    private static final String EXPIRED = "COALESCE((SELECT paid_at FROM dining_payment WHERE order_id=dining_order.id),created_at) <= TIMESTAMPADD(MINUTE,-15,UTC_TIMESTAMP(3))";

    @Scheduled(fixedDelay=30000)
    void expire() {
        var ids=db.queryForList("SELECT id FROM dining_order WHERE state IN ('WAIT_PAYMENT','PAYING','PENDING') AND "+EXPIRED+
                " ORDER BY created_at LIMIT 100",String.class);
        for (String id:ids) tx.executeWithoutResult(t->{
            if (!db.queryForList("SELECT id FROM dining_order WHERE id=? AND state IN ('WAIT_PAYMENT','PAYING','PENDING') AND "+EXPIRED+
                    " FOR UPDATE",String.class,id).isEmpty()) cancel(id);
        });
    }

    private void cancel(String id) {
        db.update("""
            UPDATE dining_payment SET state=CASE state WHEN 'UNPAID' THEN 'CLOSED'
                WHEN 'PAID' THEN 'REFUNDING' ELSE state END,
                refund_cent=(SELECT total FROM dining_order WHERE id=?),retry_at=UTC_TIMESTAMP(3)
            WHERE order_id=? AND state IN ('UNPAID','PAYING','PAID')
            """,id,id);
        db.query("SELECT item_id,qty FROM dining_line WHERE order_id=? ORDER BY item_id", r->{
            db.update("UPDATE dining_item SET stock=stock+? WHERE id=?",r.getInt(2),r.getLong(1));
        },id);
        db.update("UPDATE dining_order SET state='CANCELLED',pending_voucher=NULL,destination='' WHERE id=?",id);
    }

    void move(Actor a, String id, String action, String trace) {
        move(a,id,action,trace,null);
    }

    void move(Actor a, String id, String action, String trace, Integer reward) {
        move(a,id,action,trace,reward,null);
    }

    void move(Actor a,String id,String action,String trace,Integer reward,Runnable verifyPickup) {
        record Order(long buyer,long shop,String state,boolean delivery,Long voucher,boolean expired) {}
        tx.executeWithoutResult(t->{
            var o=db.query("SELECT buyer,shop_id,state,destination,voucher_id,"+EXPIRED+
                " FROM dining_order WHERE id=? AND campus_id=? FOR UPDATE",
                (r,n)->new Order(r.getLong(1),r.getLong(2),r.getString(3),!r.getString(4).isEmpty(),
                    r.getObject(5,Long.class),r.getBoolean(6)),id,a.campus).stream().findFirst()
                .orElseThrow(()->new ResponseStatusException(NOT_FOUND,"找不到订单"));
            boolean buyer=a.user==o.buyer;
            if (!buyer) staff(a,o.shop,false);
            if (buyer && "mock-pay".equals(action)) {
                check(payments!=null,"模拟支付未开启");
                if ("PAYING".equals(o.state) || "PENDING".equals(o.state)) {
                    check(!db.queryForList("SELECT order_id FROM dining_payment WHERE order_id=? AND state IN ('PAYING','PAID')",String.class,id).isEmpty(),"非模拟支付订单");
                    return;
                }
                check("WAIT_PAYMENT".equals(o.state) && !o.expired,"订单不可支付或已超时");
                check(db.update("UPDATE dining_payment SET state='PAYING' WHERE order_id=? AND state='UNPAID'",id)==1,"支付状态已变化");
                db.update("UPDATE dining_order SET state='PAYING' WHERE id=?",id);
                return;
            }
            if (("PENDING".equals(o.state) || buyer && "WAIT_PAYMENT".equals(o.state)) && "cancel".equals(action)) {
                cancel(id);
                return;
            }
            String next;
            if (!buyer && "PENDING".equals(o.state) && "accept".equals(action)) {
                check(!o.expired,"订单已超时");
                if (o.voucher!=null) {
                    String code=db.queryForObject("SELECT code FROM voucher WHERE id=? AND user_id=?",
                        String.class,o.voucher,o.buyer);
                    var result=merchants.redeem(a.user,new Merchants.Form(o.shop,code),"dining-"+id,trace);
                    check(result.status()==OK && !result.redemption().replayed(),"券已不可用，请拒单");
                }
                next="PREPARING";
            } else if (!buyer && o.delivery && ("PREPARING".equals(o.state) || "UNCLAIMED".equals(o.state)) && "ready".equals(action)) {
                check(reward!=null && reward>=100 && reward<=20000,"请确认商家支付的跑腿酬金（1～200 元）");
                if ("PREPARING".equals(o.state)) {
                    db.update("INSERT INTO dining_delivery(order_id,reward_cent,next_sync) VALUES(?,?,UTC_TIMESTAMP(3))",id,reward);
                } else {
                    check(db.update("""
                        UPDATE dining_delivery SET attempt=attempt+1,reward_cent=?,errand_id=NULL,state='QUEUED',
                        version=version+1,next_sync=UTC_TIMESTAMP(3) WHERE order_id=? AND state='EXPIRED'
                        """,reward,id)==1,"订单已重新派送");
                }
                next="DISPATCHING";
            } else if (!buyer && "PREPARING".equals(o.state) && "ready".equals(action)) {
                next="READY";
            } else if (!buyer && "READY".equals(o.state) && "verify".equals(action) && verifyPickup!=null) {
                verifyPickup.run();
                next="DONE";
                countSales(id);
            } else if (buyer && "DELIVERING".equals(o.state) && "confirm".equals(action)) {
                next="DONE";
                countSales(id);
            } else throw new ResponseStatusException(CONFLICT,"当前订单状态或身份不允许该操作");
            db.update("UPDATE dining_order SET state=?,pending_voucher=NULL WHERE id=?",next,id);
        });
    }

    void countSales(String id) {
        db.query("SELECT item_id,qty FROM dining_line WHERE order_id=? ORDER BY item_id", r->{
            db.update("UPDATE dining_item SET sold=sold+? WHERE id=?",r.getInt(2),r.getLong(1));
        },id);
    }
}
