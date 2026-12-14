USE starhub_demo;
SET @v05 = IF(EXISTS(SELECT 1 FROM information_schema.columns
 WHERE table_schema=DATABASE() AND table_name='outbox' AND column_name='lease_token'),
 'SELECT 1 WHERE FALSE',
 'ALTER TABLE outbox ADD attempts INT NOT NULL DEFAULT 0,
 ADD next_retry_at DATETIME(3), ADD lease_token CHAR(36), ADD last_error VARCHAR(255),
 ADD sent_at DATETIME(3), ADD trace_id VARCHAR(64), ADD version BIGINT,
 ADD INDEX idx_retry(state,next_retry_at)');
PREPARE migrate FROM @v05;
EXECUTE migrate;
DEALLOCATE PREPARE migrate;

CREATE TABLE IF NOT EXISTS order_notice(
 user_id BIGINT NOT NULL, event_id CHAR(36) NOT NULL, order_id BIGINT NOT NULL,
 state VARCHAR(24) NOT NULL, occurred_at DATETIME(3) NOT NULL,
 PRIMARY KEY(user_id,event_id), INDEX idx_recent(user_id,occurred_at)
);
GRANT UPDATE ON starhub_demo.outbox TO 'starhub'@'127.0.0.1';
GRANT INSERT, UPDATE ON starhub_demo.order_notice TO 'starhub'@'127.0.0.1';
