USE starhub_demo;

-- ALTER is atomic in MySQL 8. Existing fixtures have no seller and stay read-only.
SET @v03 = IF(EXISTS(SELECT 1 FROM information_schema.columns
    WHERE table_schema=DATABASE() AND table_name='listing' AND column_name='seller_id'),
    'SELECT 1 WHERE FALSE',
    'ALTER TABLE listing ADD seller_id BIGINT NULL, ADD version INT NOT NULL DEFAULT 1,
     ADD reason VARCHAR(500) NULL, ADD updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
         ON UPDATE CURRENT_TIMESTAMP(6),
     MODIFY published_at DATETIME NULL,
     ADD FOREIGN KEY(seller_id) REFERENCES app_user(id),
     ADD INDEX idx_mine(seller_id, updated_at), ADD INDEX idx_review(status, updated_at)');
PREPARE migrate FROM @v03;
EXECUTE migrate;
DEALLOCATE PREPARE migrate;

CREATE TABLE IF NOT EXISTS media_object(
 id CHAR(32) PRIMARY KEY,
 owner_id BIGINT NOT NULL,
 storage VARCHAR(12) NOT NULL,
 created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
 FOREIGN KEY(owner_id) REFERENCES app_user(id)
);
CREATE TABLE IF NOT EXISTS review_log(
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 listing_id BIGINT NOT NULL,
 reviewed_version INT NOT NULL,
 operator_id BIGINT NOT NULL,
 decision VARCHAR(12) NOT NULL,
 reason VARCHAR(500),
 request_id VARCHAR(64) NOT NULL,
 created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
 UNIQUE(listing_id,reviewed_version),
 FOREIGN KEY(listing_id) REFERENCES listing(id)
);
GRANT INSERT, UPDATE ON starhub_demo.listing TO 'starhub'@'127.0.0.1';
GRANT INSERT, DELETE ON starhub_demo.listing_image TO 'starhub'@'127.0.0.1';
GRANT INSERT ON starhub_demo.media_object TO 'starhub'@'127.0.0.1';
GRANT INSERT ON starhub_demo.review_log TO 'starhub'@'127.0.0.1';
