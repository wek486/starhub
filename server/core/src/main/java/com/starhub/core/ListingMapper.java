package com.starhub.core;

import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface ListingMapper {
    @Select("SELECT campus_id FROM app_user WHERE id = #{userId}")
    Long campusOf(@Param("userId") long userId);

    List<Listing> findPage(@Param("campusId") long campusId,
                           @Param("offset") long offset, @Param("size") int size);

    long count(@Param("campusId") long campusId);

    Listing findOne(@Param("campusId") long campusId, @Param("id") long id);

    /** One batched recheck for a page of search hits. Order is restored by the caller. */
    List<Listing> visible(@Param("campusId") long campusId, @Param("ids") List<Long> ids,
                          @Param("categoryId") Long categoryId, @Param("minPriceCent") Long minPriceCent,
                          @Param("maxPriceCent") Long maxPriceCent);

    /** Degraded keyset page ordered by published_at DESC, id DESC. */
    List<Listing> browse(@Param("campusId") long campusId, @Param("q") String q,
                         @Param("categoryId") Long categoryId, @Param("minPriceCent") Long minPriceCent,
                         @Param("maxPriceCent") Long maxPriceCent, @Param("afterTime") LocalDateTime afterTime,
                         @Param("afterId") Long afterId, @Param("limit") int limit);

    List<Listing> suggest(@Param("campusId") long campusId, @Param("q") String q, @Param("limit") int limit);
}
