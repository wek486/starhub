#!/usr/bin/env bash
# Demo campus ordering data for the public server: three 湖畔校区 shops managed by student3, with dishes
# and groceries. Safe to run again: shops use fixed ids and every item has a fixed request key, so nothing
# is duplicated. Needs marketing with STARHUB_DINING_ENABLED=true and the gateway on 127.0.0.1:8090.
# Photos are plain text cards from demo-dining/ next to this script (illustrations only).
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
PHOTOS=${STARHUB_DINING_PHOTOS:-$HERE/demo-dining}
API=http://127.0.0.1:8090/api/v1

mysql starhub_marketing <<'SQL'
INSERT IGNORE INTO shop(id,campus_id,name,timezone,state,created_at,updated_at) VALUES
(9130101,1,'学一食堂','Asia/Shanghai','ACTIVE',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3)),
(9130102,1,'湖畔便利店','Asia/Shanghai','ACTIVE',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3));
INSERT IGNORE INTO shop_member(shop_id,user_id,role,display_name,state,created_at,updated_at) VALUES
(9130101,3,'MANAGER','student3','ACTIVE',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3)),
(9130102,3,'MANAGER','student3','ACTIVE',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3));
INSERT IGNORE INTO dining_store(shop_id,enabled,longitude,latitude,operator_id,updated_at) VALUES
(1,TRUE,120.123400,30.271200,1,UTC_TIMESTAMP(3)),
(9130101,TRUE,120.125100,30.269800,1,UTC_TIMESTAMP(3)),
(9130102,TRUE,120.121900,30.268700,1,UTC_TIMESTAMP(3));
SQL

PASSWORD=$(sed -n 's/^STARHUB_STUDENT3=//p' /etc/starhub/core.env)
TOKEN=$(curl -fsS -H 'X-StarHub-Client: web' -H 'Content-Type: application/json' \
  -d "{\"username\":\"student3\",\"password\":\"$PASSWORD\",\"campusId\":1,\"device\":\"服务器 · 演示数据\"}" \
  "$API/auth/login" | python3 -c 'import sys,json;print(json.load(sys.stdin)["data"]["accessToken"])')
trap 'curl -fsS -o /dev/null -X POST -H "X-StarHub-Client: web" -H "Authorization: Bearer $TOKEN" "$API/auth/logout" || true' EXIT

SIZE_NOODLE='[{"kind":"SIZE","label":"标准","extra":0},{"kind":"SIZE","label":"加面","extra":200},{"kind":"TASTE","label":"不辣","extra":0},{"kind":"TASTE","label":"微辣","extra":0},{"kind":"TASTE","label":"中辣","extra":0}]'
SIZE_CUP='[{"kind":"SIZE","label":"中杯","extra":0},{"kind":"SIZE","label":"大杯","extra":300},{"kind":"TASTE","label":"少冰","extra":0},{"kind":"TASTE","label":"去冰","extra":0},{"kind":"TASTE","label":"热饮","extra":0}]'
SPICY='[{"kind":"TASTE","label":"微辣","extra":0},{"kind":"TASTE","label":"中辣","extra":0},{"kind":"TASTE","label":"特辣","extra":0}]'
RICE='[{"kind":"SIZE","label":"标准","extra":0},{"kind":"SIZE","label":"加饭","extra":100}]'

# shop kind photo title cents pickup delivery [options]
item() {
  curl -fsS -o /dev/null -H 'X-StarHub-Client: web' -H "Authorization: Bearer $TOKEN" \
    -H "Idempotency-Key: demo-dining-$3" \
    --form-string "shop=$1" --form-string "kind=$2" --form-string "title=$4" --form-string "cents=$5" \
    --form-string "stock=999" --form-string "pickup=$6" --form-string "delivery=$7" \
    --form-string "options=${8:-[]}" -F "file=@$PHOTOS/$3.jpg;type=image/jpeg" "$API/marketing/dining/items"
}
CAFE='湖畔咖啡 · 图书馆一楼'; CANTEEN='学一食堂 · 二楼 3 号窗口'; STORE='湖畔便利店 · 7 栋宿舍楼下'
item 1 FOOD americano '美式咖啡' 1200 "$CAFE" true "$SIZE_CUP"
item 1 FOOD coconut-latte '生椰拿铁' 1600 "$CAFE" true "$SIZE_CUP"
item 1 FOOD croissant '黄油可颂' 900 "$CAFE" true
item 9130101 FOOD beef-noodles '红烧牛肉面' 1500 "$CANTEEN" true "$SIZE_NOODLE"
item 9130101 FOOD braised-chicken '黄焖鸡米饭' 1600 "$CANTEEN" true "$RICE"
item 9130101 FOOD tomato-egg '番茄炒蛋盖饭' 1200 "$CANTEEN" true "$RICE"
item 9130101 FOOD spicy-pot '麻辣香锅' 2200 "$CANTEEN" false "$SPICY"
item 9130101 FOOD buns '鲜肉包（两个）' 600 "$CANTEEN" true
item 9130101 FOOD soy-milk '现磨豆浆' 300 "$CANTEEN" true
item 9130102 GROCERY water '矿泉水 550ml' 200 "$STORE" true
item 9130102 GROCERY yogurt '原味酸奶' 500 "$STORE" true
item 9130102 GROCERY chips '薯片 原味' 700 "$STORE" true
item 9130102 GROCERY notebook 'B5 笔记本' 800 "$STORE" true
echo "$(date -u +%FT%TZ) demo dining: $(mysql -N starhub_marketing -e "SELECT COUNT(*) FROM dining_item WHERE shop_id IN (1,9130101,9130102)") items in 3 shops"
