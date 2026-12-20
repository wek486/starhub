package com.starhub.core;

import java.time.LocalDateTime;
import org.apache.ibatis.annotations.*;

@Mapper
public interface StudentMapper {
    /** V0.24: state ACTIVE / DISABLED / DELETED; passwordSet=false for WeChat-created accounts. */
    record Account(long id, String username, String passwordHash, long campusId, String campusName,
                   String state, boolean passwordSet, String disabledReason, LocalDateTime deleteAfter) {
        boolean active() { return "ACTIVE".equals(state); }
    }

    String SELECT = """
            SELECT a.user_id AS id, a.username, a.password_hash, c.id AS campus_id, c.name AS campus_name,
                   a.state, a.password_set, a.disabled_reason, a.delete_after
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
