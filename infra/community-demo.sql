-- V0.12 demo data: a few campus-1 posts and one upcoming event. Repeatable (INSERT IGNORE).
USE starhub_demo;
INSERT IGNORE INTO community_post(id,campus_id,author_id,kind,title,body,place,state,request_id,created_at,updated_at) VALUES
(8900001,1,3,'POST','周六早上一起去爬后山吗','打算 8 点南门集合，2 小时左右，路线比较平缓，欢迎新手。','', 'VISIBLE','community-demo-1',UTC_TIMESTAMP(3)-INTERVAL 3 HOUR,UTC_TIMESTAMP(3)-INTERVAL 3 HOUR),
(8900002,1,1,'LOST','丢了一张蓝色卡套的校园卡','昨晚在二食堂二楼丢的，卡套上有小熊贴纸，捡到的同学麻烦联系我。','二食堂二楼','VISIBLE','community-demo-2',UTC_TIMESTAMP(3)-INTERVAL 2 HOUR,UTC_TIMESTAMP(3)-INTERVAL 2 HOUR),
(8900003,1,3,'FOUND','图书馆三楼捡到一把伞','黑色长柄伞，已交到三楼服务台。','图书馆三楼','VISIBLE','community-demo-3',UTC_TIMESTAMP(3)-INTERVAL 1 HOUR,UTC_TIMESTAMP(3)-INTERVAL 1 HOUR);
INSERT IGNORE INTO campus_event(id,campus_id,organizer_id,title,place,detail,starts_at,ends_at,capacity,state,checkin_code,request_id,created_at,updated_at)
VALUES (8900101,1,3,'草坪音乐会','中心草坪','自带坐垫，雨天改到学生活动中心。',UTC_TIMESTAMP(3)+INTERVAL 7 DAY,UTC_TIMESTAMP(3)+INTERVAL 7 DAY+INTERVAL 2 HOUR,60,'OPEN','482915','community-demo-e1',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3));
