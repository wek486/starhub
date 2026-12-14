-- V0.7 limited-quantity campaigns. Idempotent; run on every admin start.
INSERT IGNORE INTO sys_menu (menu_id,menu_name,parent_id,order_num,path,component,menu_type,perms,icon,create_by,create_time)
VALUES (9004,'限量活动',9000,3,'campaign','starhub/campaign/index','C','starhub:campaign:list','star','admin',NOW()),
(9005,'活动编辑',9004,1,'#',NULL,'F','starhub:campaign:edit','#','admin',NOW()),
(9006,'活动预热与暂停',9004,2,'#',NULL,'F','starhub:campaign:warmup','#','admin',NOW());
