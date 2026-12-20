USE starhub_im;

CREATE TABLE IF NOT EXISTS dining_message (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  room VARCHAR(100) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  sender_id BIGINT NOT NULL,
  sender_role VARCHAR(12) NOT NULL,
  client_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  content VARCHAR(500) NOT NULL,
  created_at DATETIME(3) NOT NULL,
  UNIQUE KEY uk_dining_message(sender_id,client_id),
  INDEX idx_dining_room(room,id)
);
