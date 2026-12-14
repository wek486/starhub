-- V0.11 demo data: student3 (campus 1) is an approved runner; student1 has one open errand.
-- Repeatable. Applied by infra/db.ps1 after v11.sql; the isolated acceptance does not use it.
USE starhub_demo;
INSERT IGNORE INTO errand_runner(user_id,campus_id,intro,state,created_at,updated_at)
VALUES (3,1,'大二，住北区，下午课少，常去菜鸟驿站','APPROVED',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3));
INSERT IGNORE INTO errand_task(id,campus_id,requester_id,title,pickup,dropoff,note,reward_cent,state,epoch,
                               deadline_at,request_id,created_at,updated_at)
VALUES (8800001,1,1,'帮取一个中通快递','菜鸟驿站 3 号柜','北区 6 号楼楼下','取件码 6-2-1048，到了打电话',500,'OPEN',0,
        UTC_TIMESTAMP(3)+INTERVAL 7 DAY,'errand-demo-1',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3));
