-- V0.13 merchant onboarding. Idempotent; run on every admin start.
-- 9013 page + read permission (applications by state), 9014 approve (creates the shop) or reject.
INSERT IGNORE INTO sys_menu (menu_id,menu_name,parent_id,order_num,path,component,menu_type,perms,icon,create_by,create_time)
VALUES (9013,'商家入驻审核',9000,7,'merchant','starhub/merchant/index','C','starhub:merchant:list','shopping','admin',NOW()),
(9014,'入驻决定',9013,1,'#',NULL,'F','starhub:merchant:review','#','admin',NOW());

UPDATE sys_menu SET menu_name='学生开店管理' WHERE menu_id=9013 AND perms='starhub:merchant:list';
INSERT IGNORE INTO sys_menu (menu_id,menu_name,parent_id,order_num,path,component,menu_type,perms,icon,create_by,create_time)
VALUES (9015,'商家管理',9000,8,'shops','starhub/shops/index','C','starhub:shops:list','shopping','admin',NOW()),
(9016,'开通或暂停点单',9015,1,'#',NULL,'F','starhub:shops:operate','#','admin',NOW());
