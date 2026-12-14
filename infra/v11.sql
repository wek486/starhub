-- V0.11 campus errands (跑腿). Repeatable: every statement is IF NOT EXISTS.
-- Runner qualification, errand tasks with an assignment epoch, an audit log and per-user notices.
USE starhub_demo;

CREATE TABLE IF NOT EXISTS errand_runner(
 user_id BIGINT PRIMARY KEY,
 campus_id BIGINT NOT NULL,
 intro VARCHAR(200) NOT NULL,
 state VARCHAR(16) NOT NULL,             -- PENDING / APPROVED / REJECTED / SUSPENDED
 review_reason VARCHAR(200) NOT NULL DEFAULT '',
 reviewer_id BIGINT NULL,
 created_at DATETIME(3) NOT NULL,
 updated_at DATETIME(3) NOT NULL,
 INDEX idx_runner_state(state,campus_id,updated_at),
 FOREIGN KEY(user_id) REFERENCES app_user(id),
 FOREIGN KEY(campus_id) REFERENCES campus(id)
);

CREATE TABLE IF NOT EXISTS errand_task(
 id BIGINT PRIMARY KEY,
 campus_id BIGINT NOT NULL,
 requester_id BIGINT NOT NULL,
 runner_id BIGINT NULL,
 title VARCHAR(60) NOT NULL,
 pickup VARCHAR(80) NOT NULL,
 dropoff VARCHAR(80) NOT NULL,
 note VARCHAR(300) NOT NULL,
 reward_cent INT NOT NULL CHECK (reward_cent BETWEEN 100 AND 20000),
 state VARCHAR(16) NOT NULL,             -- OPEN / ACCEPTED / PICKED_UP / DELIVERED / COMPLETED / CANCELLED / EXPIRED / MANUAL_REVIEW
 epoch INT NOT NULL,                     -- +1 on every (re)assignment; runner commands must present it
 reassigned INT NOT NULL DEFAULT 0,
 deadline_at DATETIME(3) NOT NULL,       -- what happens at the deadline depends on the state
 request_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 created_at DATETIME(3) NOT NULL,
 updated_at DATETIME(3) NOT NULL,
 UNIQUE KEY uk_errand_request(requester_id,request_id),
 INDEX idx_errand_hall(campus_id,state,created_at,id),
 INDEX idx_errand_due(state,deadline_at,id),
 INDEX idx_errand_requester(requester_id,updated_at,id),
 INDEX idx_errand_runner(runner_id,updated_at,id),
 FOREIGN KEY(campus_id) REFERENCES campus(id),
 FOREIGN KEY(requester_id) REFERENCES app_user(id),
 FOREIGN KEY(runner_id) REFERENCES app_user(id),
 CHECK (runner_id IS NULL OR runner_id <> requester_id)
);

CREATE TABLE IF NOT EXISTS errand_log(
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 errand_id BIGINT NOT NULL,
 operator_id BIGINT NULL,
 runner_id BIGINT NULL,
 epoch INT NOT NULL,
 from_state VARCHAR(16),
 to_state VARCHAR(16) NOT NULL,
 reason VARCHAR(200) NOT NULL,
 request_id VARCHAR(64) NOT NULL,
 created_at DATETIME(3) NOT NULL,
 INDEX idx_errand_log(errand_id,id),
 FOREIGN KEY(errand_id) REFERENCES errand_task(id)
);

-- Written in the same transaction as the state change, so a notice never describes a rolled-back step.
CREATE TABLE IF NOT EXISTS errand_notice(
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 user_id BIGINT NOT NULL,
 errand_id BIGINT NOT NULL,
 state VARCHAR(16) NOT NULL,
 message VARCHAR(120) NOT NULL,
 read_at DATETIME(3) NULL,
 created_at DATETIME(3) NOT NULL,
 INDEX idx_errand_notice(user_id,id),
 FOREIGN KEY(errand_id) REFERENCES errand_task(id)
);

-- Core account (SELECT on the whole schema from db.ps1) writes these tables; no DELETE.
GRANT INSERT, UPDATE ON starhub_demo.errand_runner TO 'starhub'@'127.0.0.1';
GRANT INSERT, UPDATE ON starhub_demo.errand_task TO 'starhub'@'127.0.0.1';
GRANT INSERT ON starhub_demo.errand_log TO 'starhub'@'127.0.0.1';
GRANT INSERT, UPDATE ON starhub_demo.errand_notice TO 'starhub'@'127.0.0.1';
