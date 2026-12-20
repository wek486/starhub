package com.starhub.core;

import jakarta.servlet.http.HttpServletRequest;

/**
 * V0.24: the network a request came from, reduced to a prefix (IPv4 a.b.*.*, IPv6 first three groups).
 * Only the masked value is ever stored or shown. X-Forwarded-For is trusted only when the direct peer is
 * a loopback address (the local gateway / Nginx); otherwise a client could claim any address.
 */
final class ClientNetwork {
    private ClientNetwork() {}

    static String of(HttpServletRequest request) {
        if (request == null) return "";
        String peer = request.getRemoteAddr();
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && loopback(peer)) {
            String first = forwarded.split(",")[0].strip();
            if (!first.isEmpty()) peer = first;
        }
        return mask(peer);
    }

    static boolean loopback(String ip) {
        return ip != null && (ip.startsWith("127.") || ip.equals("::1") || ip.equals("0:0:0:0:0:0:0:1"));
    }

    static String mask(String ip) {
        if (ip == null || ip.isBlank() || ip.length() > 64) return "";
        if (ip.matches("\\d{1,3}(\\.\\d{1,3}){3}")) {
            if (loopback(ip)) return "本机";
            String[] p = ip.split("\\.");
            return p[0] + "." + p[1] + ".*.*";
        }
        if (ip.contains(":")) {
            if (loopback(ip)) return "本机";
            String[] g = ip.split(":");
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < Math.min(3, g.length); i++) out.append(g[i].isEmpty() ? "0" : g[i].toLowerCase()).append(':');
            return out.append("*").toString();
        }
        return "";
    }
}
