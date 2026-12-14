package com.starhub.core;

import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class HighlighterTest {
    private static String join(List<Highlighter.Segment> parts) {
        return parts.stream().map(Highlighter.Segment::text).reduce("", String::concat);
    }

    @Test void splitsEveryCaseInsensitiveOccurrenceIntoTextSegments() {
        var parts = Highlighter.segments("RTX 3060 显卡，rtx 送原盒", "rtx");
        assertEquals(List.of(new Highlighter.Segment("RTX", true), new Highlighter.Segment(" 3060 显卡，", false),
            new Highlighter.Segment("rtx", true), new Highlighter.Segment(" 送原盒", false)), parts);
        assertEquals("RTX 3060 显卡，rtx 送原盒", join(parts));
    }

    @Test void markupStaysLiteralText() {
        var parts = Highlighter.segments("<b>加粗</b> 台灯 <script>", "<b>");
        assertEquals("<b>", parts.getFirst().text());
        assertTrue(parts.getFirst().hit());
        assertEquals("<b>加粗</b> 台灯 <script>", join(parts));
    }

    @Test void excerptKeepsAWindowAroundTheFirstHit() {
        String text = "前".repeat(100) + "降噪耳机" + "后".repeat(200);
        var parts = Highlighter.excerpt(text, "降噪耳机");
        assertEquals("…", parts.getFirst().text());
        assertEquals("…", parts.getLast().text());
        assertTrue(parts.stream().anyMatch(p -> p.hit() && p.text().equals("降噪耳机")));
        assertTrue(join(parts).length() <= Highlighter.BEFORE + 4 + Highlighter.AFTER + 2);
        assertEquals(Highlighter.PLAIN, join(Highlighter.excerpt("无".repeat(300), "耳机")).length() - 1);
        assertEquals("短描述", join(Highlighter.excerpt("短描述", "耳机")));
    }

    @Test void doesNotSplitSurrogatePairs() {
        String text = "😀".repeat(40) + "耳机" + "😀".repeat(60);
        for (var part : Highlighter.excerpt(text, "耳机")) {
            assertFalse(Character.isLowSurrogate(part.text().charAt(0)));
            assertFalse(Character.isHighSurrogate(part.text().charAt(part.text().length() - 1)));
        }
    }

    @Test void flagsWhereTheKeywordMatched() {
        var item = StubListings.item(1, 1, "台灯", "宿舍降噪耳机旁的台灯", 1, null);
        var h = Highlighter.of(item, "耳机");
        assertFalse(h.titleHit());
        assertTrue(h.descriptionHit());
        assertNull(Highlighter.of(item, ""));
        assertTrue(Highlighter.segments("", "x").isEmpty());
        assertEquals(List.of(new Highlighter.Segment("100% 新", false)), Highlighter.segments("100% 新", ""));
        assertEquals("100%", Highlighter.segments("100% 新", "100%").getFirst().text());
    }
}
