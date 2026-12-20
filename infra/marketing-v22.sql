USE starhub_marketing;

CREATE TABLE IF NOT EXISTS dining_payment_watch (
  order_id CHAR(64) PRIMARY KEY,
  failures INT NOT NULL DEFAULT 0,
  mismatch BOOLEAN NOT NULL DEFAULT FALSE,
  checked_at DATETIME(3),
  checked_by BIGINT,
  failed_at DATETIME(3)
);
