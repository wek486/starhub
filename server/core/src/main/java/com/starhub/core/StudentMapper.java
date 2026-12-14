package com.starhub.core;

import org.apache.ibatis.annotations.*;

@Mapper
public interface StudentMapper {
    record Account(long id, String username, String passwordHash, long campusId, String campusName) {}

    String SELECT = """
            SELECT a.user_id AS id, a.username, a.password_hash, c.id AS campus_id, c.name AS campus_name
            FROM student_account a
            JOIN app_user u ON a.user_id=u.id JOIN campus c ON u.campus_id=c.id
            """;

    @Select(SELECT + " WHERE a.username=#{username}")
    Account find(String username);

    @Select(SELECT + " WHERE a.user_id=#{id}")
    Account byId(long id);

    @Insert("INSERT INTO student_account(user_id, username, password_hash) VALUES(#{id},#{username},#{hash})")
    void seed(@Param("id") long id, @Param("username") String username, @Param("hash") String hash);
}
