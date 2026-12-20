USE starhub_marketing;

CREATE TABLE IF NOT EXISTS dining_store (
  shop_id BIGINT PRIMARY KEY REFERENCES shop(id),
  enabled BOOLEAN NOT NULL,
  longitude DECIMAL(10,6),
  latitude DECIMAL(9,6),
  operator_id BIGINT NOT NULL,
  updated_at DATETIME(3) NOT NULL
);

CREATE TABLE IF NOT EXISTS dining_item (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  shop_id BIGINT NOT NULL REFERENCES shop(id),
  kind VARCHAR(12) NOT NULL,
  title VARCHAR(60) NOT NULL,
  cents INT NOT NULL CHECK (cents > 0),
  stock INT NOT NULL CHECK (stock >= 0),
  pickup VARCHAR(80) NOT NULL,
  delivery BOOLEAN NOT NULL,
  listed BOOLEAN NOT NULL DEFAULT TRUE,
  sold BIGINT NOT NULL DEFAULT 0,
  photo MEDIUMBLOB NOT NULL,
  request_key CHAR(64) NOT NULL UNIQUE,
  INDEX dining_catalog(shop_id,listed,id)
);

-- Only explicitly approved campaigns participate in checkout. Amounts in fen.
CREATE TABLE IF NOT EXISTS dining_offer (
  campaign_id BIGINT PRIMARY KEY REFERENCES campaign(id),
  minimum_cents INT NOT NULL,
  discount_cents INT NOT NULL,
  CHECK (minimum_cents >= discount_cents AND discount_cents >= 0)
);

CREATE TABLE IF NOT EXISTS dining_order (
  id CHAR(64) PRIMARY KEY,
  fingerprint CHAR(64) NOT NULL,
  buyer BIGINT NOT NULL,
  shop_id BIGINT NOT NULL,
  campus_id BIGINT NOT NULL,
  destination VARCHAR(100) NOT NULL,
  pickup VARCHAR(80) NOT NULL,
  voucher_id BIGINT NULL,
  pending_voucher BIGINT NULL UNIQUE,
  total INT NOT NULL DEFAULT 0,
  discount INT NOT NULL DEFAULT 0,
  state VARCHAR(16) NOT NULL DEFAULT 'NEW',
  created_at DATETIME(3) NOT NULL,
  INDEX dining_buyer(buyer,created_at),
  INDEX dining_shop(shop_id,state,created_at),
  INDEX dining_expiry(state,created_at)
);

CREATE TABLE IF NOT EXISTS dining_line (
  order_id CHAR(64) NOT NULL,
  item_id BIGINT NOT NULL,
  title VARCHAR(60) NOT NULL,
  cents INT NOT NULL,
  qty INT NOT NULL,
  PRIMARY KEY(order_id,item_id)
);

-- item_id=0 is the store itself. Product ids are generated from 1.
CREATE TABLE IF NOT EXISTS dining_review (
  order_id CHAR(64) NOT NULL,
  shop_id BIGINT NOT NULL,
  item_id BIGINT NOT NULL,
  stars INT NOT NULL CHECK (stars BETWEEN 1 AND 5),
  comment_text VARCHAR(200) NOT NULL,
  created_at DATETIME(3) NOT NULL,
  PRIMARY KEY(order_id,item_id),
  INDEX dining_feedback(shop_id,item_id,created_at)
);
