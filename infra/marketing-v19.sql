USE starhub_marketing;

CREATE TABLE IF NOT EXISTS dining_runner_review (
  order_id CHAR(64) PRIMARY KEY,
  runner_id BIGINT NOT NULL,
  stars INT NULL CHECK (stars BETWEEN 1 AND 5),
  comment_text VARCHAR(200) NOT NULL DEFAULT '',
  reviewed_at DATETIME(3) NULL,
  INDEX idx_runner_reviews(runner_id,reviewed_at)
);
