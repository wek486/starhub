-- V0.11 errand runner qualification. Idempotent; run on every admin start.
-- 9009 page + read permission (applications by state), 9010 approve / reject / suspend with a reason.
INSERT IGNORE INTO sys_menu (menu_id,menu_name,parent_id,order_num,path,component,menu_type,perms,icon,create_by,create_time)
VALUES (9009,'跑腿员审核',9000,5,'runner','starhub/runner/index','C','starhub:runner:list','peoples','admin',NOW()),
(9010,'资格决定',9009,1,'#',NULL,'F','starhub:runner:review','#','admin',NOW());
