package com.starhub.core;

import java.util.ArrayList;
import java.util.List;

/**
 * Highlights as plain text segments, never markup. The browser renders each segment with text
 * interpolation, so titles such as "&lt;b&gt;" stay literal text. Matching is a case-insensitive
 * substring, the same rule used by the search filter and the MySQL fallback.
 */
final class Highlighter {
    static final int BEFORE = 24;
    static final int AFTER = 66;
    static final int PLAIN = 80;

    record Segment(String text, boolean hit) {}

    record Highlight(List<Segment> title, List<Segment> description, boolean titleHit, boolean descriptionHit) {}

    private Highlighter() {}

    static int find(String text, String q, int from) {
        for (int i = from; i + q.length() <= text.length(); i++)
            if (text.regionMatches(true, i, q, 0, q.length())) return i;
        return -1;
    }

    static List<Segment> segments(String text, String q) {
        var result = new ArrayList<Segment>();
        if (text == null || text.isEmpty()) return result;
        if (q == null || q.isEmpty()) {
            result.add(new Segment(text, false));
            return result;
        }
        int at = 0;
        for (int hit = find(text, q, 0); hit >= 0; hit = find(text, q, at)) {
            if (hit > at) result.add(new Segment(text.substring(at, hit), false));
            result.add(new Segment(text.substring(hit, hit + q.length()), true));
            at = hit + q.length();
        }
        if (at < text.length()) result.add(new Segment(text.substring(at), false));
        return result;
    }

    /** Short window around the first description hit, with an ellipsis where text was cut. */
    static List<Segment> excerpt(String text, String q) {
        if (text == null) return List.of();
        int hit = q == null || q.isEmpty() ? -1 : find(text, q, 0);
        int start, end;
        if (hit < 0) {
            start = 0;
            end = Math.min(text.length(), PLAIN);
        } else {
            start = Math.max(0, hit - BEFORE);
            end = Math.min(text.length(), hit + q.length() + AFTER);
        }
        // Do not split a surrogate pair.
        if (start > 0 && Character.isLowSurrogate(text.charAt(start))) start--;
        if (end < text.length() && Character.isLowSurrogate(text.charAt(end))) end++;
        var parts = new ArrayList<Segment>();
        if (start > 0) parts.add(new Segment("…", false));
        parts.addAll(segments(text.substring(start, end), hit < 0 ? "" : q));
        if (end < text.length()) parts.add(new Segment("…", false));
        return parts;
    }

    static Highlight of(Listing listing, String q) {
        if (q == null || q.isEmpty()) return null;
        return new Highlight(segments(listing.title(), q), excerpt(listing.description(), q),
            find(listing.title(), q, 0) >= 0, listing.description() != null && find(listing.description(), q, 0) >= 0);
    }
}
