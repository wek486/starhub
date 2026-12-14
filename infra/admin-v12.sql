-- V0.12 community moderation. Idempotent; run on every admin start.
-- 9011 page + read permission (hidden / reported queues), 9012 hide or restore with a reason.
INSERT IGNORE INTO sys_menu (menu_id,menu_name,parent_id,order_num,path,component,menu_type,perms,icon,create_by,create_time)
VALUES (9011,'社区内容审核',9000,6,'post','starhub/post/index','C','starhub:post:list','message','admin',NOW()),
(9012,'隐藏与恢复',9011,1,'#',NULL,'F','starhub:post:moderate','#','admin',NOW());
