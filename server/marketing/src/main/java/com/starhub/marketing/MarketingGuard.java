package com.starhub.marketing;

import com.starhub.common.ApiResponse;
import com.starhub.common.RequestIds;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

/**
 * Request id, public/protected boundary and authentication for every marketing request.
 * Only GET /api/v1/marketing/health is public. /api/v1/marketing/** and /api/v1/merchant/** (V0.8)
 * need a valid student token (merchant rights are checked per shop by Merchants);
 * the verified identity is stored as a request attribute, never read from a header.
 * /internal/marketing/** (never routed by the gateway; the service listens on loopback) needs the
 * internal key and a numeric operator id supplied by the RuoYi module after its own permission check.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
class MarketingGuard extends OncePerRequestFilter {
    static final String STUDENT = "starhub.student";
    static final String TOKEN = "starhub.token";
    static final String OPERATOR = "starhub.operator";
    static final String PUBLIC_HEALTH = "/api/v1/marketing/health";
    private static final Logger log = LoggerFactory.getLogger(MarketingGuard.class);
    private static final Set<String> READS = Set.of("GET", "HEAD");

    enum Access { PUBLIC, PROTECTED, INTERNAL, NOT_FOUND }

    private final StudentToken tokens;
    private final ObjectMapper json;
    private final byte[] internalKey;

    MarketingGuard(StudentToken tokens, ObjectMapper json, @Value("${STARHUB_INTERNAL_KEY:}") String internalKey) {
        this.tokens = tokens;
        this.json = json;
        // Without a configured key (V0.6 style start) the internal API stays closed.
        this.internalKey = internalKey.length() >= 32 ? internalKey.getBytes(StandardCharsets.UTF_8) : null;
    }

    static Access classify(String method, String path) {
        if (PUBLIC_HEALTH.equals(path) && READS.contains(method)) return Access.PUBLIC;
        if (path.startsWith("/api/v1/marketing/")) return Access.PROTECTED;
        if (path.startsWith("/api/v1/merchant/")) return Access.PROTECTED;
        if (path.startsWith("/internal/marketing/")) return Access.INTERNAL;
        return Access.NOT_FOUND;
    }

    static boolean internal(byte[] expected, String key, String operator) {
        return expected != null && key != null && operator != null && operator.matches("[1-9][0-9]{0,17}")
                && MessageDigest.isEqual(key.getBytes(StandardCharsets.UTF_8), expected);
    }

    private void error(HttpServletRequest req, HttpServletResponse res, int code, String message) throws IOException {
        res.setStatus(code);
        res.setContentType("application/json;charset=UTF-8");
        res.getWriter().write(json.writeValueAsString(ApiResponse.error(code, message, (String) req.getAttribute("requestId"))));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        // V0.15: keep the gateway's ID so one ID spans gateway, this service and its calls to Core.
        String requestId = RequestIds.accept(req.getHeader(RequestIds.HEADER));
        long started = System.nanoTime();
        MDC.put(RequestIds.MDC_KEY, requestId);
        req.setAttribute("requestId", requestId);
        res.setHeader(RequestIds.HEADER, requestId);
        res.setHeader("Cache-Control", "no-store");
        try {
            switch (classify(req.getMethod(), req.getRequestURI())) {
                case PUBLIC -> chain.doFilter(req, res);
                case NOT_FOUND -> error(req, res, 404, "接口不存在");
                case INTERNAL -> {
                    String operator = req.getHeader("X-Operator-Id");
                    if (!internal(internalKey, req.getHeader("X-Internal-Key"), operator)) {
                        error(req, res, 403, "内部身份无效");
                        return;
                    }
                    req.setAttribute(OPERATOR, Long.valueOf(operator));
                    chain.doFilter(req, res);
                }
                case PROTECTED -> {
                    if (!READS.contains(req.getMethod()) && !"web".equals(req.getHeader("X-StarHub-Client"))) {
                        error(req, res, 403, "请求来源无效");
                        return;
                    }
                    String auth = req.getHeader("Authorization");
                    StudentToken.Student student;
                    try {
                        student = auth != null && auth.startsWith("Bearer ") ? tokens.verify(auth.substring(7)) : null;
                    } catch (DataAccessException unavailable) {
                        error(req, res, 503, "会话服务暂时不可用");
                        return;
                    }
                    if (student == null) {
                        error(req, res, 401, "请重新登录");
                        return;
                    }
                    req.setAttribute(STUDENT, student);
                    req.setAttribute(TOKEN, auth.substring(7));
                    chain.doFilter(req, res);
                }
            }
        } finally {
            log.info("requestId={} {} {} status={} {}ms", requestId, req.getMethod(), req.getRequestURI(), res.getStatus(),
                    (System.nanoTime() - started) / 1_000_000);
            MDC.remove(RequestIds.MDC_KEY);
        }
    }
}
