INSERT IGNORE INTO sys_menu (menu_id,menu_name,parent_id,order_num,path,component,menu_type,perms,icon,create_by,create_time)
VALUES (9017,'支付中心',9000,9,'payment','starhub/payment/index','C','starhub:payment:list','money','admin',NOW()),
(9018,'主动查单',9017,1,'#',NULL,'F','starhub:payment:query','#','admin',NOW());
