-- StarHub marketing store (V0.8 fresh initialisation). Own logical database on the shared MySQL
-- instance; the marketing service never reads or writes starhub_demo or starhub_admin. Safe to run
-- repeatedly: tables are created only when missing and demo rows use INSERT IGNORE. All DATETIME
-- columns hold UTC. An existing V0.7 database keeps its tables here; infra/marketing-v08.sql then
-- adds the V0.8 columns and constraints in place (run after this file, also idempotent).
CREATE DATABASE IF NOT EXISTS starhub_marketing CHARACTER SET utf8mb4;
USE starhub_marketing;

CREATE TABLE IF NOT EXISTS shop(
  id BIGINT PRIMARY KEY,
  campus_id BIGINT NOT NULL,
  name VARCHAR(80) NOT NULL,
  timezone VARCHAR(40) NOT NULL DEFAULT 'Asia/Shanghai',
  state VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
  created_at DATETIME(3) NOT NULL,
  updated_at DATETIME(3) NOT NULL,
  INDEX idx_shop_campus(campus_id,state,id)
);

CREATE TABLE IF NOT EXISTS campaign(
  id BIGINT PRIMARY KEY,
  shop_id BIGINT NOT NULL,
  campus_id BIGINT NOT NULL,
  title VARCHAR(60) NOT NULL,
  description VARCHAR(300) NOT NULL DEFAULT '',
  start_at DATETIME(3) NOT NULL,
  end_at DATETIME(3) NOT NULL,
  voucher_expires_at DATETIME(3) NOT NULL,
  total INT NOT NULL,
  remaining INT NOT NULL,
  state VARCHAR(16) NOT NULL,
  paused_reason VARCHAR(40) NULL,
  version INT NOT NULL DEFAULT 1,
  -- V0.8 recovery fencing: incremented by every safe rebuild. Events accepted under an older epoch
  -- are never issued automatically (see ClaimWorker).
  epoch INT NOT NULL DEFAULT 1,
  warmed_at DATETIME(3) NULL,
  created_by BIGINT NOT NULL,
  updated_by BIGINT NOT NULL,
  created_at DATETIME(3) NOT NULL,
  updated_at DATETIME(3) NOT NULL,
  CONSTRAINT ck_campaign_stock CHECK (total > 0 AND remaining >= 0 AND remaining <= total),
  CONSTRAINT ck_campaign_window CHECK (end_at > start_at AND voucher_expires_at >= end_at),
  CONSTRAINT ck_campaign_state CHECK (state IN ('DRAFT','READY','LIVE','ENDED')),
  CONSTRAINT fk_campaign_shop FOREIGN KEY (shop_id) REFERENCES shop(id),
  INDEX idx_campaign_campus(campus_id,state,start_at)
);

-- One row per accepted request, created by the consumer. Terminal states never change again.
CREATE TABLE IF NOT EXISTS claim_request(
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  request_id VARCHAR(64) NOT NULL,
  campaign_id BIGINT NOT NULL,
  user_id BIGINT NOT NULL,
  campus_id BIGINT NOT NULL,
  state VARCHAR(16) NOT NULL,
  reason VARCHAR(40) NULL,
  accepted_at DATETIME(3) NOT NULL,
  trace_id VARCHAR(64) NOT NULL,
  voucher_id BIGINT NULL,
  epoch INT NULL,
  created_at DATETIME(3) NOT NULL,
  updated_at DATETIME(3) NOT NULL,
  CONSTRAINT ck_claim_state CHECK (state IN ('PROCESSING','SUCCEEDED','FAILED','RECONCILING')),
  UNIQUE KEY uk_claim_request(request_id),
  INDEX idx_claim_user(user_id,campaign_id),
  INDEX idx_claim_state(campaign_id,state)
);

CREATE TABLE IF NOT EXISTS voucher(
  id BIGINT PRIMARY KEY,
  campaign_id BIGINT NOT NULL,
  user_id BIGINT NOT NULL,
  request_id VARCHAR(64) NOT NULL,
  code CHAR(12) NOT NULL,
  state VARCHAR(16) NOT NULL DEFAULT 'ISSUED',
  expires_at DATETIME(3) NOT NULL,
  redeemed_at DATETIME(3) NULL,
  created_at DATETIME(3) NOT NULL,
  UNIQUE KEY uk_voucher_request(request_id),
  UNIQUE KEY uk_voucher_holder(campaign_id,user_id),
  UNIQUE KEY uk_voucher_code(code),
  INDEX idx_voucher_user(user_id,id),
  INDEX idx_voucher_campaign_state(campaign_id,state)
);

-- Audit and result events: admin commands (request_id NULL) and one event per request and type.
CREATE TABLE IF NOT EXISTS campaign_event(
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  campaign_id BIGINT NOT NULL,
  request_id VARCHAR(64) NULL,
  type VARCHAR(40) NOT NULL,
  operator_id BIGINT NULL,
  detail VARCHAR(500) NOT NULL DEFAULT '',
  trace_id VARCHAR(64) NOT NULL,
  created_at DATETIME(3) NOT NULL,
  UNIQUE KEY uk_event_request(request_id,type),
  INDEX idx_event_campaign(campaign_id,id)
);

-- A failed request whose Redis reservation may need to be returned. PENDING is returned once by the
-- compensator after re-checking; VERIFY is never returned automatically.
CREATE TABLE IF NOT EXISTS claim_compensation(
  request_id VARCHAR(64) PRIMARY KEY,
  campaign_id BIGINT NOT NULL,
  user_id BIGINT NOT NULL,
  state VARCHAR(16) NOT NULL,
  reason VARCHAR(40) NOT NULL,
  attempts INT NOT NULL DEFAULT 0,
  note VARCHAR(200) NULL,
  created_at DATETIME(3) NOT NULL,
  updated_at DATETIME(3) NOT NULL,
  -- PENDING: automatic, safe to retry. VERIFY: needs a human. HELD: deferred by an administrator.
  -- DONE: place returned exactly once. RESOLVED: closed by an administrator without returning.
  CONSTRAINT ck_compensation_state_v8 CHECK (state IN ('PENDING','DONE','VERIFY','HELD','RESOLVED')),
  INDEX idx_compensation_state(state,updated_at),
  INDEX idx_compensation_campaign(campaign_id,state)
);

-- V0.8 merchant staff. Staff sign in with their normal StarHub account; the membership row is the
-- only thing that grants redemption rights, and only for that shop.
CREATE TABLE IF NOT EXISTS shop_member(
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  shop_id BIGINT NOT NULL,
  user_id BIGINT NOT NULL,
  role VARCHAR(16) NOT NULL DEFAULT 'STAFF',
  state VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
  created_at DATETIME(3) NOT NULL,
  updated_at DATETIME(3) NOT NULL,
  CONSTRAINT ck_member_role CHECK (role IN ('STAFF','MANAGER')),
  CONSTRAINT ck_member_state CHECK (state IN ('ACTIVE','DISABLED')),
  CONSTRAINT fk_member_shop FOREIGN KEY (shop_id) REFERENCES shop(id),
  UNIQUE KEY uk_member(shop_id,user_id),
  INDEX idx_member_user(user_id,state)
);

-- One row per redeemed voucher: the unique key on voucher_id is the last line of defence against a
-- second redemption. Written in the same transaction as voucher ISSUED -> REDEEMED.
CREATE TABLE IF NOT EXISTS voucher_redemption(
  id BIGINT PRIMARY KEY,
  voucher_id BIGINT NOT NULL,
  campaign_id BIGINT NOT NULL,
  shop_id BIGINT NOT NULL,
  staff_user_id BIGINT NOT NULL,
  key_hash CHAR(64) NOT NULL,
  trace_id VARCHAR(64) NOT NULL,
  redeemed_at DATETIME(3) NOT NULL,
  created_at DATETIME(3) NOT NULL,
  UNIQUE KEY uk_redemption_voucher(voucher_id),
  INDEX idx_redemption_shop(shop_id,id),
  INDEX idx_redemption_campaign(campaign_id)
);

-- Idempotency of redeem commands, scope (staff user, Idempotency-Key). Stores only hashes: the same
-- key with a different shop or code is refused, the same key with the same content replays.
CREATE TABLE IF NOT EXISTS redeem_key(
  staff_user_id BIGINT NOT NULL,
  key_hash CHAR(64) NOT NULL,
  request_hash CHAR(64) NOT NULL,
  shop_id BIGINT NOT NULL,
  redemption_id BIGINT NULL,
  outcome VARCHAR(24) NOT NULL,
  created_at DATETIME(3) NOT NULL,
  updated_at DATETIME(3) NOT NULL,
  PRIMARY KEY (staff_user_id,key_hash)
);

-- Stored reconciliation snapshots (scheduled and manual). Read-only analysis, never a repair.
CREATE TABLE IF NOT EXISTS reconcile_run(
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  campaign_id BIGINT NOT NULL,
  trigger_type VARCHAR(16) NOT NULL,
  operator_id BIGINT NULL,
  sampled_at DATETIME(3) NOT NULL,
  ok BOOLEAN NOT NULL,
  problems VARCHAR(500) NOT NULL DEFAULT '',
  report TEXT NOT NULL,
  created_at DATETIME(3) NOT NULL,
  INDEX idx_reconcile_campaign(campaign_id,id)
);

-- Administrator actions on anomalies and recovery: who, why, before and after, related ids.
CREATE TABLE IF NOT EXISTS ops_action(
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  campaign_id BIGINT NULL,
  request_id VARCHAR(64) NULL,
  action VARCHAR(32) NOT NULL,
  operator_id BIGINT NOT NULL,
  reason VARCHAR(200) NOT NULL,
  before_state VARCHAR(40) NOT NULL DEFAULT '',
  after_state VARCHAR(40) NOT NULL DEFAULT '',
  result VARCHAR(200) NOT NULL DEFAULT '',
  trace_id VARCHAR(64) NOT NULL,
  created_at DATETIME(3) NOT NULL,
  INDEX idx_ops_campaign(campaign_id,id),
  INDEX idx_ops_request(request_id)
);

-- Minimal demo shops, one per campus.
INSERT IGNORE INTO shop(id,campus_id,name,timezone,state,created_at,updated_at) VALUES
(1,1,'湖畔咖啡','Asia/Shanghai','ACTIVE',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3)),
(2,2,'松林书屋','Asia/Shanghai','ACTIVE',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3));
-- Demo staff (existing demo accounts, no new passwords): student3 works at 湖畔咖啡 (campus 1),
-- student2 at 松林书屋 (campus 2). student1 stays a plain student and cannot redeem.
INSERT IGNORE INTO shop_member(shop_id,user_id,role,state,created_at,updated_at) VALUES
(1,3,'STAFF','ACTIVE',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3)),
(2,2,'STAFF','ACTIVE',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3));
