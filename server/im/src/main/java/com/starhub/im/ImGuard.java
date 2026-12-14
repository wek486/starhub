package com.starhub.im;

import com.starhub.common.ApiResponse;
import com.starhub.common.RequestIds;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

/**
 * Request id, public/protected boundary and authentication for every IM request. Public: GET
 * /api/v1/im/health, and the WebSocket handshake /api/v1/im/ws (it carries no credential: the first
 * frame must present a one-time ticket, see {@link ChatSocket}). Everything else under /api/v1/im/**
 * and /api/v1/conversations/** needs a valid Core access token whose device session is still alive.
 * Writes need X-StarHub-Client: web and must not come from another site (Sec-Fetch-Site), as in Core.
 * The request log has method, path and status only: never a token, a ticket or a message.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
class ImGuard extends OncePerRequestFilter {
    static final String STUDENT = "starhub.student";
    static final String HEALTH = "/api/v1/im/health";
    static final String SOCKET = "/api/v1/im/ws";
    private static final Logger log = LoggerFactory.getLogger(ImGuard.class);
    private static final Set<String> READS = Set.of("GET", "HEAD");

    enum Access { PUBLIC, PROTECTED, NOT_FOUND }

    private final StudentToken tokens;
    private final ObjectMapper json;

    ImGuard(StudentToken tokens, ObjectMapper json) {
        this.tokens = tokens;
        this.json = json;
    }

    static Access classify(String method, String path) {
        if ((HEALTH.equals(path) || SOCKET.equals(path)) && READS.contains(method)) return Access.PUBLIC;
        if (path.startsWith("/api/v1/im/") || path.equals("/api/v1/conversations") || path.startsWith("/api/v1/conversations/"))
            return Access.PROTECTED;
        return Access.NOT_FOUND;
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
                case PROTECTED -> {
                    if (!READS.contains(req.getMethod()) && (!"web".equals(req.getHeader("X-StarHub-Client"))
                            || (req.getHeader("Sec-Fetch-Site") != null && !"same-origin".equals(req.getHeader("Sec-Fetch-Site"))))) {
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
