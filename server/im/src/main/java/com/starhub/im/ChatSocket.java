package com.starhub.im;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * /api/v1/im/ws. The handshake is public (Origin must be an allowed page origin when present); the
 * first frame must be {"t":"auth","ticket":"..."} within auth-timeout-ms. Afterwards:
 * <pre>
 * client: {"t":"ping"}                    server: {"t":"pong","v":"digest"}   (v changes when any lastSeq/readSeq does)
 * client: {"t":"sync"}                    server: {"t":"sync","items":[{c,lastSeq,readSeq,peerReadSeq}]}
 * client: {"t":"delivered","c":"12","seq":7}  routed to the other member as {"t":"delivered","c":"12","seq":7}
 * </pre>
 * There is no subscribe-by-id: a socket only ever receives events of conversations its user is a
 * member of (recipients are fixed in the outbox row from conversation_member), and a "delivered" frame
 * is checked against membership before it is routed. Close codes: 4401 ticket invalid or device session
 * ended (logout, device removed, session expired); 4408 no auth frame in time or heartbeat missed;
 * 4002 maximum connection age reached (reconnect with a new ticket); 1001 instance shutting down.
 */
@Component
class ChatSocket extends TextWebSocketHandler {
    private static final Logger log = LoggerFactory.getLogger(ChatSocket.class);
    static final CloseStatus SESSION_ENDED = new CloseStatus(4401, "session ended");
    static final CloseStatus TIMEOUT = new CloseStatus(4408, "timeout");
    static final CloseStatus REAUTH = new CloseStatus(4002, "reconnect");

    private final Tickets tickets;
    private final Router router;
    private final Chats chats;
    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final long authTimeout, heartbeat, idleTimeout, maxAge;
    private final Map<String, Router.Conn> sockets = new ConcurrentHashMap<>();
    private int failedSessionChecks;

    ChatSocket(Tickets tickets, Router router, Chats chats, StringRedisTemplate redis, ObjectMapper json,
               @Value("${starhub.im.auth-timeout-ms}") long authTimeout, @Value("${starhub.im.heartbeat-ms}") long heartbeat,
               @Value("${starhub.im.idle-timeout-ms}") long idleTimeout,
               @Value("${starhub.im.max-connection-age-ms}") long maxAge) {
        this.tickets = tickets;
        this.router = router;
        this.chats = chats;
        this.redis = redis;
        this.json = json;
        this.authTimeout = authTimeout;
        this.heartbeat = heartbeat;
        this.idleTimeout = idleTimeout;
        this.maxAge = maxAge;
    }

    int open() {
        return sockets.size();
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        sockets.put(session.getId(), new Router.Conn(new ConcurrentWebSocketSessionDecorator(session, 5000, 512 * 1024)));
    }

    private String frame(Object... pairs) {
        Map<String, Object> f = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) f.put((String) pairs[i], pairs[i + 1]);
        return json.writeValueAsString(f);
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        Router.Conn conn = sockets.get(session.getId());
        if (conn == null) return;
        conn.lastSeen.set(System.currentTimeMillis());
        JsonNode f;
        try {
            f = json.readTree(message.getPayload());
        } catch (RuntimeException malformed) {
            conn.close(CloseStatus.BAD_DATA);
            return;
        }
        String type = f.path("t").asString("");
        try {
            if (!conn.authenticated()) {
                StudentToken.Student student = "auth".equals(type) ? tickets.consume(f.path("ticket").asString(null)) : null;
                if (student == null) {
                    conn.close(SESSION_ENDED);
                    return;
                }
                conn.userId = student.userId();
                conn.sid = student.sid();
                router.register(conn);
                conn.send(frame("t", "ready", "node", router.nodeId, "userId", Long.toString(student.userId()),
                        "heartbeatMs", heartbeat, "serverTime", System.currentTimeMillis()));
                log.info("socket open user={} node={}", student.userId(), router.nodeId);
                return;
            }
            switch (type) {
                case "ping" -> conn.send(frame("t", "pong", "v", chats.syncVersion(conn.userId)));
                case "sync" -> conn.send(frame("t", "sync", "items", chats.syncState(conn.userId)));
                case "delivered" -> delivered(conn, f);
                default -> { /* unknown frames are ignored for forward compatibility */ }
            }
        } catch (RuntimeException unavailable) {
            // Database or Redis trouble: the client reconnects with backoff and resyncs from MySQL.
            log.warn("socket frame {} failed for user {}: {}", type, conn.userId, unavailable.getClass().getSimpleName());
            conn.close(CloseStatus.SERVER_ERROR);
        }
    }

    private void delivered(Router.Conn conn, JsonNode f) {
        String c = f.path("c").asString("");
        long seq = f.path("seq").asLong(0);
        if (!c.matches("[1-9][0-9]{0,18}") || seq < 1) return;
        Chats.Membership m = chats.memberOrNull(conn.userId, Long.parseLong(c));
        if (m == null || seq > m.lastSeq()) return;
        router.push(List.of(m.peerId()), frame("t", "delivered", "c", c, "seq", seq));
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        Router.Conn conn = sockets.remove(session.getId());
        if (conn != null) router.unregister(conn);
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        Router.Conn conn = sockets.get(session.getId());
        if (conn != null) conn.close(CloseStatus.SESSION_NOT_RELIABLE);
    }

    /**
     * Every sweep-ms: drop unauthenticated sockets after auth-timeout-ms and silent ones after
     * idle-timeout-ms, ask long-lived ones to reconnect, close every socket whose device session no
     * longer exists in Core's Redis (logout, removed device, expiry), and refresh this node's routes.
     */
    @Scheduled(fixedDelayString = "${starhub.im.sweep-ms}", initialDelay = 1000)
    void sweep() {
        long now = System.currentTimeMillis();
        List<Router.Conn> live = new java.util.ArrayList<>();
        for (Router.Conn conn : sockets.values()) {
            if (!conn.authenticated()) {
                if (now - conn.openedAt > authTimeout) conn.close(TIMEOUT);
            } else if (now - conn.lastSeen.get() > idleTimeout) {
                conn.close(TIMEOUT);
            } else if (now - conn.openedAt > maxAge) {
                conn.close(REAUTH);
            } else live.add(conn);
        }
        if (live.isEmpty()) {
            failedSessionChecks = 0;
            return;
        }
        try {
            List<Object> owners = redis.executePipelined((RedisCallback<Object>) connection -> {
                for (Router.Conn conn : live)
                    connection.hashCommands().hGet((StudentToken.SESSION_PREFIX + conn.sid).getBytes(), "uid".getBytes());
                return null;
            });
            for (int i = 0; i < live.size(); i++) {
                Router.Conn conn = live.get(i);
                if (!Long.toString(conn.userId).equals(owners.get(i))) {
                    log.info("socket closed: device session ended for user {}", conn.userId);
                    conn.close(SESSION_ENDED);
                }
            }
            failedSessionChecks = 0;
        } catch (RuntimeException redisDown) {
            log.warn("Socket sweep could not reach Redis: {}", redisDown.getClass().getSimpleName());
            // A transient failure is tolerable. After three failed sweeps require a fresh ticket.
            if (++failedSessionChecks >= 3)
                for (Router.Conn conn : live) conn.close(CloseStatus.SERVER_ERROR);
            return;
        }
        try {
            router.refreshAll();
        } catch (RuntimeException refreshFailed) {
            log.warn("Socket route refresh failed: {}", refreshFailed.getClass().getSimpleName());
        }
    }

    /** Graceful stop: tell clients to reconnect (to another instance) right away. */
    @PreDestroy
    void shutdown() {
        for (Router.Conn conn : sockets.values()) conn.close(CloseStatus.GOING_AWAY);
    }
}
