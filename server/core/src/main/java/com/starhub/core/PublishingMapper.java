package com.starhub.core;

import java.util.List;
import org.apache.ibatis.annotations.*;

@Mapper
public interface PublishingMapper {
    record Category(String id, String name) {}

    @Select("SELECT id,name FROM category ORDER BY id")
    List<Category> categories();

    @Select("SELECT COUNT(*) FROM category WHERE id=#{id}")
    int category(long id);

    Listing byId(long id);
    List<Listing> mine(long sellerId);
    List<Listing> queue(String status);

    @Insert("""
            INSERT INTO listing(id,seller_id,campus_id,title,description,price_cent,category_id,status)
            VALUES(#{id},#{seller},#{campus},#{form.title},#{form.description},#{form.priceCent},#{form.categoryId},'DRAFT')
            """)
    void create(long id,long seller,long campus,PublishingService.Form form);

    @Update("""
            UPDATE listing SET title=#{form.title},description=#{form.description},price_cent=#{form.priceCent},
            category_id=#{form.categoryId},status='DRAFT',reason=NULL,version=version+1
            WHERE id=#{id} AND seller_id=#{seller} AND campus_id=#{campus}
            AND status IN ('DRAFT','REJECTED') AND version=#{form.version}
            """)
    int edit(long id,long seller,long campus,PublishingService.Form form);

    @Update("""
            UPDATE listing SET status='PENDING',version=version+1
            WHERE id=#{id} AND seller_id=#{seller} AND campus_id=#{campus} AND status='DRAFT'
              AND version=#{version}
              AND EXISTS (SELECT 1 FROM listing_image WHERE listing_id=#{id})
            """)
    int submit(long id,long seller,long campus,int version);

    @Update("""
            UPDATE listing SET status=#{status},reason=#{reason},version=version+1,
              published_at=IF(#{status}='ON_SALE',UTC_TIMESTAMP(),NULL)
            WHERE id=#{id} AND seller_id IS NOT NULL AND status='PENDING'
              AND campus_id IN (1,2) AND version=#{version}
            """)
    int review(long id,int version,String status,String reason);

    @Insert("""
            INSERT INTO review_log(listing_id,reviewed_version,operator_id,decision,reason,request_id)
            VALUES(#{id},#{version},#{operator},#{decision},#{reason},#{requestId})
            """)
    void audit(long id,int version,long operator,String decision,String reason,String requestId);

    @Update("""
            UPDATE listing SET price_cent=#{price.priceCent},version=version+1
            WHERE id=#{id} AND seller_id=#{seller} AND campus_id=#{campus}
              AND status='ON_SALE' AND active_order_id IS NULL AND version=#{price.version}
            """)
    int price(long id, long seller, long campus, PublishingService.Price price);

    @Update("""
            UPDATE listing SET status='DRAFT',published_at=NULL,version=version+1
            WHERE id=#{id} AND seller_id=#{seller} AND campus_id=#{campus}
              AND status='ON_SALE' AND active_order_id IS NULL AND version=#{version}
            """)
    int withdraw(long id, long seller, long campus, int version);

    @Delete("DELETE FROM listing_image WHERE listing_id=#{id}")
    void detach(long id);

    @Insert("""
            INSERT INTO listing_image(listing_id,position,object_key)
            SELECT #{id},#{pos},id FROM media_object WHERE id=#{image} AND owner_id=#{seller}
            """)
    int attach(long id,int pos,String image,long seller);

    @Insert("INSERT INTO media_object(id,owner_id,storage) VALUES(#{id},#{owner},#{storage})")
    void saveMedia(String id,long owner,String storage);

    @Select("""
            SELECT m.storage FROM media_object m WHERE m.id=#{id} AND (m.owner_id=#{user} OR EXISTS (
              SELECT 1 FROM listing_image i JOIN listing l ON l.id=i.listing_id
              JOIN app_user u ON u.campus_id=l.campus_id
              WHERE i.object_key=m.id AND l.status='ON_SALE' AND u.id=#{user})
              OR EXISTS (SELECT 1 FROM campus_event e JOIN app_user u ON u.campus_id=e.campus_id
                WHERE e.cover_id=m.id AND u.id=#{user})
              OR EXISTS (SELECT 1 FROM trade_order o
                WHERE o.buyer_id=#{user} AND JSON_CONTAINS(o.snapshot,JSON_OBJECT('id',m.id),'$.images')))
            """)
    String readable(String id,long user);

    @Select("""
            SELECT m.storage FROM media_object m WHERE m.id=#{id} AND EXISTS (
              SELECT 1 FROM listing_image i JOIN listing l ON l.id=i.listing_id
              WHERE i.object_key=m.id AND l.campus_id IN (1,2) AND l.status IN ('PENDING','ON_SALE','REJECTED'))
            """)
    String reviewable(String id);
}
