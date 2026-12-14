-- V0.14 notification center (one inbox for orders, errands, community and account security).
-- Repeatable: IF NOT EXISTS. Every Core feature writes its notice in the same transaction as the change.
USE starhub_demo;

CREATE TABLE IF NOT EXISTS user_notice(
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 user_id BIGINT NOT NULL,
 kind VARCHAR(12) NOT NULL,              -- ORDER / ERRAND / COMMUNITY / SECURITY
 title VARCHAR(60) NOT NULL,
 body VARCHAR(200) NOT NULL,
 link VARCHAR(80) NOT NULL DEFAULT '',   -- order:buyer|seller:<id> / errand:<id> / post:<id> / devices
 dedupe VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 read_at DATETIME(3) NULL,
 created_at DATETIME(3) NOT NULL,
 UNIQUE KEY uk_notice_dedupe(user_id,dedupe),
 INDEX idx_notice_page(user_id,kind,id),
 INDEX idx_notice_unread(user_id,read_at,kind),
 CONSTRAINT ck_notice_kind CHECK (kind IN ('ORDER','ERRAND','COMMUNITY','SECURITY')),
 FOREIGN KEY(user_id) REFERENCES app_user(id)
);

GRANT INSERT, UPDATE ON starhub_demo.user_notice TO 'starhub'@'127.0.0.1';
