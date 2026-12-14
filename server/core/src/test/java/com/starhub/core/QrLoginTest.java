package com.starhub.core;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;

class QrLoginTest {
    @Test void codesAreLowercaseHex128() {
        assertEquals("0123456789abcdef0123456789abcdef", QrLogin.code("0123456789abcdef0123456789abcdef"));
        for (String bad : new String[]{null, "", "0123456789ABCDEF0123456789ABCDEF", "0123456789abcdef", "starhub:qr:0123456789abcdef0123456789abcdef"})
            assertThrows(ResponseStatusException.class, () -> QrLogin.code(bad));
    }

    @Test void deviceLabelFallsBackToComputer() {
        assertEquals("Windows · 星集桌面", QrLogin.device("  Windows · 星集桌面 "));
        assertEquals("电脑", QrLogin.device(null));
        assertEquals("电脑", QrLogin.device("x".repeat(41)));
        assertEquals("电脑", QrLogin.device("a\nb"));
    }

    @Test void scannerNameIsMasked() {
        assertEquals("st***1", QrLogin.mask("student1"));
        assertEquals("a***", QrLogin.mask("ab"));
        assertEquals("a***", QrLogin.mask("abcd"));
        assertEquals("ab***e", QrLogin.mask("abcde"));
    }

    @Test void noticeTextIsCutByCodePoint() {
                assertEquals("一二三四…", NoticeCenter.cut("一二三四五六", 5));
        assertEquals("😀😀…", NoticeCenter.cut("😀😀😀😀", 3));
        assertEquals("a b", NoticeCenter.cut("a \n b", 10));
    }
}
