-- V0.8 reconciliation and anomaly handling. Idempotent; run on every admin start.
-- 9007 page + read permission (reports, anomalies, compensations, ops log, read-only reconcile run)
-- 9008 handle permission (retry / return / close / hold one request with a reason)
INSERT IGNORE INTO sys_menu (menu_id,menu_name,parent_id,order_num,path,component,menu_type,perms,icon,create_by,create_time)
VALUES (9007,'对账与异常',9000,4,'reconcile','starhub/reconcile/index','C','starhub:reconcile:list','monitor','admin',NOW()),
(9008,'异常处置',9007,1,'#',NULL,'F','starhub:reconcile:handle','#','admin',NOW());
