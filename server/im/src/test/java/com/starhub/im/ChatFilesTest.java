package com.starhub.im;

import java.io.ByteArrayInputStream;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.*;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

class ChatFilesTest {
    private TestDb t;
    private Chats chats;
    private ChatFiles files;
    private long conversation;

    private Chats chats(boolean fail) {
        return new Chats(t.db,t.tx,t.directory(),new Outbox(t.db,2000,30000),
                JsonMapper.builder().build(),1000,100,fail);
    }

    @BeforeEach void setup() throws Exception {
        t = new TestDb();
        chats = chats(false);
        files = new ChatFiles(t.db,chats,t.tx);
        conversation = Long.parseLong(chats.open(1,101).id());
    }

    @AfterEach void stop() throws Exception { t.close(); }

    private String begin(String name, String data) {
        return files.begin(1,conversation,name,data.length(),Chats.sha256(data)).uploadId();
    }

    private void put(String id, String input) throws Exception {
        files.put(1,id,0,new ByteArrayInputStream(input.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    @Test void corruptPartsAndUnexpectedTypesCannotBeSent() throws Exception {
        String bad = begin("note.txt","hello");
        assertThrows(ApiErrors.Refusal.class,() -> put(bad,"longer"));
        put(bad,"wrong");
        assertThrows(ApiErrors.Refusal.class,() -> put(bad,"hello"));
        assertThrows(ApiErrors.Refusal.class,() -> files.complete(1,bad));
        String disguised = begin("note.png","hello");
        put(disguised,"hello");
        assertThrows(ApiErrors.Refusal.class,() -> files.complete(1,disguised));
        assertEquals(0,t.count("SELECT COUNT(*) FROM im_file_part WHERE payload IS NOT NULL"));
    }

    @Test void bindingRollsBackAndOnlyUnboundPayloadsExpire() throws Exception {
        String id = begin("note.txt","hello");
        String abandoned = begin("note.txt","bye");
        put(id,"hello");
        put(abandoned,"bye");
        var body = Map.of("uploadId",id);
        assertThrows(ApiErrors.Refusal.class,() -> chats.send(1,conversation,"send-file","FILE",body));
        files.complete(1,id);
        assertThrows(org.springframework.dao.DataAccessException.class,
                () -> chats(true).send(1,conversation,"send-file","FILE",body));
        assertEquals("READY",files.progress(1,id).state());
        long other = Long.parseLong(chats.open(1,102).id());
        assertThrows(ApiErrors.Refusal.class,() -> chats.send(1,other,"send-file","FILE",body));
        chats.send(1,conversation,"send-file","FILE",body);
        t.db.update("UPDATE im_file SET touched_at=?",Chats.db(Instant.now().minusSeconds(86401)));
        files.sweep();
        assertEquals("BOUND",files.progress(1,id).state());
        assertEquals(1,t.count("SELECT COUNT(*) FROM im_file_part WHERE payload IS NOT NULL"));
        assertThrows(ApiErrors.Refusal.class,() -> files.progress(1,abandoned));
        assertEquals("note.txt",chats.messages(3,conversation,0L,null,10).items().get(0).file().name());
    }

    @Test void preventOversizedAndExcessPendingUploads() {
        assertThrows(ApiErrors.Refusal.class,
                () -> files.begin(1,conversation,"big.zip",50L*ChatFiles.PART+1,Chats.sha256("x")));
        for (int i=0; i<8; i++) begin("test.txt","x");
        assertEquals("UPLOAD_LIMIT",assertThrows(ApiErrors.Refusal.class,() -> begin("test.txt","x")).reason);
    }
}
