USE starhub_demo;

CREATE TABLE IF NOT EXISTS wechat_identity (
  identity_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
  user_id BIGINT NOT NULL UNIQUE,
  bound_at DATETIME(3) NOT NULL,
  FOREIGN KEY (user_id) REFERENCES app_user(id)
);
GRANT INSERT ON starhub_demo.app_user TO 'starhub'@'127.0.0.1';
GRANT INSERT ON starhub_demo.wechat_identity TO 'starhub'@'127.0.0.1';
