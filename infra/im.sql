-- StarHub V0.9 instant messaging store. Own logical database on the shared MySQL instance; the IM
-- service never reads or writes starhub_demo, starhub_marketing or starhub_admin. Its account
-- (starhub_im, created by infra/db.ps1) has SELECT, INSERT and UPDATE on this schema only.
-- Safe to run repeatedly: tables are created only when missing. All DATETIME columns hold UTC.
CREATE DATABASE IF NOT EXISTS starhub_im CHARACTER SET utf8mb4;
USE starhub_im;

-- One conversation per (campus, listing, buyer, seller). pair_key = campus:listing:lowerId:higherId,
-- so repeated or concurrent "contact seller" requests always land on the same row. The listing
-- title, price and cover are the snapshot taken when the conversation was opened; the live values
-- always come from Core. last_seq is the per-conversation message sequence (allocated under the
-- row lock of this row).
CREATE TABLE IF NOT EXISTS conversation(
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  pair_key VARCHAR(96) NOT NULL,
  campus_id BIGINT NOT NULL,
  listing_id BIGINT NOT NULL,
  buyer_id BIGINT NOT NULL,
  seller_id BIGINT NOT NULL,
  listing_title VARCHAR(120) NOT NULL,
  listing_price_cent BIGINT NOT NULL,
  listing_image VARCHAR(64) NULL,
  last_seq BIGINT NOT NULL DEFAULT 0,
  last_message_at DATETIME(3) NULL,
  created_at DATETIME(3) NOT NULL,
  updated_at DATETIME(3) NOT NULL,
  CONSTRAINT ck_conversation_people CHECK (buyer_id <> seller_id),
  CONSTRAINT ck_conversation_seq CHECK (last_seq >= 0),
  UNIQUE KEY uk_conversation_pair(pair_key),
  INDEX idx_conversation_listing(listing_id)
);

-- Exactly two members per conversation. read_seq only moves forward and never past last_seq
-- (enforced by the conditional UPDATE in the service). display_name is the Core username at the time
-- the conversation was opened.
CREATE TABLE IF NOT EXISTS conversation_member(
  conversation_id BIGINT NOT NULL,
  user_id BIGINT NOT NULL,
  role VARCHAR(8) NOT NULL,
  display_name VARCHAR(64) NOT NULL,
  read_seq BIGINT NOT NULL DEFAULT 0,
  created_at DATETIME(3) NOT NULL,
  updated_at DATETIME(3) NOT NULL,
  CONSTRAINT ck_member_role CHECK (role IN ('BUYER','SELLER')),
  CONSTRAINT ck_member_read CHECK (read_seq >= 0),
  PRIMARY KEY (conversation_id,user_id),
  INDEX idx_member_user(user_id,conversation_id)
);

-- The message table is the source of truth for history and offline sync. (conversation_id, seq) is
-- gap-free per conversation; (sender_id, client_msg_id) makes client retries idempotent.
-- request_hash = SHA-256 of conversation, type and the submitted body (text or listing id): the same
-- clientMsgId with a different request is a 409. body holds the text, or the card snapshot as JSON.
CREATE TABLE IF NOT EXISTS message(
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  conversation_id BIGINT NOT NULL,
  seq BIGINT NOT NULL,
  sender_id BIGINT NOT NULL,
  client_msg_id VARCHAR(64) NOT NULL,
  type VARCHAR(16) NOT NULL,
  body VARCHAR(4000) NOT NULL,
  request_hash CHAR(64) NOT NULL,
  created_at DATETIME(3) NOT NULL,
  CONSTRAINT ck_message_type_v10 CHECK (type IN ('TEXT','LISTING_CARD','FILE')),
  CONSTRAINT ck_message_seq CHECK (seq > 0),
  UNIQUE KEY uk_message_seq(conversation_id,seq),
  UNIQUE KEY uk_message_client(sender_id,client_msg_id)
);

-- Upgrade the original V0.9 CHECK in one atomic ALTER. On clean installs and re-runs skip the ALTER.
-- mysql-upgrade-begin
SET @im_migrate = IF(EXISTS(SELECT 1 FROM information_schema.TABLE_CONSTRAINTS
  WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='message' AND CONSTRAINT_NAME='ck_message_type'),
  'ALTER TABLE message DROP CHECK ck_message_type, ADD CONSTRAINT ck_message_type_v10 CHECK (type IN (''TEXT'',''LISTING_CARD'',''FILE''))', 'DO 0');
PREPARE im_stmt FROM @im_migrate;
EXECUTE im_stmt;
DEALLOCATE PREPARE im_stmt;
-- mysql-upgrade-end

-- Private, local multipart storage. Both IM nodes see the same bytes. One row per owner
-- serializes quota checks even when the user starts several uploads on different nodes.
CREATE TABLE IF NOT EXISTS im_file_owner(
  owner_id BIGINT PRIMARY KEY
);
CREATE TABLE IF NOT EXISTS im_file(
  upload_id CHAR(36) PRIMARY KEY,
  owner_id BIGINT NOT NULL,
  conversation_id BIGINT NOT NULL,
  file_name VARCHAR(150) NOT NULL,
  byte_size BIGINT NOT NULL,
  sha256 CHAR(64) NOT NULL,
  state VARCHAR(12) NOT NULL,
  touched_at DATETIME(3) NOT NULL,
  CHECK (state IN ('UPLOADING','READY','BOUND','EXPIRED')),
  INDEX idx_file_owner(owner_id,state),
  INDEX idx_file_expire(state,touched_at)
);
CREATE TABLE IF NOT EXISTS im_file_part(
  upload_id CHAR(36) NOT NULL,
  part_index INT NOT NULL,
  payload MEDIUMBLOB NULL,
  PRIMARY KEY(upload_id,part_index)
);

-- Push events written in the same transaction as the message or read change, published after the
-- commit and retried until published. Delivery is at-least-once; clients de-duplicate by
-- (conversation, seq). ref_id is the message id (MESSAGE), the new read_seq (READ) or the
-- conversation id (CONVERSATION); actor_id is the user who caused the event. Rows are kept as an
-- audit trail (the account cannot DELETE).
CREATE TABLE IF NOT EXISTS outbox(
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  event_id VARCHAR(40) NOT NULL,
  type VARCHAR(16) NOT NULL,
  conversation_id BIGINT NOT NULL,
  ref_id BIGINT NOT NULL,
  actor_id BIGINT NOT NULL,
  recipients VARCHAR(64) NOT NULL,
  state VARCHAR(8) NOT NULL,
  attempts INT NOT NULL DEFAULT 0,
  next_attempt_at DATETIME(3) NOT NULL,
  created_at DATETIME(3) NOT NULL,
  published_at DATETIME(3) NULL,
  CONSTRAINT ck_outbox_type CHECK (type IN ('MESSAGE','READ','CONVERSATION')),
  CONSTRAINT ck_outbox_state CHECK (state IN ('PENDING','SENT')),
  UNIQUE KEY uk_outbox_event(event_id),
  INDEX idx_outbox_due(state,next_attempt_at,id)
);
