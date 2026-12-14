package com.starhub.core;

import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

@Service
public class PublishingService {
    public record Form(String title, String description, long categoryId, long priceCent,
                       List<String> imageIds, int version) {
        public Form {
            if (title == null || title.isBlank() || title.length()>80 ||
                    description == null || description.isBlank() || description.length()>2000 ||
                    priceCent < 1 || priceCent > 99999999 || categoryId < 1) {
                throw new IllegalArgumentException("商品信息不完整或超出范围");
            }
            title=title.strip();
            description=description.strip();
            if (imageIds == null || imageIds.size()>6 || imageIds.stream().distinct().count()!=imageIds.size()
                    || imageIds.stream().anyMatch(i -> i==null || !i.matches("[a-f0-9]{32}"))) {
                throw new IllegalArgumentException("图片无效或重复");
            }
        }
    }
    public record Review(String decision, String reason, int version) {}

    private final PublishingMapper db;
    private final ListingMapper users;
    private final OutboxWriter events;

    public PublishingService(PublishingMapper db, ListingMapper users, OutboxWriter events) {
        this.db = db;
        this.users = users;
        this.events = events;
    }

    private long campus(long seller) {
        Long id=users.campusOf(seller);
        if (id==null) throw new ResponseStatusException(FORBIDDEN,"当前账号未绑定校区");
        return id;
    }

    private void checkUpdate(int rows) {
        if (rows!=1) throw new ResponseStatusException(CONFLICT,"状态或版本已变化，请刷新后再试");
    }

    private void checkOwner(long seller,long id) {
        Listing current=db.byId(id);
        if (current==null || !Long.toString(seller).equals(current.sellerId()))
            throw new ResponseStatusException(NOT_FOUND,"商品不存在或不可见");
    }

    @Transactional
    public Listing save(long seller, Long existing, Form form, String requestId) {
        long campus=campus(seller);
        if (db.category(form.categoryId())!=1) throw new ResponseStatusException(BAD_REQUEST,"分类不存在");
        long id;
        if (existing==null) {
            id=ThreadLocalRandom.current().nextLong(1_000_000,9_000_000_000_000_000L);
            db.create(id,seller,campus,form);
        } else {
            id=existing;
            checkOwner(seller,id);
            checkUpdate(db.edit(id,seller,campus,form));
            db.detach(id);
        }
        for(int i=0; i<form.imageIds().size(); i++) {
            if(db.attach(id,i,form.imageIds().get(i),seller)!=1)
                throw new ResponseStatusException(BAD_REQUEST,"请使用本人上传的图片");
        }
        return events.listing(db.byId(id), requestId);
    }

    @Transactional
    public Listing submit(long seller,long id,int version,String requestId) {
        checkOwner(seller,id);
        if(db.byId(id).images().isEmpty()) throw new ResponseStatusException(BAD_REQUEST,"请至少上传一张图片");
        checkUpdate(db.submit(id,seller,campus(seller),version));
        return events.listing(db.byId(id), requestId);
    }

    public record Price(long priceCent, int version) {
        public Price {
            if (priceCent < 1 || priceCent > 99999999) throw new IllegalArgumentException("价格超出范围");
        }
    }

    @Transactional
    public Listing price(long seller, long id, Price price, String requestId) {
        checkOwner(seller, id);
        checkUpdate(db.price(id, seller, campus(seller), price));
        return events.listing(db.byId(id), requestId);
    }

    @Transactional
    public Listing withdraw(long seller, long id, int version, String requestId) {
        checkOwner(seller, id);
        checkUpdate(db.withdraw(id, seller, campus(seller), version));
        return events.listing(db.byId(id), requestId);
    }

    public List<Listing> queue(String status) {
        if (!List.of("PENDING","REJECTED","ON_SALE").contains(status))
            throw new ResponseStatusException(BAD_REQUEST,"审核状态无效");
        return db.queue(status);
    }

    @Transactional
    public Listing review(long operator,long id,Review review,String requestId) {
        boolean reject="REJECT".equals(review.decision());
        String reason=reject && review.reason()!=null ? review.reason().strip() : "";
        if(!reject && !"APPROVE".equals(review.decision()) || reject && (reason.isEmpty() || reason.length()>500))
            throw new ResponseStatusException(BAD_REQUEST,"请选择审核结果，驳回需填写 1 至 500 字原因");
        checkUpdate(db.review(id,review.version(),reject?"REJECTED":"ON_SALE",reason));
        db.audit(id,review.version(),operator,review.decision(),reason,requestId);
        return events.listing(db.byId(id), requestId);
    }
}
