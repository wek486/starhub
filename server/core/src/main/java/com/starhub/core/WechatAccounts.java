package com.starhub.core;

import java.security.SecureRandom;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

@Service
class WechatAccounts {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final BCryptPasswordEncoder passwords;
    private final SecureRandom random=new SecureRandom();

    WechatAccounts(JdbcTemplate db,PlatformTransactionManager manager,BCryptPasswordEncoder passwords) {
        this.db=db;
        this.tx=new TransactionTemplate(manager);
        this.passwords=passwords;
    }

    private Long find(String identity) {
        return db.queryForList("SELECT user_id FROM wechat_identity WHERE identity_hash=?",Long.class,identity)
            .stream().findFirst().orElse(null);
    }

    Long owner(String identity) { return find(identity); }

    java.time.Instant boundAt(long id) {
        return db.queryForList("SELECT bound_at FROM wechat_identity WHERE user_id=?",java.time.LocalDateTime.class,id)
            .stream().findFirst().map(t->t.toInstant(java.time.ZoneOffset.UTC)).orElse(null);
    }

    int unbind(long id) { return db.update("DELETE FROM wechat_identity WHERE user_id=?",id); }

    boolean bound(long id) {
        return !db.queryForList("SELECT user_id FROM wechat_identity WHERE user_id=?",Long.class,id).isEmpty();
    }

    private void insert(long user,String identity) {
        db.update("INSERT INTO wechat_identity(identity_hash,user_id,bound_at) VALUES(?,?,UTC_TIMESTAMP(3))",identity,user);
    }

    Long resolve(String identity,Long registrationCampus) {
        Long known=find(identity);
        if (known!=null || registrationCampus==null) return known;
        if (db.queryForList("SELECT id FROM campus WHERE id=?",Long.class,registrationCampus).isEmpty())
            throw new ResponseStatusException(BAD_REQUEST,"请选择有效校区");
        // No shared initial password. The user signs in via WeChat or a confirmed desktop QR.
        String hash=passwords.encode(UUID.randomUUID().toString());
        long user=random.nextLong(100000000000L,1000000000000L);
        try {
            return tx.execute(status->{
                db.update("INSERT INTO app_user(id,campus_id) VALUES(?,?)",user,registrationCampus);
                db.update("INSERT INTO student_account(user_id,username,password_hash,password_set) VALUES(?,?,?,FALSE)",
                    user,"wx_"+Long.toString(user,36),hash);
                insert(user,identity);
                return user;
            });
        } catch (DuplicateKeyException race) {
            // The unique constraint serializes competing registrations. The losing transaction rolls back.
            Long winner=find(identity);
            if (winner!=null) return winner;
            throw new ResponseStatusException(CONFLICT,"账号创建冲突，请重试");
        }
    }

    /**
     * Binds identity to user. replace=true swaps out the WeChat currently bound to this account (rebind);
     * a WeChat bound to another account is never taken over.
     */
    void bind(long user,String identity,boolean replace) {
        tx.executeWithoutResult(status->{
            Long owner=find(identity);
            if (owner!=null && owner!=user) throw new ResponseStatusException(CONFLICT,"该微信已绑定其他星集账号，不能覆盖绑定");
            if (owner!=null) return;
            if (bound(user)) {
                if (!replace) throw new ResponseStatusException(CONFLICT,"此账号已绑定其他微信，可选择换绑到当前微信");
                db.update("DELETE FROM wechat_identity WHERE user_id=?",user);
            }
            try {
                insert(user,identity);
            } catch (DuplicateKeyException conflict) {
                throw new ResponseStatusException(CONFLICT,"微信或星集账号已绑定其他账号，不能覆盖绑定");
            }
        });
    }

    void bind(long user,String identity) { bind(user,identity,false); }
}
