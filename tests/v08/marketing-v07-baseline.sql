-- Frozen copy of the V0.7 infra/marketing.sql, used only by infra/test-v08.ps1 to verify the in-place upgrade path.
-- StarHub V0.7 marketing store. Own logical database on the shared MySQL instance; the marketing
-- service never reads or writes starhub_demo or starhub_admin. Safe to run repeatedly: tables are
-- created only when missing and the demo shops use INSERT IGNORE. All DATETIME columns hold UTC.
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
  INDEX idx_voucher_user(user_id,id)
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
  created_at DATETIME(3) NOT NULL,
  updated_at DATETIME(3) NOT NULL,
  CONSTRAINT ck_compensation_state CHECK (state IN ('PENDING','DONE','VERIFY')),
  INDEX idx_compensation_state(state,updated_at)
);

-- Minimal demo shops, one per campus.
INSERT IGNORE INTO shop(id,campus_id,name,timezone,state,created_at,updated_at) VALUES
(1,1,'湖畔咖啡','Asia/Shanghai','ACTIVE',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3)),
(2,2,'松林书屋','Asia/Shanghai','ACTIVE',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3));
