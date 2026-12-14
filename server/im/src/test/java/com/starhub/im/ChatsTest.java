package com.starhub.im;

import com.starhub.im.Views.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Conversation and message rules against H2 loaded from infra/im.sql: unique conversations under
 * concurrency, idempotent sends, gap-free seq, rollback, read cursors, membership, campus and listing
 * rules, and card snapshots. Dispatching is not wired (outbox rows are inspected directly).
 */
class ChatsTest {
    private TestDb t;
    private Chats chats;
    private Outbox outbox;
    private final List<Long> committed = new CopyOnWriteArrayList<>();

    private Chats chats(boolean failAfterInsert) {
        return new Chats(t.db, t.tx, t.directory(), outbox, JsonMapper.builder().build(), 1000, 100, failAfterInsert);
    }

    @BeforeEach
    void setUp() throws Exception {
        t = new TestDb();
        outbox = new Outbox(t.db, 2000, 30000);
        outbox.onCommitted(committed::add);
        chats = chats(false);
    }

    @AfterEach
    void tearDown() throws Exception {
        t.close();
    }

    private static int status(Runnable call) {
        try {
            call.run();
            return 200;
        } catch (ResponseStatusException e) {
            return e.getStatusCode().value();
        }
    }

    private static String reason(Runnable call) {
        try {
            call.run();
            return "OK";
        } catch (ApiErrors.Refusal e) {
            return e.reason;
        }
    }

    private long open(long buyer, long listing) {
        return Long.parseLong(chats.open(buyer, listing).id());
    }

    @Test
    void fiftyConcurrentOpensMakeOneConversation() throws Exception {
        var pool = Executors.newFixedThreadPool(16);
        List<Future<ConversationView>> all = new ArrayList<>();
        var start = new CountDownLatch(1);
        for (int i = 0; i < 50; i++) all.add(pool.submit(() -> {
            start.await();
            return chats.open(1, 101);
        }));
        start.countDown();
        Set<String> ids = new HashSet<>();
        int created = 0;
        for (var f : all) {
            var v = f.get(30, TimeUnit.SECONDS);
            ids.add(v.id());
            if (v.created()) created++;
        }
        pool.shutdown();
        assertEquals(1, ids.size());
        assertEquals(1, created, "exactly one request created it");
        assertEquals(1, t.count("SELECT COUNT(*) FROM conversation"));
        assertEquals(2, t.count("SELECT COUNT(*) FROM conversation_member"));
        assertEquals("1:101:1:3", t.db.queryForObject("SELECT pair_key FROM conversation", String.class));
        var v = chats.open(1, 101);
        assertFalse(v.created());
        assertEquals("BUYER", v.role());
        assertEquals("student3", v.peer().name());
        assertEquals("SELLER", chats.view(3, Long.parseLong(v.id()), false).role());
    }

    @Test
    void openingRules() {
        assertEquals("SELF_CONVERSATION", reason(() -> chats.open(3, 101)));
        assertEquals("LISTING_NOT_VISIBLE", reason(() -> chats.open(1, 201)), "other campus");
        assertEquals("LISTING_NOT_VISIBLE", reason(() -> chats.open(1, 109)), "not on sale");
        assertEquals("LISTING_NOT_VISIBLE", reason(() -> chats.open(1, 999)), "missing");
        assertEquals("LISTING_NOT_VISIBLE", reason(() -> chats.open(2, 101)), "campus 2 student, campus 1 listing");
        long c = open(1, 101);
        t.status(101, "SOLD");
        assertEquals(c, open(1, 101), "an existing conversation is returned whatever the listing state");
        assertEquals("LISTING_NOT_VISIBLE", reason(() -> chats.open(4, 101)), "nobody new may start one");
    }

    @Test
    void hundredConcurrentRetriesStoreOneMessage() throws Exception {
        long c = open(1, 101);
        var pool = Executors.newFixedThreadPool(24);
        var start = new CountDownLatch(1);
        List<Future<Sent>> all = new ArrayList<>();
        for (int i = 0; i < 100; i++) all.add(pool.submit(() -> {
            start.await();
            return chats.send(1, c, "retry-0000000001", "TEXT", "同一条消息");
        }));
        start.countDown();
        Set<Long> seqs = new HashSet<>();
        Set<String> ids = new HashSet<>();
        int originals = 0;
        for (var f : all) {
            Sent s = f.get(30, TimeUnit.SECONDS);
            seqs.add(s.message().seq());
            ids.add(s.message().id());
            if (!s.replayed()) originals++;
        }
        pool.shutdown();
        assertEquals(Set.of(1L), seqs);
        assertEquals(1, ids.size());
        assertEquals(1, originals);
        assertEquals(1, t.count("SELECT COUNT(*) FROM message"));
        assertEquals(1, t.count("SELECT last_seq FROM conversation WHERE id = ?", c));
        assertEquals(1, t.count("SELECT COUNT(*) FROM outbox WHERE type = 'MESSAGE'"));
        // The next new message continues the sequence: replays consumed nothing.
        assertEquals(2, chats.send(1, c, "retry-0000000002", "TEXT", "下一条").message().seq());
    }

    @Test
    void concurrentSendersGetAGapFreeSequence() throws Exception {
        long c = open(1, 101);
        var pool = Executors.newFixedThreadPool(16);
        List<Future<Sent>> all = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            int n = i;
            all.add(pool.submit(() -> chats.send(n % 2 == 0 ? 1 : 3, c, "gap-" + String.format("%08d", n), "TEXT", "消息 " + n)));
        }
        List<Long> seqs = new ArrayList<>();
        for (var f : all) seqs.add(f.get(30, TimeUnit.SECONDS).message().seq());
        pool.shutdown();
        Collections.sort(seqs);
        for (int i = 0; i < 60; i++) assertEquals(i + 1, seqs.get(i));
        assertEquals(60, t.count("SELECT last_seq FROM conversation WHERE id = ?", c));
    }

    @Test
    void sameKeyWithOtherContentOrConversationIsAConflict() {
        long c = open(1, 101);
        long d = open(1, 102);
        chats.send(1, c, "conflict-001", "TEXT", "原文");
        assertEquals("CLIENT_MSG_ID_REUSED", reason(() -> chats.send(1, c, "conflict-001", "TEXT", "改过的内容")));
        assertEquals("CLIENT_MSG_ID_REUSED", reason(() -> chats.send(1, d, "conflict-001", "TEXT", "原文")));
        assertEquals("CLIENT_MSG_ID_REUSED", reason(() -> chats.send(1, c, "conflict-001", "LISTING_CARD", "101")));
        assertTrue(chats.send(1, c, "conflict-001", "TEXT", "  原文 \r\n").replayed(), "same text after normalisation");
        // Another sender may use the same key: uniqueness is per sender.
        assertFalse(chats.send(3, c, "conflict-001", "TEXT", "卖家的消息").replayed());
        assertEquals(2, t.count("SELECT COUNT(*) FROM message"));
    }

    @Test
    void failedTransactionRollsEverythingBack() {
        long c = open(1, 101);
        chats.send(1, c, "before-0001", "TEXT", "第一条");
        Chats broken = chats(true);
        committed.clear();
        assertThrows(org.springframework.dao.DataAccessException.class, () -> broken.send(1, c, "broken-0001", "TEXT", "会回滚"));
        assertEquals(1, t.count("SELECT COUNT(*) FROM message"));
        assertEquals(1, t.count("SELECT last_seq FROM conversation WHERE id = ?", c));
        assertEquals(1, t.count("SELECT COUNT(*) FROM outbox WHERE type = 'MESSAGE'"));
        assertTrue(committed.isEmpty(), "nothing is pushed for a rolled-back message");
        Sent retry = chats.send(1, c, "broken-0001", "TEXT", "会回滚");
        assertFalse(retry.replayed());
        assertEquals(2, retry.message().seq(), "the failed attempt consumed no sequence number");
        assertEquals(1, committed.size(), "the committed retry is handed to the dispatcher once");
    }

    @Test
    void textRules() {
        long c = open(1, 101);
        assertEquals("EMPTY_TEXT", reason(() -> chats.send(1, c, "text-00001", "TEXT", " \n\t ")));
        assertEquals("TEXT_TOO_LONG", reason(() -> chats.send(1, c, "text-00002", "TEXT", "字".repeat(1001))));
        assertEquals("OK", reason(() -> chats.send(1, c, "text-00003", "TEXT", "😀".repeat(1000))), "1000 code points");
        assertEquals("INVALID_TEXT", reason(() -> chats.send(1, c, "text-00004", "TEXT", "a\u0000b")));
        assertEquals("INVALID_CLIENT_MSG_ID", reason(() -> chats.send(1, c, "short", "TEXT", "x")));
        assertEquals("INVALID_TYPE", reason(() -> chats.send(1, c, "text-00005", "IMAGE", "x")));
        assertEquals("INVALID_BODY", reason(() -> chats.send(1, c, "text-00006", "TEXT", Map.of("a", 1))));
        var html = chats.send(1, c, "text-00007", "TEXT", "<img src=x onerror=alert(1)>");
        assertEquals("<img src=x onerror=alert(1)>", html.message().text(), "stored verbatim, rendered as text by the page");
    }

    @Test
    void cardsAreServerSnapshots() {
        long c = open(1, 101);
        Sent card = chats.send(3, c, "card-000001", "LISTING_CARD", Map.of("listingId", "102", "title", "伪造标题", "priceCent", 1));
        assertEquals("102", card.message().card().listingId());
        assertEquals("复古旁轴胶片相机", card.message().card().title());
        assertEquals(46000, card.message().card().priceCent());
        assertNull(card.message().text());
        assertEquals("CARD_UNAVAILABLE", reason(() -> chats.send(3, c, "card-000002", "LISTING_CARD", "109")), "under review");
        assertEquals("CARD_UNAVAILABLE", reason(() -> chats.send(1, c, "card-000003", "LISTING_CARD", "201")), "other campus");
        assertEquals("CARD_UNAVAILABLE", reason(() -> chats.send(1, c, "card-000004", "LISTING_CARD", "999")));
        assertEquals("INVALID_BODY", reason(() -> chats.send(1, c, "card-000005", "LISTING_CARD", "abc")));
        t.status(102, "SOLD");
        var history = chats.messages(1, c, 0L, null, 10);
        assertEquals("复古旁轴胶片相机", history.items().get(0).card().title(), "history keeps the snapshot");
        assertEquals("[商品] 复古旁轴胶片相机", chats.list(1, 10).get(0).lastMessage().preview());
    }

    @Test
    void listingStateDecidesWhetherMembersMayWrite() {
        long c = open(1, 101);
        chats.send(1, c, "state-00001", "TEXT", "在吗");
        t.status(101, "RESERVED");
        assertEquals("OK", reason(() -> chats.send(3, c, "state-00002", "TEXT", "已被你预约")));
        assertEquals("商品已被预约", chats.view(1, c, false).notice());
        t.status(101, "SOLD");
        assertEquals("OK", reason(() -> chats.send(1, c, "state-00003", "TEXT", "收到了")));
        t.status(101, "DRAFT");
        assertEquals("READ_ONLY", reason(() -> chats.send(1, c, "state-00004", "TEXT", "还在吗")));
        var v = chats.view(1, c, false);
        assertFalse(v.canSend());
        assertFalse(v.listing().available());
        assertEquals(0, v.listing().priceCent(), "live price of a hidden listing is not exposed");
        assertEquals(3, chats.messages(1, c, 0L, null, 10).items().size(), "history stays readable");
        // A retry of an already stored message still answers with the stored result.
        assertTrue(chats.send(1, c, "state-00003", "TEXT", "收到了").replayed());
        t.listings.remove(101L);
        assertEquals("READ_ONLY", reason(() -> chats.send(3, c, "state-00005", "TEXT", "x")));
    }

    @Test
    void strangersAndOtherCampusesSeeNothing() {
        long c = open(1, 101);
        chats.send(1, c, "secret-0001", "TEXT", "私聊内容");
        assertEquals(404, status(() -> chats.messages(4, c, 0L, null, 10)));
        assertEquals(404, status(() -> chats.view(4, c, false)));
        assertEquals(404, status(() -> chats.send(4, c, "intrude-001", "TEXT", "插话")));
        assertEquals(404, status(() -> chats.read(4, c, 1)));
        assertEquals(404, status(() -> chats.messages(1, 999, 0L, null, 10)), "unknown id: same 404");
        assertTrue(chats.list(4, 50).isEmpty());
        assertEquals(0, chats.unread(4).total());
        // A member whose campus changed in Core no longer reaches the conversation.
        t.user(1, "student1", 2);
        assertEquals(404, status(() -> chats.messages(1, c, 0L, null, 10)));
        assertTrue(chats.list(1, 50).isEmpty());
    }

    @Test
    void readCursorOnlyMovesForwardAndStopsAtTheEnd() {
        long c = open(1, 101);
        for (int i = 1; i <= 5; i++) chats.send(3, c, "read-0000" + i, "TEXT", "卖家 " + i);
        assertEquals(5, chats.unread(1).total());
        assertEquals(0, chats.unread(3).total(), "own messages never count");
        var r = chats.read(1, c, 3);
        assertEquals(3, r.readSeq());
        assertEquals(2, r.unread());
        assertEquals(3, chats.read(1, c, 1).readSeq(), "never backwards");
        assertEquals(5, chats.read(1, c, 999).readSeq(), "capped at last_seq");
        assertEquals(0, chats.unread(1).total());
        assertEquals("INVALID_CURSOR", reason(() -> chats.read(1, c, -1)));
        assertEquals(2, t.count("SELECT COUNT(*) FROM outbox WHERE type = 'READ'"), "one event per actual move");
        assertEquals(5, chats.view(3, c, false).peerReadSeq());
        chats.send(1, c, "read-buyer-1", "TEXT", "买家");
        assertEquals(5, chats.view(3, c, false).peerReadSeq(), "sending is not reading");
        chats.send(3, c, "read-seller-6", "TEXT", "still reading older messages");
        assertEquals(0, chats.view(1, c, false).peerReadSeq());
        assertEquals(1, chats.unread(3).total());
    }

    @Test
    void pagingForwardAndBackward() {
        long c = open(1, 101);
        for (int i = 1; i <= 25; i++) chats.send(i % 2 == 0 ? 1 : 3, c, "page-" + String.format("%05d", i), "TEXT", "m" + i);
        var first = chats.messages(1, c, 0L, null, 10);
        assertEquals(List.of(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L), first.items().stream().map(MessageView::seq).toList());
        assertTrue(first.hasMore());
        assertEquals(25, first.lastSeq());
        var tail = chats.messages(1, c, 20L, null, 10);
        assertEquals(5, tail.items().size());
        assertFalse(tail.hasMore());
        var latest = chats.messages(1, c, null, null, 10);
        assertEquals(16, latest.items().get(0).seq());
        assertEquals(25, latest.items().get(9).seq());
        var older = chats.messages(1, c, null, 16L, 10);
        assertEquals(6, older.items().get(0).seq());
        assertTrue(older.hasMore());
        assertFalse(chats.messages(1, c, null, 6L, 10).hasMore());
        assertEquals("INVALID_LIMIT", reason(() -> chats.messages(1, c, 0L, null, 101)));
        assertEquals("INVALID_CURSOR", reason(() -> chats.messages(1, c, 0L, 5L, 10)));
    }

    @Test
    void listShowsLastMessageUnreadAndSnapshot() {
        long c = open(1, 101);
        long d = open(4, 101);
        chats.send(4, d, "list-00001", "TEXT", "另一位买家");
        chats.send(1, c, "list-00002", "TEXT", "我想要");
        var seller = chats.list(3, 10);
        assertEquals(2, seller.size());
        assertEquals(c, Long.parseLong(seller.get(0).id()), "latest activity first");
        assertEquals("我想要", seller.get(0).lastMessage().preview());
        assertEquals(1, seller.get(0).unread());
        assertEquals("银色头戴式降噪耳机", seller.get(0).listing().title());
        assertEquals(2, chats.unread(3).total());
        assertEquals(2, chats.unread(3).conversations());
        assertEquals("2.2.0.0", chats.syncVersion(3), "count.lastSeqs.myReads.peerReads");
    }

    @Test
    void coreOutageKeepsAnOpenChatGoing() {
        long c = open(1, 101);
        chats.send(1, c, "core-00001", "TEXT", "在吗");
        chats.list(3, 10);
        t.coreDown = true;
        assertEquals("OK", reason(() -> chats.send(3, c, "core-00002", "TEXT", "在")), "recent Core answers are reused");
        assertEquals(503, status(() -> chats.open(4, 101)), "creation always needs Core");
    }

    @Test
    void outboxRowsAreCommittedWithTheMessage() {
        long c = open(1, 101);
        committed.clear();
        var sent = chats.send(1, c, "outbox-0001", "TEXT", "hi");
        assertEquals(1, committed.size());
        var row = outbox.row(committed.get(0));
        assertEquals("MESSAGE", row.type());
        assertEquals(Long.parseLong(sent.message().id()), row.refId());
        assertEquals(List.of(1L, 3L), row.recipientIds());
        assertTrue(outbox.claim(row.id(), false, Chats.now()));
        assertFalse(outbox.claim(row.id(), true, Chats.now()), "leased: the relay does not take it at the same time");
        outbox.sent(row.id(), Chats.now());
        assertFalse(outbox.claim(row.id(), false, Chats.now()), "sent rows are never claimed again");
        assertTrue(outbox.due(Chats.now().plusSeconds(60), 10).stream().noneMatch(id -> id == row.id()));
        AtomicInteger pending = new AtomicInteger((int) outbox.pending());
        assertEquals(1, pending.get(), "the CONVERSATION event is still pending");
    }
}
