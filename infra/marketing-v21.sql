USE starhub_marketing;

CREATE TABLE IF NOT EXISTS dining_payment (
  order_id CHAR(64) PRIMARY KEY,
  state VARCHAR(24) NOT NULL,
  refund_cent INT NOT NULL DEFAULT 0,
  paid_at DATETIME(3),
  retry_at DATETIME(3) NOT NULL,
  INDEX idx_dining_pay_retry(state,retry_at)
);
