-- V0.24 student user management. Idempotent; run on every admin start.
-- 9019 page + read permission (search, account detail, login history), 9020 disable / enable /
-- sign out everywhere / reset profile / unbind WeChat, each with a reason written to Core's account_audit.
INSERT IGNORE INTO sys_menu (menu_id,menu_name,parent_id,order_num,path,component,menu_type,perms,icon,create_by,create_time)
VALUES (9019,'用户管理',9000,0,'users','starhub/users/index','C','starhub:user:list','user','admin',NOW()),
(9020,'账号处置',9019,1,'#',NULL,'F','starhub:user:manage','#','admin',NOW());
