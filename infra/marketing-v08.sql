-- StarHub V0.8 in-place upgrade of an existing V0.7 marketing database. Run after
-- infra/marketing.sql (which already created the new V0.8 tables). Idempotent: every change is
-- guarded by information_schema, so a fresh V0.8 database or a second run changes nothing.
-- Keeps every issued voucher, its original code and all historical states. MySQL 8 only.
USE starhub_marketing;

-- campaign.epoch: recovery fencing. Existing campaigns start at epoch 1, the value the V0.8 Lua
-- scripts assume for V0.7 Redis keys and stream entries without an epoch field.
SET @ddl = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
    AND TABLE_NAME='campaign' AND COLUMN_NAME='epoch')=0,
  'ALTER TABLE campaign ADD COLUMN epoch INT NOT NULL DEFAULT 1 AFTER version', 'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- claim_request.epoch: the epoch an accepted request was admitted under (NULL for V0.7 rows).
SET @ddl = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
    AND TABLE_NAME='claim_request' AND COLUMN_NAME='epoch')=0,
  'ALTER TABLE claim_request ADD COLUMN epoch INT NULL AFTER voucher_id', 'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- claim_compensation.note: free text of the last administrator decision.
SET @ddl = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
    AND TABLE_NAME='claim_compensation' AND COLUMN_NAME='note')=0,
  'ALTER TABLE claim_compensation ADD COLUMN note VARCHAR(200) NULL AFTER attempts', 'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- Compensation states HELD (deferred) and RESOLVED (closed without return). Replace the V0.7 check.
SET @ddl = IF((SELECT COUNT(*) FROM information_schema.TABLE_CONSTRAINTS WHERE TABLE_SCHEMA=DATABASE()
    AND TABLE_NAME='claim_compensation' AND CONSTRAINT_NAME='ck_compensation_state')=1,
  'ALTER TABLE claim_compensation DROP CHECK ck_compensation_state', 'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @ddl = IF((SELECT COUNT(*) FROM information_schema.TABLE_CONSTRAINTS WHERE TABLE_SCHEMA=DATABASE()
    AND TABLE_NAME='claim_compensation' AND CONSTRAINT_NAME='ck_compensation_state_v8')=0,
  'ALTER TABLE claim_compensation ADD CONSTRAINT ck_compensation_state_v8 CHECK (state IN (''PENDING'',''DONE'',''VERIFY'',''HELD'',''RESOLVED''))',
  'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- Indexes used by reconciliation.
SET @ddl = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE()
    AND TABLE_NAME='voucher' AND INDEX_NAME='idx_voucher_campaign_state')=0,
  'ALTER TABLE voucher ADD INDEX idx_voucher_campaign_state(campaign_id,state)', 'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;
SET @ddl = IF((SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE()
    AND TABLE_NAME='claim_compensation' AND INDEX_NAME='idx_compensation_campaign')=0,
  'ALTER TABLE claim_compensation ADD INDEX idx_compensation_campaign(campaign_id,state)', 'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;
