USE starhub_marketing;

CREATE TABLE IF NOT EXISTS dining_option (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  item_id BIGINT NOT NULL,
  kind VARCHAR(12) NOT NULL,
  label VARCHAR(24) NOT NULL,
  extra INT NOT NULL CHECK (extra BETWEEN 0 AND 100000),
  active BOOLEAN NOT NULL DEFAULT TRUE,
  INDEX menu_options(item_id,active,id)
);

CREATE TABLE IF NOT EXISTS dining_selection (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  order_id CHAR(64) NOT NULL,
  item_id BIGINT NOT NULL,
  description VARCHAR(60) NOT NULL,
  cents INT NOT NULL,
  qty INT NOT NULL,
  INDEX selection_lines(order_id,item_id)
);

CREATE TABLE IF NOT EXISTS dining_refund (
  order_id CHAR(64) PRIMARY KEY,
  amount INT NOT NULL CHECK (amount>0),
  reason VARCHAR(200) NOT NULL,
  state VARCHAR(16) NOT NULL,
  response VARCHAR(200) NOT NULL DEFAULT '',
  operator_id BIGINT NULL,
  created_at DATETIME(3) NOT NULL,
  updated_at DATETIME(3) NOT NULL,
  INDEX refund_queue(state,updated_at)
);

CREATE TABLE IF NOT EXISTS dining_refund_event (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  order_id CHAR(64) NOT NULL,
  actor BIGINT NOT NULL,
  state VARCHAR(16) NOT NULL,
  note VARCHAR(200) NOT NULL,
  created_at DATETIME(3) NOT NULL,
  INDEX refund_history(order_id,id)
);

CREATE TABLE IF NOT EXISTS dining_earning (
  order_id CHAR(64) PRIMARY KEY,
  runner_id BIGINT NOT NULL,
  reward_cent INT NOT NULL,
  earned_at DATETIME(3) NULL,
  paid_by BIGINT NULL,
  paid_at DATETIME(3) NULL,
  received_at DATETIME(3) NULL,
  INDEX runner_earnings(runner_id,earned_at),
  INDEX runner_receipts(runner_id,received_at)
);

-- Older completed trips have no reliable completion timestamp.
INSERT IGNORE INTO dining_earning(order_id,runner_id,reward_cent)
SELECT r.order_id,r.runner_id,x.reward_cent FROM dining_runner_review r
JOIN dining_delivery x ON x.order_id=r.order_id WHERE x.state='COMPLETED';
