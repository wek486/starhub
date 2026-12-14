USE starhub_demo;
SET @v04 = IF(EXISTS(SELECT 1 FROM information_schema.columns
    WHERE table_schema=DATABASE() AND table_name='listing' AND column_name='active_order_id'),
    'SELECT 1 WHERE FALSE',
    'ALTER TABLE listing ADD active_order_id BIGINT NULL, ADD UNIQUE KEY uk_active_order(active_order_id)');
PREPARE migrate FROM @v04;
EXECUTE migrate;
DEALLOCATE PREPARE migrate;

CREATE TABLE IF NOT EXISTS trade_order(
 id BIGINT PRIMARY KEY,
 listing_id BIGINT NOT NULL,
 buyer_id BIGINT NOT NULL,
 seller_id BIGINT NOT NULL,
 campus_id BIGINT NOT NULL,
 snapshot JSON NOT NULL,
 price_cent BIGINT NOT NULL,
 state VARCHAR(24) NOT NULL,
 request_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 expires_at DATETIME(3) NOT NULL,
 created_at DATETIME(3) NOT NULL,
 updated_at DATETIME(3) NOT NULL,
 occupied_listing BIGINT GENERATED ALWAYS AS
   (CASE WHEN state IN ('RESERVED','HANDED_OVER','MANUAL_REVIEW') THEN listing_id END) STORED,
 UNIQUE KEY uk_occupied(occupied_listing),
 UNIQUE KEY uk_buyer_request(buyer_id,request_id),
 INDEX idx_due(state,expires_at,id),
 INDEX idx_buyer(buyer_id,updated_at,id),
 INDEX idx_seller(seller_id,updated_at,id),
 FOREIGN KEY(listing_id) REFERENCES listing(id),
 FOREIGN KEY(buyer_id) REFERENCES app_user(id),
 FOREIGN KEY(seller_id) REFERENCES app_user(id),
 CHECK (seller_id <> buyer_id)
);

CREATE TABLE IF NOT EXISTS trade_request(
 user_id BIGINT NOT NULL,
 action VARCHAR(16) NOT NULL,
 request_key VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 digest CHAR(64) NOT NULL,
 result JSON,
 created_at DATETIME(3) NOT NULL,
 PRIMARY KEY(user_id,action,request_key)
);
CREATE TABLE IF NOT EXISTS order_log(
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 order_id BIGINT NOT NULL,
 operator_id BIGINT NULL,
 from_state VARCHAR(24),
 to_state VARCHAR(24) NOT NULL,
 reason VARCHAR(200) NOT NULL,
 request_id VARCHAR(64) NOT NULL,
 created_at DATETIME(3) NOT NULL,
 INDEX idx_order_log(order_id,id),
 FOREIGN KEY (order_id) REFERENCES trade_order(id)
);
CREATE TABLE IF NOT EXISTS outbox(
 event_id CHAR(36) PRIMARY KEY,
 event_type VARCHAR(40) NOT NULL,
 aggregate_id BIGINT NOT NULL,
 payload JSON NOT NULL,
 state VARCHAR(16) NOT NULL DEFAULT 'PENDING',
 created_at DATETIME(3) NOT NULL,
 INDEX idx_pending(state,created_at)
);

GRANT INSERT, UPDATE ON starhub_demo.trade_order TO 'starhub'@'127.0.0.1';
GRANT INSERT, UPDATE ON starhub_demo.trade_request TO 'starhub'@'127.0.0.1';
GRANT INSERT ON starhub_demo.order_log TO 'starhub'@'127.0.0.1';
GRANT INSERT ON starhub_demo.outbox TO 'starhub'@'127.0.0.1';
