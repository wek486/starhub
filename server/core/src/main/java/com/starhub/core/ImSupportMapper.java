package com.starhub.core;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

/** V0.9 read-only queries behind ImSupportController. */
@Mapper
public interface ImSupportMapper {
    @Select("""
            SELECT l.id, l.campus_id, l.seller_id, a.username AS seller_name, l.status, l.title, l.price_cent,
                   (SELECT i.object_key FROM listing_image i WHERE i.listing_id = l.id ORDER BY i.position LIMIT 1) AS image
            FROM listing l LEFT JOIN student_account a ON a.user_id = l.seller_id
            WHERE l.id = #{id}
            """)
    ImSupportController.ImListing listing(long id);

    @Select("""
            SELECT a.user_id AS id, a.username AS name, u.campus_id
            FROM student_account a JOIN app_user u ON u.id = a.user_id
            WHERE a.user_id = #{id}
            """)
    ImSupportController.ImUser user(long id);
}
