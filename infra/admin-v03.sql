INSERT IGNORE INTO sys_menu (menu_id,menu_name,parent_id,order_num,path,component,menu_type,perms,icon,create_by,create_time)
VALUES (9002,'商品审核',9000,2,'listing','starhub/listing/index','C','starhub:listing:list','shopping','admin',NOW()),
(9003,'审核决定',9002,1,'#',NULL,'F','starhub:listing:review','#','admin',NOW());
