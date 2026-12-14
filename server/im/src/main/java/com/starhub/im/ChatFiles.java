package com.starhub.im;

import com.starhub.im.Views.Attachment;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static com.starhub.im.Chats.db;
import static com.starhub.im.Chats.now;
import static org.springframework.http.HttpStatus.*;

/**
 * Development storage adapter: immutable 1 MiB chunks in the private IM database. No HTTP
 * request accepts a path; the display name is metadata only. A row lock serializes mutation
 * per upload, not per conversation. Network IO never holds a database lock.
 */
@Service
class ChatFiles {
    static final int PART = 1024 * 1024;
    private static final long MAX = 50L * PART;
    private static final Pattern UUID_PATTERN = Pattern.compile("[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}");
    private static final Pattern NAME = Pattern.compile("(?i)[^\\p{Cntrl}\\p{Cf}<>:\"/\\\\|?*]{1,140}\\.(pdf|txt|png|jpe?g|zip)");
    private static final String OPEN = "state IN ('UPLOADING','READY')";
    private final JdbcTemplate sql;
    private final Chats chats;
    private final TransactionTemplate tx;

    ChatFiles(JdbcTemplate sql, Chats chats, PlatformTransactionManager manager) {
        this.sql = sql;
        this.chats = chats;
        this.tx = new TransactionTemplate(manager);
    }

    record Progress(String uploadId, int partSize, List<Integer> parts, String state) {}
    private record Upload(long owner, long conversation, Attachment file, String state) {}

    private static ApiErrors.Refusal refuse(HttpStatus code, String reason, String message) {
        return new ApiErrors.Refusal(code, reason, message);
    }

    static boolean validId(String id) {
        return id != null && UUID_PATTERN.matcher(id).matches();
    }

    private static ApiErrors.Refusal missing() {
        return refuse(NOT_FOUND, "FILE_NOT_FOUND", "文件不存在或已过期");
    }

    private static Upload find(JdbcTemplate db, String id, boolean lock) {
        if (!validId(id)) throw missing();
        return db.query("""
                SELECT owner_id,conversation_id,file_name,byte_size,sha256,state FROM im_file
                WHERE upload_id=? AND state<>'EXPIRED'
                """ + (lock ? " FOR UPDATE" : ""), (rs,n) ->
                new Upload(rs.getLong(1), rs.getLong(2), new Attachment(id,rs.getString(3),rs.getLong(4),rs.getString(5)),
                        rs.getString(6)), id).stream().findFirst().orElseThrow(ChatFiles::missing);
    }

    private Upload own(long user, String id) {
        Upload upload = find(sql,id,false);
        if (upload.owner() != user) throw missing();
        chats.member(user,upload.conversation());
        return upload;
    }

    Progress begin(long user, long conversation, String name, long size, String sha256) {
        if (size < 1 || size > MAX || name == null || !NAME.matcher(name).matches() || name.startsWith(".")
                || !name.equals(name.strip()) || sha256 == null || !sha256.matches("[a-f0-9]{64}"))
            throw refuse(BAD_REQUEST, "INVALID_FILE", "文件应为 1 字节至 50 MiB 的 PDF、TXT、PNG、JPEG 或 ZIP，并提供 SHA-256");
        if (!chats.view(user,conversation,false).canSend())
            throw refuse(CONFLICT,"READ_ONLY","当前会话只读");
        return tx.execute(status -> {
            sql.update("INSERT INTO im_file_owner(owner_id) VALUES(?) ON DUPLICATE KEY UPDATE owner_id=owner_id",user);
            if (sql.queryForObject("SELECT COUNT(*) FROM im_file WHERE owner_id=? AND " + OPEN, Integer.class, user) >= 8)
                throw refuse(TOO_MANY_REQUESTS,"UPLOAD_LIMIT","最多同时保留 8 个待发送文件");
            String id = UUID.randomUUID().toString();
            sql.update("""
                    INSERT INTO im_file(upload_id,owner_id,conversation_id,file_name,byte_size,sha256,state,touched_at)
                    VALUES(?,?,?,?,?,?,'UPLOADING',?)
                    """,id,user,conversation,name,size,sha256,db(now()));
            return new Progress(id,PART,List.of(),"UPLOADING");
        });
    }

    private Progress describe(Upload u) {
        String id = u.file().id();
        List<Integer> parts = sql.queryForList("SELECT part_index FROM im_file_part WHERE upload_id=? AND payload IS NOT NULL ORDER BY part_index",
                Integer.class,id);
        return new Progress(id,PART,parts,u.state());
    }

    Progress progress(long user, String id) {
        return describe(own(user,id));
    }

    private byte[] read(String id, int index) {
        return sql.queryForObject("SELECT payload FROM im_file_part WHERE upload_id=? AND part_index=?",byte[].class,id,index);
    }

    Progress put(long user, String id, int index, InputStream input) throws IOException {
        Upload upload = own(user,id);
        long remaining = upload.file().size() - (long) index * PART;
        if (index < 0 || remaining <= 0) throw refuse(BAD_REQUEST,"INVALID_PART","分片编号无效");
        int length = (int) Math.min(remaining,PART);
        byte[] chunk = input.readNBytes(length + 1);
        if (chunk.length != length) throw refuse(BAD_REQUEST,"INVALID_PART_SIZE","分片长度不正确");
        return tx.execute(status -> {
            Upload current = find(sql,id,true);
            Progress p = describe(current);
            if (p.parts().contains(index)) {
                if (!Arrays.equals(read(id,index),chunk))
                    throw refuse(CONFLICT,"PART_CONFLICT","分片已上传且内容不同");
                return p;
            }
            if (!current.state().equals("UPLOADING")) throw missing();
            sql.update("INSERT INTO im_file_part(upload_id,part_index,payload) VALUES(?,?,?)",id,index,chunk);
            sql.update("UPDATE im_file SET touched_at=? WHERE upload_id=?",db(now()),id);
            return describe(current);
        });
    }

    private static MessageDigest sha() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static boolean signature(String name, byte[] bytes) {
        String ext = name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        String prefix = HexFormat.of().formatHex(bytes,0,Math.min(8,bytes.length));
        return switch (ext) {
            case "png" -> prefix.startsWith("89504e470d0a1a0a");
            case "jpg", "jpeg" -> prefix.startsWith("ffd8ff");
            case "pdf" -> prefix.startsWith("255044462d");
            case "zip" -> prefix.startsWith("504b0304") || prefix.startsWith("504b0506");
            case "txt" -> true; // UTF-8 checked over all parts below.
            default -> false;
        };
    }

    // A UTF-8 code point may span two chunks. Decode with a small reusable char buffer.
    private static byte[] validateText(byte[] carry, byte[] part, boolean last) throws CharacterCodingException {
        var in = ByteBuffer.allocate(carry.length + part.length).put(carry).put(part).flip();
        var out = java.nio.CharBuffer.allocate(4096);
        var decoder = StandardCharsets.UTF_8.newDecoder();
        while (true) {
            var result = decoder.decode(in,out,last);
            if (result.isError()) result.throwException();
            if (out.flip().toString().indexOf('\0') >= 0) throw new CharacterCodingException();
            out.clear();
            if (result.isUnderflow()) break;
        }
        byte[] tail = new byte[in.remaining()];
        in.get(tail);
        return tail;
    }

    Progress complete(long user, String id) {
        own(user,id);
        Progress result = tx.execute(status -> {
            Upload u = find(sql,id,true);
            Progress p = describe(u);
            if (!p.state().equals("UPLOADING")) return p;
            Attachment file = u.file();
            if (p.parts().size() != (file.size() + PART - 1) / PART)
                throw refuse(CONFLICT,"PARTS_MISSING","尚有分片未上传");
            MessageDigest digest = sha();
            byte[] carry = {};
            boolean text = file.name().toLowerCase(Locale.ROOT).endsWith(".txt");
            boolean valid = true;
            for (int i : p.parts()) {
                byte[] chunk = read(id,i);
                if (i == 0 && !signature(file.name(),chunk)) { valid = false; break; }
                if (text) {
                    try {
                        carry = validateText(carry,chunk,i == p.parts().size() - 1);
                    } catch (CharacterCodingException invalid) {
                        valid = false;
                        break;
                    }
                }
                digest.update(chunk);
            }
            if (!valid || !HexFormat.of().formatHex(digest.digest()).equals(file.sha256())) {
                expire(id);
                return null; // Commit disposal of unusable parts before reporting failure.
            }
            sql.update("UPDATE im_file SET state='READY', touched_at=? WHERE upload_id=?",db(now()),id);
            return new Progress(id,PART,p.parts(),"READY");
        });
        if (result == null) throw refuse(BAD_REQUEST,"INVALID_CONTENT","文件类型或 SHA-256 校验失败，请重新上传");
        return result;
    }

    /** Must run inside the message transaction after its idempotency checks. */
    static Attachment bind(JdbcTemplate db, long user, long conversation, String id) {
        Upload u = find(db,id,true);
        if (u.owner() != user || u.conversation() != conversation) throw missing();
        if (!"READY".equals(u.state())) throw refuse(CONFLICT,"FILE_NOT_READY","文件未完成或已发送");
        db.update("UPDATE im_file SET state='BOUND', touched_at=? WHERE upload_id=?",db(now()),id);
        return u.file();
    }

    Attachment download(long user, String id) {
        Upload u = find(sql,id,false);
        if (!"BOUND".equals(u.state())) throw missing();
        chats.member(user,u.conversation());
        return u.file();
    }

    void write(Attachment file, long start, long end, OutputStream out) throws IOException {
        for (long pos = start; pos <= end;) {
            byte[] bytes = read(file.id(), (int) (pos / PART));
            int offset = (int) (pos % PART);
            int count = (int) Math.min(bytes.length - offset, end - pos + 1);
            out.write(bytes,offset,count);
            pos += count;
        }
    }

    private void expire(String id) {
        sql.update("UPDATE im_file SET state='EXPIRED', file_name='',sha256='' WHERE upload_id=?",id);
        sql.update("UPDATE im_file_part SET payload=NULL WHERE upload_id=?",id);
    }

    @Scheduled(fixedDelay = 900000, initialDelay = 60000)
    void sweep() {
        var cutoff = db(now().minus(24,ChronoUnit.HOURS));
        for (String id : sql.queryForList("SELECT upload_id FROM im_file WHERE " + OPEN
                + " AND touched_at < ? LIMIT 100",String.class,cutoff)) {
            tx.executeWithoutResult(status -> {
                if (!sql.queryForList("SELECT upload_id FROM im_file WHERE upload_id=? AND " + OPEN
                        + " AND touched_at < ? FOR UPDATE",String.class,id,cutoff).isEmpty()) expire(id);
            });
        }
    }
}
