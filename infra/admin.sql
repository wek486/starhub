-- Run once on a newly created RuoYi demo schema.
START TRANSACTION;
UPDATE sys_user SET user_name='observer', nick_name='值班观察员' WHERE user_id=2;
UPDATE sys_user SET nick_name='星集管理员' WHERE user_id=1;
UPDATE sys_role SET role_name='值班观察员',role_key='observer', remark='只允许查看个人信息与后台首页' WHERE role_id=2;
DELETE FROM sys_role_menu WHERE role_id=2;
DELETE FROM sys_menu WHERE menu_id IN (4,111);
UPDATE sys_config SET config_value='false' WHERE config_key='sys.account.captchaEnabled';
INSERT INTO sys_menu (menu_id,menu_name,parent_id,order_num,path,component,menu_type,perms,icon,create_by,create_time)
VALUES (9000,'星集管理',0,0,'starhub',NULL,'M','','example','admin',NOW()),
(9001,'校区范围',9000,1,'campus','starhub/campus/index','C','starhub:campus:list','school','admin',NOW());
COMMIT;
CREATE TABLE starhub_campus_scope(campus_id BIGINT PRIMARY KEY,campus_name VARCHAR(64) NOT NULL);
INSERT INTO starhub_campus_scope VALUES (1,'湖畔校区'),(2,'松林校区');
