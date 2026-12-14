-- StarHub V0.13 merchant workbench: shop applications reviewed in RuoYi, one-time staff invites,
-- staff display names. Run after infra/marketing.sql and infra/marketing-v08.sql. Idempotent: new
-- tables are created only when missing and every column change is guarded by information_schema.
-- The marketing account keeps SELECT, INSERT, UPDATE only: nothing here needs DELETE.
USE starhub_marketing;

-- A student's request to open a shop on their own campus. open_user is set while the application is
-- PENDING or APPROVED, so its unique key allows one open application (or one shop) per account even
-- when two different requests race. (user_id, request_id) makes the submit idempotent.
CREATE TABLE IF NOT EXISTS merchant_application(
  id BIGINT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  username VARCHAR(40) NOT NULL,
  campus_id BIGINT NOT NULL,
  shop_name VARCHAR(30) NOT NULL,
  category VARCHAR(16) NOT NULL,
  address VARCHAR(60) NOT NULL,
  intro VARCHAR(300) NOT NULL,
  state VARCHAR(16) NOT NULL,
  review_reason VARCHAR(200) NOT NULL DEFAULT '',
  reviewed_by BIGINT NULL,
  reviewed_at DATETIME(3) NULL,
  shop_id BIGINT NULL,
  request_id VARCHAR(64) NOT NULL,
  open_user BIGINT AS (IF(state IN ('PENDING','APPROVED'), user_id, NULL)) STORED,
  created_at DATETIME(3) NOT NULL,
  updated_at DATETIME(3) NOT NULL,
  CONSTRAINT ck_application_state CHECK (state IN ('PENDING','APPROVED','REJECTED','WITHDRAWN')),
  CONSTRAINT ck_application_category CHECK (category IN ('FOOD','DRINK','PRINT','STATIONERY','SERVICE','OTHER')),
  UNIQUE KEY uk_application_open(open_user),
  UNIQUE KEY uk_application_request(user_id,request_id),
  INDEX idx_application_state(state,created_at)
);

-- One-time staff invite created by a shop manager. Only the SHA-256 of the code is stored; the code
-- is shown once. used_by / used_at are set by a conditional update, so one code adds one person.
CREATE TABLE IF NOT EXISTS shop_invite(
  code_hash CHAR(64) PRIMARY KEY,
  shop_id BIGINT NOT NULL,
  created_by BIGINT NOT NULL,
  expires_at DATETIME(3) NOT NULL,
  used_by BIGINT NULL,
  used_at DATETIME(3) NULL,
  created_at DATETIME(3) NOT NULL,
  CONSTRAINT fk_invite_shop FOREIGN KEY (shop_id) REFERENCES shop(id),
  INDEX idx_invite_shop(shop_id,created_at)
);

-- shop_member.display_name: the account name at the time the person joined (marketing never reads
-- Core's account table).
SET @ddl = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
    AND TABLE_NAME='shop_member' AND COLUMN_NAME='display_name')=0,
  'ALTER TABLE shop_member ADD COLUMN display_name VARCHAR(40) NOT NULL DEFAULT '''' AFTER role', 'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- Ledger and report read redemptions of one shop by time.
SET @ddl = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE()
    AND TABLE_NAME='voucher_redemption' AND INDEX_NAME='idx_redemption_shop_time')=0,
  'ALTER TABLE voucher_redemption ADD INDEX idx_redemption_shop_time(shop_id,redeemed_at,id)', 'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- Demo: student3 manages 湖畔咖啡 (was its only staff member), student2 keeps 松林书屋 as staff.
UPDATE shop_member SET role='MANAGER',display_name='student3',updated_at=UTC_TIMESTAMP(3)
WHERE shop_id=1 AND user_id=3 AND role='STAFF' AND display_name='';
UPDATE shop_member SET display_name='student2',updated_at=UTC_TIMESTAMP(3)
WHERE shop_id=2 AND user_id=2 AND display_name='';
-- Demo: student1 has applied to open a print shop; review it in RuoYi (商家入驻审核).
INSERT IGNORE INTO merchant_application(id,user_id,username,campus_id,shop_name,category,address,intro,state,request_id,created_at,updated_at)
VALUES (9130001,1,'student1',1,'南门快印','PRINT','南门商业街 6 号','打印复印、论文装订，学生证九折。营业时间 8:00-22:00。','PENDING','demo-v13-1',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3));
