-- V0.12 campus community (posts, lost and found, comments, reports) and campus events (enrol, check-in).
-- Repeatable: every statement is IF NOT EXISTS.
USE starhub_demo;

CREATE TABLE IF NOT EXISTS community_post(
 id BIGINT PRIMARY KEY,
 campus_id BIGINT NOT NULL,
 author_id BIGINT NOT NULL,
 kind VARCHAR(8) NOT NULL,               -- POST / LOST / FOUND
 title VARCHAR(60) NOT NULL,
 body VARCHAR(1000) NOT NULL,
 place VARCHAR(60) NOT NULL DEFAULT '',
 state VARCHAR(12) NOT NULL,             -- VISIBLE / RESOLVED / ARCHIVED / HIDDEN
 hidden_reason VARCHAR(200) NOT NULL DEFAULT '',
 hidden_from VARCHAR(12) NULL,             -- state to restore when a moderator un-hides
 comment_count INT NOT NULL DEFAULT 0,
 report_count INT NOT NULL DEFAULT 0,
 request_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 created_at DATETIME(3) NOT NULL,
 updated_at DATETIME(3) NOT NULL,
 UNIQUE KEY uk_post_request(author_id,request_id),
 INDEX idx_post_feed(campus_id,state,created_at,id),
 INDEX idx_post_kind(campus_id,kind,state,created_at,id),
 INDEX idx_post_reported(state,report_count,updated_at),
 INDEX idx_post_author(author_id,created_at,id),
 FOREIGN KEY(campus_id) REFERENCES campus(id),
 FOREIGN KEY(author_id) REFERENCES app_user(id)
);

CREATE TABLE IF NOT EXISTS community_comment(
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 post_id BIGINT NOT NULL,
 author_id BIGINT NOT NULL,
 body VARCHAR(300) NOT NULL,
 request_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 created_at DATETIME(3) NOT NULL,
 UNIQUE KEY uk_comment_request(author_id,request_id),
 INDEX idx_comment_post(post_id,id),
 FOREIGN KEY(post_id) REFERENCES community_post(id),
 FOREIGN KEY(author_id) REFERENCES app_user(id)
);

-- One report per person per post: repeating a report changes nothing.
CREATE TABLE IF NOT EXISTS community_report(
 post_id BIGINT NOT NULL,
 reporter_id BIGINT NOT NULL,
 reason VARCHAR(100) NOT NULL,
 created_at DATETIME(3) NOT NULL,
 PRIMARY KEY(post_id,reporter_id),
 FOREIGN KEY(post_id) REFERENCES community_post(id),
 FOREIGN KEY(reporter_id) REFERENCES app_user(id)
);

CREATE TABLE IF NOT EXISTS community_moderation(
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 post_id BIGINT NOT NULL,
 operator_id BIGINT NULL,                -- NULL: automatic hide after enough reports
 action VARCHAR(12) NOT NULL,            -- AUTO_HIDE / HIDE / RESTORE
 reason VARCHAR(200) NOT NULL,
 created_at DATETIME(3) NOT NULL,
 INDEX idx_moderation_post(post_id,id),
 FOREIGN KEY(post_id) REFERENCES community_post(id)
);

CREATE TABLE IF NOT EXISTS campus_event(
 id BIGINT PRIMARY KEY,
 campus_id BIGINT NOT NULL,
 organizer_id BIGINT NOT NULL,
 title VARCHAR(60) NOT NULL,
 place VARCHAR(60) NOT NULL,
 detail VARCHAR(500) NOT NULL,
 starts_at DATETIME(3) NOT NULL,
 ends_at DATETIME(3) NOT NULL,
 capacity INT NOT NULL CHECK (capacity BETWEEN 1 AND 2000),
 enrolled INT NOT NULL DEFAULT 0,
 checked_in INT NOT NULL DEFAULT 0,
 state VARCHAR(12) NOT NULL,             -- OPEN / CANCELLED
 checkin_code CHAR(6) NOT NULL,
 request_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 created_at DATETIME(3) NOT NULL,
 updated_at DATETIME(3) NOT NULL,
 UNIQUE KEY uk_event_request(organizer_id,request_id),
 INDEX idx_event_campus(campus_id,state,starts_at,id),
 FOREIGN KEY(campus_id) REFERENCES campus(id),
 FOREIGN KEY(organizer_id) REFERENCES app_user(id),
 CHECK (enrolled BETWEEN 0 AND capacity),
 CHECK (ends_at > starts_at)
);

CREATE TABLE IF NOT EXISTS event_enrollment(
 event_id BIGINT NOT NULL,
 user_id BIGINT NOT NULL,
 state VARCHAR(12) NOT NULL,             -- ENROLLED / CANCELLED
 checked_in_at DATETIME(3) NULL,
 created_at DATETIME(3) NOT NULL,
 updated_at DATETIME(3) NOT NULL,
 PRIMARY KEY(event_id,user_id),
 INDEX idx_enrollment_user(user_id,updated_at),
 FOREIGN KEY(event_id) REFERENCES campus_event(id),
 FOREIGN KEY(user_id) REFERENCES app_user(id)
);

-- Core account (SELECT on the whole schema from db.ps1) writes these tables; no DELETE.
GRANT INSERT, UPDATE ON starhub_demo.community_post TO 'starhub'@'127.0.0.1';
GRANT INSERT ON starhub_demo.community_comment TO 'starhub'@'127.0.0.1';
GRANT INSERT ON starhub_demo.community_report TO 'starhub'@'127.0.0.1';
GRANT INSERT ON starhub_demo.community_moderation TO 'starhub'@'127.0.0.1';
GRANT INSERT, UPDATE ON starhub_demo.campus_event TO 'starhub'@'127.0.0.1';
GRANT INSERT, UPDATE ON starhub_demo.event_enrollment TO 'starhub'@'127.0.0.1';
