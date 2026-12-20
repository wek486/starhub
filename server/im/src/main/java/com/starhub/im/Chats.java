package com.starhub.im;

import com.starhub.im.Views.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

/**
 * Conversations, messages and read cursors. All rules that protect the data live here, not in the
 * controllers or the socket:
 * <ul>
 *   <li>membership and campus are checked on every call; a non-member gets the same 404 as a missing id;</li>
 *   <li>the sender is always the authenticated user, never a field of the request;</li>
 *   <li>a message is written in one short transaction: lock the conversation row, allocate last_seq+1,
 *       insert the message, advance the conversation and insert the outbox event. Only /read marks messages read.
 *       Any failure rolls all of it back, so no seq is ever consumed by a failed or replayed send;</li>
 *   <li>(sender, clientMsgId) is unique: a retry returns the stored message and seq, the same key with a
 *       different conversation or body is 409 CLIENT_MSG_ID_REUSED;</li>
 *   <li>Core is called before the transaction, never inside it.</li>
 * </ul>
 * Listing rules: a conversation can be opened only for a listing on sale in the caller's campus (an
 * existing one is returned whatever the listing's state). Members can always read their history. They
 * can keep writing while the listing is ON_SALE, RESERVED or SOLD; when it was withdrawn (DRAFT), is under
 * review again (PENDING), was rejected or no longer exists, the conversation is read-only and live
 * listing facts are hidden. Cards can only be made of listings on sale in the campus; the snapshot is
 * built here from Core, and the page behind a card asks Core again.
 */
@Service
public class Chats {
    private static final Logger log = LoggerFactory.getLogger(Chats.class);
    static final Pattern CLIENT_ID = Pattern.compile("[A-Za-z0-9_-]{8,64}");
    static final String TEXT = "TEXT", CARD = "LISTING_CARD", FILE = "FILE";

    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final Directory directory;
    private final Outbox outbox;
    private final ObjectMapper json;
    private final int textLimit, pageLimit;
    private final boolean failAfterInsert;
    private final AtomicLong injected = new AtomicLong();
    /** V0.24 block list (Core). Optional so unit tests can build Chats without it. */
    private Blocks blocks;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void blocks(Blocks blocks) {
        this.blocks = blocks;
    }

    private void refuseBlocked(long me, long peer) {
        if (blocks != null && blocks.between(me, peer))
            throw refuse(HttpStatus.FORBIDDEN, "BLOCKED", "你们之间有一方已将对方拉黑，无法发送消息");
    }

    Chats(JdbcTemplate db, PlatformTransactionManager transactions, Directory directory, Outbox outbox, ObjectMapper json,
          @Value("${starhub.im.text-limit}") int textLimit, @Value("${starhub.im.page-limit}") int pageLimit,
          @Value("${starhub.im.fault.fail-after-insert:false}") boolean failAfterInsert) {
        this.db = db;
        this.tx = new TransactionTemplate(transactions);
        this.directory = directory;
        this.outbox = outbox;
        this.json = json;
        this.textLimit = textLimit;
        this.pageLimit = pageLimit;
        this.failAfterInsert = failAfterInsert;
    }

    static LocalDateTime db(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    static Instant instant(ResultSet rs, String column) throws SQLException {
        LocalDateTime value = rs.getObject(column, LocalDateTime.class);
        return value == null ? null : value.toInstant(ZoneOffset.UTC);
    }

    static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MILLIS);
    }

    static String pairKey(long campus, long listing, long a, long b) {
        return campus + ":" + listing + ":" + Math.min(a, b) + ":" + Math.max(a, b);
    }

    static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static ApiErrors.Refusal refuse(HttpStatus status, String reason, String message) {
        return new ApiErrors.Refusal(status, reason, message);
    }

    private static ResponseStatusException hidden() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "会话不存在");
    }

    // ---------------------------------------------------------------- membership

    /** The caller's row of a conversation, joined with the conversation. */
    record Membership(long conversationId, long campusId, long listingId, long buyerId, long sellerId, String role,
                      long readSeq, long lastSeq, String title, long priceCent, String image, long peerId,
                      String peerName, long peerReadSeq) {
        String recipients() {
            return buyerId + "," + sellerId;
        }
    }

    private static final String MEMBERSHIP = """
            SELECT c.id, c.campus_id, c.listing_id, c.buyer_id, c.seller_id, c.last_seq, c.listing_title,
                   c.listing_price_cent, c.listing_image, me.role, me.read_seq, p.user_id AS peer_id,
                   p.display_name AS peer_name, p.read_seq AS peer_read
            FROM conversation_member me
            JOIN conversation c ON c.id = me.conversation_id
            JOIN conversation_member p ON p.conversation_id = c.id AND p.user_id <> me.user_id
            WHERE me.conversation_id = ? AND me.user_id = ?
            """;

    private static Membership membershipRow(ResultSet rs) throws SQLException {
        return new Membership(rs.getLong("id"), rs.getLong("campus_id"), rs.getLong("listing_id"), rs.getLong("buyer_id"),
                rs.getLong("seller_id"), rs.getString("role"), rs.getLong("read_seq"), rs.getLong("last_seq"),
                rs.getString("listing_title"), rs.getLong("listing_price_cent"), rs.getString("listing_image"),
                rs.getLong("peer_id"), rs.getString("peer_name"), rs.getLong("peer_read"));
    }

    /** 404 for strangers, other campuses and unknown ids alike. */
    Membership member(long userId, long conversationId) {
        Directory.User me = directory.user(userId);
        List<Membership> rows = db.query(MEMBERSHIP, (rs, n) -> membershipRow(rs), conversationId, userId);
        if (rows.isEmpty() || rows.get(0).campusId() != me.campusId()) throw hidden();
        return rows.get(0);
    }

    /** Membership check without the campus lookup, for socket frames of an already authenticated user. */
    Membership memberOrNull(long userId, long conversationId) {
        List<Membership> rows = db.query(MEMBERSHIP, (rs, n) -> membershipRow(rs), conversationId, userId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    // ---------------------------------------------------------------- conversations

    ConversationView open(long userId, long listingId) {
        if (listingId <= 0) throw refuse(HttpStatus.BAD_REQUEST, "INVALID_LISTING", "商品编号不正确");
        Directory.User me = directory.user(userId);
        Directory.Listing listing = directory.listingFresh(listingId);
        if (listing == null || listing.campusId() != me.campusId() || listing.sellerId() <= 0)
            throw refuse(HttpStatus.NOT_FOUND, "LISTING_NOT_VISIBLE", "商品不存在或不可见");
        if (listing.sellerId() == userId)
            throw refuse(HttpStatus.BAD_REQUEST, "SELF_CONVERSATION", "不能和自己发起交易会话");
        String key = pairKey(me.campusId(), listingId, userId, listing.sellerId());
        Long existing = conversationByKey(key);
        if (existing != null) return view(userId, existing, false);
        if (!listing.shareable(me.campusId()))
            throw refuse(HttpStatus.NOT_FOUND, "LISTING_NOT_VISIBLE", "商品不存在或不可见");
        refuseBlocked(userId, listing.sellerId());
        try {
            long id = tx.execute(status -> {
                Instant now = now();
                long conversation = insert("""
                        INSERT INTO conversation(pair_key,campus_id,listing_id,buyer_id,seller_id,listing_title,
                            listing_price_cent,listing_image,last_seq,last_message_at,created_at,updated_at)
                        VALUES(?,?,?,?,?,?,?,?,0,NULL,?,?)
                        """, key, me.campusId(), listingId, userId, listing.sellerId(), listing.title(),
                        listing.priceCent(), listing.image(), db(now), db(now));
                db.update("""
                        INSERT INTO conversation_member(conversation_id,user_id,role,display_name,read_seq,created_at,updated_at)
                        VALUES(?,?,?,?,0,?,?),(?,?,?,?,0,?,?)
                        """, conversation, userId, "BUYER", me.name(), db(now), db(now),
                        conversation, listing.sellerId(), "SELLER", listing.sellerName(), db(now), db(now));
                outbox.add("CONVERSATION", conversation, conversation, userId, userId + "," + listing.sellerId(), now);
                return conversation;
            });
            log.info("conversation {} opened for listing {}", id, listingId);
            return view(userId, id, true);
        } catch (DataAccessException raced) {
            // A concurrent request created it first (duplicate key, or a lock conflict reported by the
            // database): return the committed row, waiting briefly for its commit if needed.
            for (int i = 0; i < 40; i++) {
                Long winner = conversationByKey(key);
                if (winner != null) return view(userId, winner, false);
                sleep(25);
            }
            throw raced;
        }
    }

    private Long conversationByKey(String key) {
        List<Long> ids = db.queryForList("SELECT id FROM conversation WHERE pair_key = ?", Long.class, key);
        return ids.isEmpty() ? null : ids.get(0);
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private long insert(String sql, Object... args) {
        var keys = new GeneratedKeyHolder();
        db.update(connection -> {
            PreparedStatement ps = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
            return ps;
        }, keys);
        var row = keys.getKeyList().get(0);
        Object id = row.containsKey("id") ? row.get("id") : row.containsKey("ID") ? row.get("ID") : row.values().iterator().next();
        return ((Number) id).longValue();
    }

    private static final String VIEW = """
            SELECT c.id, c.listing_id, c.listing_title, c.listing_price_cent, c.listing_image, c.last_seq,
                   c.last_message_at, c.created_at, me.role, me.read_seq, p.user_id AS peer_id,
                   p.display_name AS peer_name, p.read_seq AS peer_read,
                   (SELECT COUNT(*) FROM message u WHERE u.conversation_id = c.id AND u.seq > me.read_seq
                        AND u.sender_id <> me.user_id) AS unread,
                   lm.seq AS lm_seq, lm.type AS lm_type, lm.body AS lm_body, lm.sender_id AS lm_sender,
                   lm.created_at AS lm_at
            FROM conversation_member me
            JOIN conversation c ON c.id = me.conversation_id
            JOIN conversation_member p ON p.conversation_id = c.id AND p.user_id <> me.user_id
            LEFT JOIN message lm ON lm.conversation_id = c.id AND lm.seq = c.last_seq
            """;

    private ConversationView viewRow(ResultSet rs, boolean created) throws SQLException {
        LastMessage last = null;
        long lastSeq = rs.getLong("lm_seq");
        if (!rs.wasNull() && lastSeq > 0) {
            String type = rs.getString("lm_type");
            last = new LastMessage(lastSeq, type, preview(type, rs.getString("lm_body")),
                    Long.toString(rs.getLong("lm_sender")), instant(rs, "lm_at"));
        }
        Instant updated = instant(rs, "last_message_at");
        if (updated == null) updated = instant(rs, "created_at");
        return new ConversationView(Long.toString(rs.getLong("id")), rs.getString("role"),
                new ListingView(Long.toString(rs.getLong("listing_id")), rs.getString("listing_title"),
                        rs.getLong("listing_price_cent"), rs.getString("listing_image"), null, true),
                new PeerView(Long.toString(rs.getLong("peer_id")), rs.getString("peer_name")), rs.getLong("last_seq"),
                rs.getLong("read_seq"), rs.getLong("peer_read"), rs.getLong("unread"), last, updated, true, null, created);
    }

    private String preview(String type, String body) {
        if (FILE.equals(type)) return "[文件] " + json.readValue(body, Attachment.class).name();
        if (CARD.equals(type)) {
            Card card = card(body);
            return "[商品] " + (card == null ? "" : card.title());
        }
        return body.length() > 60 ? body.substring(0, body.offsetByCodePoints(0, Math.min(60, body.codePointCount(0, body.length())))) : body;
    }

    /** Conversation list of the caller's campus, most recent activity first. Listing facts are snapshots. */
    List<ConversationView> list(long userId, int limit) {
        if (limit < 1 || limit > 100) throw refuse(HttpStatus.BAD_REQUEST, "INVALID_LIMIT", "limit 应为 1～100");
        Directory.User me = directory.user(userId);
        return db.query(VIEW + " WHERE me.user_id = ? AND c.campus_id = ? ORDER BY COALESCE(c.last_message_at, c.created_at) DESC, c.id DESC LIMIT ?",
                (rs, n) -> viewRow(rs, false), userId, me.campusId(), limit);
    }

    /** One conversation with live listing facts from Core (hidden when nobody may see the listing any more). */
    ConversationView view(long userId, long conversationId, boolean created) {
        Directory.User me = directory.user(userId);
        List<ConversationView> rows = db.query(VIEW + " WHERE me.user_id = ? AND c.id = ? AND c.campus_id = ?",
                (rs, n) -> viewRow(rs, created), userId, conversationId, me.campusId());
        if (rows.isEmpty()) throw hidden();
        ConversationView v = rows.get(0);
        Directory.Listing live;
        try {
            live = directory.listing(Long.parseLong(v.listing().id()));
        } catch (ResponseStatusException coreDown) {
            return new ConversationView(v.id(), v.role(), v.listing(), v.peer(), v.lastSeq(), v.readSeq(), v.peerReadSeq(),
                    v.unread(), v.lastMessage(), v.updatedAt(), true, "商品信息暂时无法刷新", created);
        }
        boolean open = live != null && live.chatOpen(me.campusId());
        ListingView listing = open
                ? new ListingView(v.listing().id(), live.title(), live.priceCent(), live.image(), live.status(), true)
                : new ListingView(v.listing().id(), v.listing().title(), 0, null, "UNAVAILABLE", false);
        String notice = !open ? "商品已下架或不可见，会话仅可查看"
                : "SOLD".equals(live.status()) ? "商品已售出" : "RESERVED".equals(live.status()) ? "商品已被预约" : null;
        return new ConversationView(v.id(), v.role(), listing, v.peer(), v.lastSeq(), v.readSeq(), v.peerReadSeq(),
                v.unread(), v.lastMessage(), v.updatedAt(), open, notice, created);
    }

    Unread unread(long userId) {
        Directory.User me = directory.user(userId);
        var row = db.queryForMap("""
                SELECT COALESCE(SUM((SELECT COUNT(*) FROM message u WHERE u.conversation_id = c.id AND u.seq > me.read_seq
                           AND u.sender_id <> me.user_id)), 0) AS total,
                       COUNT(*) AS conversations
                FROM conversation_member me JOIN conversation c ON c.id = me.conversation_id
                WHERE me.user_id = ? AND c.campus_id = ?
                """, userId, me.campusId());
        return new Unread(((Number) row.get("total")).longValue(), ((Number) row.get("conversations")).intValue());
    }

    /** lastSeq / readSeq of every conversation of the user (socket sync frames). */
    List<SyncItem> syncState(long userId) {
        return db.query("""
                SELECT c.id, c.last_seq, me.read_seq, p.read_seq AS peer_read
                FROM conversation_member me
                JOIN conversation c ON c.id = me.conversation_id
                JOIN conversation_member p ON p.conversation_id = c.id AND p.user_id <> me.user_id
                WHERE me.user_id = ? ORDER BY c.id
                """, (rs, n) -> new SyncItem(Long.toString(rs.getLong("id")), rs.getLong("last_seq"), rs.getLong("read_seq"),
                rs.getLong("peer_read")), userId);
    }

    /** Cheap digest of syncState: changes whenever a message arrives or a read cursor moves. */
    String syncVersion(long userId) {
        var row = db.queryForMap("""
                SELECT COUNT(*) AS n, COALESCE(SUM(c.last_seq), 0) AS seq_sum, COALESCE(SUM(me.read_seq), 0) AS read_sum,
                       COALESCE(SUM(p.read_seq), 0) AS peer_sum
                FROM conversation_member me
                JOIN conversation c ON c.id = me.conversation_id
                JOIN conversation_member p ON p.conversation_id = c.id AND p.user_id <> me.user_id
                WHERE me.user_id = ?
                """, userId);
        // Aliases avoid MySQL reserved words (READS is one; H2 accepts it, MySQL does not).
        return row.get("n") + "." + row.get("seq_sum") + "." + row.get("read_sum") + "." + row.get("peer_sum");
    }

    // ---------------------------------------------------------------- messages

    private Card card(String body) {
        try {
            return json.readValue(body, Card.class);
        } catch (RuntimeException broken) {
            return null;
        }
    }

    private MessageView message(ResultSet rs) throws SQLException {
        String type = rs.getString("type");
        String body = rs.getString("body");
        return new MessageView(Long.toString(rs.getLong("id")), Long.toString(rs.getLong("conversation_id")), rs.getLong("seq"),
                Long.toString(rs.getLong("sender_id")), rs.getString("client_msg_id"), type, TEXT.equals(type) ? body : null,
                CARD.equals(type) ? card(body) : null,
                FILE.equals(type) ? json.readValue(body, Attachment.class) : null, instant(rs, "created_at"));
    }

    static final String MESSAGE_COLUMNS = "id, conversation_id, seq, sender_id, client_msg_id, type, body, created_at";

    MessageView messageById(long id) {
        List<MessageView> rows = db.query("SELECT " + MESSAGE_COLUMNS + " FROM message WHERE id = ?", (rs, n) -> message(rs), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /**
     * Ascending page after afterSeq (offline sync, gap repair), or the page before beforeSeq (history,
     * returned ascending), or the latest page when neither is given.
     */
    Page messages(long userId, long conversationId, Long afterSeq, Long beforeSeq, Integer limit) {
        int size = limit == null ? 50 : limit;
        if (size < 1 || size > pageLimit) throw refuse(HttpStatus.BAD_REQUEST, "INVALID_LIMIT", "limit 应为 1～" + pageLimit);
        if (afterSeq != null && beforeSeq != null) throw refuse(HttpStatus.BAD_REQUEST, "INVALID_CURSOR", "afterSeq 与 beforeSeq 只能二选一");
        if ((afterSeq != null && afterSeq < 0) || (beforeSeq != null && beforeSeq < 1))
            throw refuse(HttpStatus.BAD_REQUEST, "INVALID_CURSOR", "序号不正确");
        Membership m = member(userId, conversationId);
        List<MessageView> items;
        boolean more;
        if (afterSeq != null) {
            items = db.query("SELECT " + MESSAGE_COLUMNS + " FROM message WHERE conversation_id = ? AND seq > ? ORDER BY seq LIMIT ?",
                    (rs, n) -> message(rs), conversationId, afterSeq, size);
            more = items.size() == size && items.get(items.size() - 1).seq() < m.lastSeq();
        } else {
            long before = beforeSeq == null ? Long.MAX_VALUE : beforeSeq;
            items = new ArrayList<>(db.query("SELECT " + MESSAGE_COLUMNS
                            + " FROM message WHERE conversation_id = ? AND seq < ? ORDER BY seq DESC LIMIT ?",
                    (rs, n) -> message(rs), conversationId, before, size));
            Collections.reverse(items);
            more = !items.isEmpty() && items.get(0).seq() > 1;
        }
        long last = Math.max(m.lastSeq(), items.isEmpty() ? 0 : items.get(items.size() - 1).seq());
        return new Page(items, last, m.readSeq(), m.peerReadSeq(), more);
    }

    record Prepared(String type, String body, String hash) {}

    private Prepared prepare(long conversationId, long campus, String type, Object body) {
        if (FILE.equals(type)) {
            if (!(body instanceof java.util.Map<?, ?> map) || !(map.get("uploadId") instanceof String id)
                    || !ChatFiles.validId(id) || map.size() != 1)
                throw refuse(HttpStatus.BAD_REQUEST, "INVALID_BODY", "文件消息只接受上传编号");
            return new Prepared(FILE, id, sha256(conversationId + "\nFILE\n" + id));
        }
        if (TEXT.equals(type)) {
            if (!(body instanceof String raw)) throw refuse(HttpStatus.BAD_REQUEST, "INVALID_BODY", "消息内容格式不正确");
            String text = raw.replace("\r\n", "\n").replace('\r', '\n').strip();
            if (text.isEmpty()) throw refuse(HttpStatus.BAD_REQUEST, "EMPTY_TEXT", "不能发送空白消息");
            if (text.codePointCount(0, text.length()) > textLimit)
                throw refuse(HttpStatus.BAD_REQUEST, "TEXT_TOO_LONG", "消息最多 " + textLimit + " 字");
            for (int i = 0; i < text.length(); i++) {
                char ch = text.charAt(i);
                if ((ch < 0x20 && ch != '\n' && ch != '\t') || ch == 0x7f)
                    throw refuse(HttpStatus.BAD_REQUEST, "INVALID_TEXT", "消息包含不可见控制字符");
            }
            return new Prepared(TEXT, text, sha256(conversationId + "\n" + TEXT + "\n" + text));
        }
        if (CARD.equals(type)) {
            String id = body instanceof String s ? s
                    : body instanceof Number n ? n.toString()
                    : body instanceof java.util.Map<?, ?> map && map.get("listingId") != null ? map.get("listingId").toString() : null;
            if (id == null || !id.matches("[1-9][0-9]{0,18}")) throw refuse(HttpStatus.BAD_REQUEST, "INVALID_BODY", "商品卡片只接受商品编号");
            Directory.Listing listing = directory.listing(Long.parseLong(id));
            if (listing == null || !listing.shareable(campus))
                throw refuse(HttpStatus.CONFLICT, "CARD_UNAVAILABLE", "该商品已下架或不可见，无法发送卡片");
            String snapshot = json.writeValueAsString(new Card(id, listing.title(), listing.priceCent(), listing.image()));
            return new Prepared(CARD, snapshot, sha256(conversationId + "\n" + CARD + "\n" + id));
        }
        throw refuse(HttpStatus.BAD_REQUEST, "INVALID_TYPE", "不支持的消息类型");
    }

    private record Stored(long conversationId, String hash, MessageView view) {}

    private Stored byClientId(long senderId, String clientMsgId) {
        List<Stored> rows = db.query("SELECT " + MESSAGE_COLUMNS + ", request_hash FROM message WHERE sender_id = ? AND client_msg_id = ?",
                (rs, n) -> new Stored(rs.getLong("conversation_id"), rs.getString("request_hash"), message(rs)), senderId, clientMsgId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Sent replay(Stored stored, long conversationId, String hash) {
        if (stored.conversationId() != conversationId || !stored.hash().equals(hash))
            throw refuse(HttpStatus.CONFLICT, "CLIENT_MSG_ID_REUSED", "该消息编号已用于其他内容");
        return new Sent(stored.view(), true);
    }

    Sent send(long userId, long conversationId, String clientMsgId, String type, Object body) {
        if (clientMsgId == null || !CLIENT_ID.matcher(clientMsgId).matches())
            throw refuse(HttpStatus.BAD_REQUEST, "INVALID_CLIENT_MSG_ID", "clientMsgId 应为 8～64 位字母、数字、- 或 _");
        Membership m = member(userId, conversationId);
        Prepared p = prepare(conversationId, m.campusId(), type, body);
        Stored earlier = byClientId(userId, clientMsgId);
        if (earlier != null) return replay(earlier, conversationId, p.hash());
        Directory.Listing listing = directory.listing(m.listingId());
        if (listing == null || !listing.chatOpen(m.campusId()))
            throw refuse(HttpStatus.CONFLICT, "READ_ONLY", "商品已下架或不可见，会话仅可查看");
        refuseBlocked(userId, m.peerId());
        Sent sent;
        try {
            sent = tx.execute(status -> {
                Long last = db.queryForObject("SELECT last_seq FROM conversation WHERE id = ? FOR UPDATE", Long.class, conversationId);
                // Serialised by the row lock: a concurrent retry with the same key that committed first is visible now.
                Stored raced = byClientId(userId, clientMsgId);
                if (raced != null) return replay(raced, conversationId, p.hash());
                Attachment file = FILE.equals(type) ? ChatFiles.bind(db, userId, conversationId, p.body()) : null;
                long seq = last + 1;
                Instant now = now();
                long id = insert("""
                        INSERT INTO message(conversation_id,seq,sender_id,client_msg_id,type,body,request_hash,created_at)
                        VALUES(?,?,?,?,?,?,?,?)
                        """, conversationId, seq, userId, clientMsgId, p.type(),
                        file == null ? p.body() : json.writeValueAsString(file), p.hash(), db(now));
                if (failAfterInsert) {
                    log.warn("Fault injection: failing message {} of conversation {} after insert (#{})", seq, conversationId,
                            injected.incrementAndGet());
                    // A database failure after the insert: the whole transaction must roll back (answer 503).
                    throw new org.springframework.dao.DataAccessResourceFailureException("fault injection: fail-after-insert");
                }
                if (db.update("UPDATE conversation SET last_seq = ?, last_message_at = ?, updated_at = ? WHERE id = ? AND last_seq = ?",
                        seq, db(now), db(now), conversationId, last) != 1)
                    throw new IllegalStateException("conversation sequence moved under lock");
                outbox.add("MESSAGE", conversationId, id, userId, m.recipients(), now);
                return new Sent(new MessageView(Long.toString(id), Long.toString(conversationId), seq, Long.toString(userId),
                        clientMsgId, p.type(), TEXT.equals(p.type()) ? p.body() : null,
                        CARD.equals(p.type()) ? card(p.body()) : null, file, now), false);
            });
        } catch (DataAccessException raced) {
            // Same sender and key committed in another conversation (or between our check and the lock).
            Stored stored = byClientId(userId, clientMsgId);
            if (stored == null) throw raced;
            return replay(stored, conversationId, p.hash());
        }
        if (!sent.replayed()) {
            log.info("message conversation={} seq={} type={}", conversationId, sent.message().seq(), sent.message().type());
        }
        return sent;
    }

    /** Moves the caller's read cursor forward, capped at the conversation end. Never backwards. */
    ReadResult read(long userId, long conversationId, long readSeq) {
        if (readSeq < 0) throw refuse(HttpStatus.BAD_REQUEST, "INVALID_CURSOR", "序号不正确");
        Membership m = member(userId, conversationId);
        tx.execute(status -> {
            Instant now = now();
            long target = Math.min(readSeq, db.queryForObject("SELECT last_seq FROM conversation WHERE id = ?", Long.class, conversationId));
            int rows = db.update("UPDATE conversation_member SET read_seq = ?, updated_at = ? WHERE conversation_id = ? AND user_id = ? AND read_seq < ?",
                    target, db(now), conversationId, userId, target);
            if (rows == 1) outbox.add("READ", conversationId, target, userId, m.recipients(), now);
            return rows;
        });
        long current = db.queryForObject("SELECT read_seq FROM conversation_member WHERE conversation_id = ? AND user_id = ?",
                Long.class, conversationId, userId);
        long unread = db.queryForObject("SELECT COUNT(*) FROM message WHERE conversation_id = ? AND seq > ? AND sender_id <> ?",
                Long.class, conversationId, current, userId);
        return new ReadResult(current, unread);
    }

    static String newEventId() {
        return UUID.randomUUID().toString();
    }
}
