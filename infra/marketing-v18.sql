USE starhub_marketing;

-- Pending rows double as a transactional outbox. One active dispatch per dining order.
CREATE TABLE IF NOT EXISTS dining_delivery (
  order_id CHAR(64) PRIMARY KEY,
  attempt INT NOT NULL DEFAULT 1,
  reward_cent INT NOT NULL CHECK (reward_cent BETWEEN 100 AND 20000),
  errand_id BIGINT UNIQUE,
  state VARCHAR(20) NOT NULL DEFAULT 'QUEUED',
  version BIGINT NOT NULL DEFAULT 0,
  next_sync DATETIME(3) NOT NULL,
  INDEX delivery_due(next_sync,order_id)
);
