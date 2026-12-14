package com.starhub.marketing;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

/** MySQL's UTC_TIMESTAMP(n) for the H2 test database. */
public final class H2Clock {
    private H2Clock() {}

    public static Timestamp utc(int precision) {
        return Timestamp.valueOf(LocalDateTime.now(ZoneOffset.UTC));
    }
}
