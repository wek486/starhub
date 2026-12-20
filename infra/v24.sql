-- V0.24 unified account center: account state, profile, privacy, verified email, login history,
-- block list, self-service deletion and the admin audit trail. Repeatable: every statement is guarded.
-- Run after v23.sql. All login methods (password, WeChat, QR) resolve to the same app_user.id.
USE starhub_demo;

-- student_account: state machine ACTIVE -> DISABLED (admin, reversible) / DELETED (final, anonymized).
-- password_set=FALSE marks accounts created by WeChat with a random hash nobody knows.
-- delete_after is set while a self-service deletion waits out its cooling-off period.
SET @ddl = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
    AND TABLE_NAME='student_account' AND COLUMN_NAME='state')=0,
  'ALTER TABLE student_account
     ADD COLUMN state VARCHAR(10) NOT NULL DEFAULT ''ACTIVE'',
     ADD COLUMN password_set BOOLEAN NOT NULL DEFAULT TRUE,
     ADD COLUMN password_changed_at DATETIME(3) NULL,
     ADD COLUMN disabled_reason VARCHAR(100) NOT NULL DEFAULT '''',
     ADD COLUMN delete_after DATETIME(3) NULL,
     ADD CONSTRAINT ck_account_state CHECK (state IN (''ACTIVE'',''DISABLED'',''DELETED'')),
     ADD INDEX idx_account_deletion(delete_after)',
  'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- Accounts created by WeChat before V0.24 never had a usable password.
UPDATE student_account a JOIN wechat_identity w ON w.user_id=a.user_id
SET a.password_set=FALSE
WHERE a.username LIKE 'wx\_%' AND a.password_changed_at IS NULL AND a.password_set=TRUE;

CREATE TABLE IF NOT EXISTS user_profile(
 user_id BIGINT PRIMARY KEY,
 nickname VARCHAR(20) NOT NULL DEFAULT '',
 bio VARCHAR(120) NOT NULL DEFAULT '',
 gender VARCHAR(8) NOT NULL DEFAULT 'UNKNOWN',
 avatar_id CHAR(32) NULL,
 profile_visibility VARCHAR(8) NOT NULL DEFAULT 'CAMPUS',  -- PUBLIC / CAMPUS / PRIVATE
 show_listings BOOLEAN NOT NULL DEFAULT TRUE,
 show_gender BOOLEAN NOT NULL DEFAULT FALSE,
 login_alert_email BOOLEAN NOT NULL DEFAULT TRUE,
 updated_at DATETIME(3) NOT NULL,
 CONSTRAINT ck_profile_gender CHECK (gender IN ('UNKNOWN','MALE','FEMALE','OTHER')),
 CONSTRAINT ck_profile_visibility CHECK (profile_visibility IN ('PUBLIC','CAMPUS','PRIVATE')),
 INDEX idx_profile_avatar(avatar_id),
 FOREIGN KEY(user_id) REFERENCES app_user(id)
);

-- Only verified addresses are stored. Pending codes live in Redis with a TTL.
CREATE TABLE IF NOT EXISTS user_email(
 user_id BIGINT PRIMARY KEY,
 email VARCHAR(254) NOT NULL,
 verified_at DATETIME(3) NOT NULL,
 UNIQUE KEY uk_user_email(email),
 FOREIGN KEY(user_id) REFERENCES app_user(id)
);

-- One row per sign-in attempt on an existing account. network is a masked prefix (a.b.*.*), never a full IP.
CREATE TABLE IF NOT EXISTS login_history(
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 user_id BIGINT NOT NULL,
 method VARCHAR(10) NOT NULL,          -- PASSWORD / WECHAT / QR
 device VARCHAR(40) NOT NULL,
 network VARCHAR(48) NOT NULL,
 success BOOLEAN NOT NULL,
 reason VARCHAR(20) NOT NULL DEFAULT '', -- BAD_PASSWORD / DISABLED on failures
 risk VARCHAR(16) NOT NULL DEFAULT '',   -- NEW_DEVICE / UNUSUAL on successes
 created_at DATETIME(3) NOT NULL,
 CONSTRAINT ck_login_method CHECK (method IN ('PASSWORD','WECHAT','QR')),
 INDEX idx_login_user(user_id,id),
 INDEX idx_login_recent(user_id,success,created_at),
 FOREIGN KEY(user_id) REFERENCES app_user(id)
);

CREATE TABLE IF NOT EXISTS user_block(
 user_id BIGINT NOT NULL,
 blocked_id BIGINT NOT NULL,
 created_at DATETIME(3) NOT NULL,
 PRIMARY KEY(user_id,blocked_id),
 INDEX idx_block_reverse(blocked_id,user_id),
 CONSTRAINT ck_block_self CHECK (user_id<>blocked_id),
 FOREIGN KEY(user_id) REFERENCES app_user(id),
 FOREIGN KEY(blocked_id) REFERENCES app_user(id)
);

-- Platform actions on accounts (RuoYi operator ids). Append-only.
CREATE TABLE IF NOT EXISTS account_audit(
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 user_id BIGINT NOT NULL,
 operator_id BIGINT NOT NULL,
 action VARCHAR(20) NOT NULL,
 reason VARCHAR(200) NOT NULL,
 created_at DATETIME(3) NOT NULL,
 INDEX idx_audit_user(user_id,id),
 FOREIGN KEY(user_id) REFERENCES app_user(id)
);

GRANT INSERT, UPDATE ON starhub_demo.student_account TO 'starhub'@'127.0.0.1';
GRANT DELETE ON starhub_demo.wechat_identity TO 'starhub'@'127.0.0.1';
GRANT INSERT, UPDATE, DELETE ON starhub_demo.user_profile TO 'starhub'@'127.0.0.1';
GRANT INSERT, UPDATE, DELETE ON starhub_demo.user_email TO 'starhub'@'127.0.0.1';
GRANT INSERT, DELETE ON starhub_demo.login_history TO 'starhub'@'127.0.0.1';
GRANT INSERT, DELETE ON starhub_demo.user_block TO 'starhub'@'127.0.0.1';
GRANT INSERT ON starhub_demo.account_audit TO 'starhub'@'127.0.0.1';
