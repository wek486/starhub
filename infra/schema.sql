CREATE DATABASE IF NOT EXISTS starhub_demo CHARACTER SET utf8mb4;
USE starhub_demo;
CREATE TABLE IF NOT EXISTS campus(id BIGINT PRIMARY KEY, name VARCHAR(80) NOT NULL);
CREATE TABLE IF NOT EXISTS app_user(id BIGINT PRIMARY KEY, campus_id BIGINT NOT NULL, FOREIGN KEY(campus_id) REFERENCES campus(id));
CREATE TABLE IF NOT EXISTS student_account(
 user_id BIGINT PRIMARY KEY, username VARCHAR(64) UNIQUE NOT NULL,
 password_hash VARCHAR(100) NOT NULL,
 FOREIGN KEY(user_id) REFERENCES app_user(id)
);
CREATE TABLE IF NOT EXISTS category(id BIGINT PRIMARY KEY, name VARCHAR(40) NOT NULL);
CREATE TABLE IF NOT EXISTS listing(
 id BIGINT PRIMARY KEY, campus_id BIGINT NOT NULL, category_id BIGINT NOT NULL,
 title VARCHAR(120) NOT NULL, description TEXT NOT NULL,
 price_cent BIGINT NOT NULL CHECK (price_cent >= 0), status VARCHAR(20) NOT NULL,
 published_at DATETIME NOT NULL,
 FOREIGN KEY(campus_id) REFERENCES campus(id), FOREIGN KEY(category_id) REFERENCES category(id),
 INDEX idx_visible(campus_id,status,published_at,id)
);
CREATE TABLE IF NOT EXISTS listing_image(
 listing_id BIGINT NOT NULL, position INT NOT NULL, object_key VARCHAR(200) NOT NULL,
 PRIMARY KEY(listing_id,position), FOREIGN KEY(listing_id) REFERENCES listing(id)
);
