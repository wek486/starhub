package com.starhub.core;

import jakarta.servlet.http.HttpServletRequest;

/**
 * V0.24: the network a request came from, reduced to a prefix (IPv4 a.b.*.*, IPv6 first three groups).
 * Only the masked value is ever stored or shown. X-StarHub-Client-IP (set by the gateway) and X-Forwarded-For
 * are trusted only when the direct peer is a loopback address; otherwise a client could claim any address.
 */
final class ClientNetwork {
    private ClientNetwork() {}

    static String of(HttpServletRequest request) {
        if (request == null) return "";
        String peer = request.getRemoteAddr();
        if (loopback(peer)) {
            // The gateway resolves the client from trusted proxies and passes it on; direct calls
            // from a local proxy (tests, tools) may still use X-Forwarded-For.
            String resolved = request.getHeader("X-StarHub-Client-IP");
            String forwarded = request.getHeader("X-Forwarded-For");
            if (resolved != null && !resolved.isBlank()) peer = resolved.strip();
            else if (forwarded != null && !forwarded.split(",")[0].isBlank()) peer = forwarded.split(",")[0].strip();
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
