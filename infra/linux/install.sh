#!/usr/bin/env bash
# StarHub small-server install (Ubuntu, about 2 GB RAM). Run as root from the unpacked bundle:
#   sudo bash install.sh <public-origin>      e.g. http://114.55.145.30
# Bundle layout: jars/*.jar  web/  h5/  sql/*.sql  linux/ (this folder).
# Runs gateway, core, marketing and IM with small heaps behind Nginx. No Elasticsearch (search falls
# back to MySQL), no Nacos, no RuoYi admin. Reuses an existing local MySQL through its root socket and
# only creates the starhub_* databases and their own accounts. All secrets are generated here and stay
# in /etc/starhub (mode 600). Public demo students share the password in STARHUB_DEMO_PASSWORD.
# Campus ordering (docs/19-campus-dining.md) is on with three demo shops unless STARHUB_DINING=false;
# the web and H5 in the bundle must then be built with VITE_DINING=1 (infra/linux/bundle.sh does).
set -euo pipefail
ORIGIN=${1:?usage: install.sh http://your-ip-or-domain}
DEMO_PASSWORD=${STARHUB_DEMO_PASSWORD:-starhub}
DINING=${STARHUB_DINING:-true}   # campus ordering; set STARHUB_DINING=false to leave it off
HERE=$(cd "$(dirname "$0")/.." && pwd)
APP=/opt/starhub
ETC=/etc/starhub
DATA=/var/lib/starhub
export DEBIAN_FRONTEND=noninteractive

secret() { local f="$ETC/$1.key"; [ -s "$f" ] || { head -c 24 /dev/urandom | od -An -tx1 | tr -d ' \n' > "$f"; chmod 600 "$f"; }; cat "$f"; }

echo "== swap"
if ! swapon --show --noheadings | grep -q .; then
  fallocate -l 2G /swapfile && chmod 600 /swapfile && mkswap /swapfile >/dev/null && swapon /swapfile
  grep -q '^/swapfile ' /etc/fstab || echo '/swapfile none swap sw 0 0' >> /etc/fstab
fi
echo 'vm.swappiness=30' > /etc/sysctl.d/90-starhub.conf && sysctl -q -p /etc/sysctl.d/90-starhub.conf

echo "== packages"
apt-get update -qq
apt-get install -y -qq redis-server nginx rabbitmq-server >/dev/null

echo "== redis (127.0.0.1:6379)"
sed -i 's/^#\? *maxmemory .*/maxmemory 128mb/; s/^#\? *maxmemory-policy .*/maxmemory-policy noeviction/' /etc/redis/redis.conf
grep -q '^maxmemory ' /etc/redis/redis.conf || echo 'maxmemory 128mb' >> /etc/redis/redis.conf
grep -q '^maxmemory-policy ' /etc/redis/redis.conf || echo 'maxmemory-policy noeviction' >> /etc/redis/redis.conf
systemctl enable -q redis-server && systemctl restart redis-server
[ "$(redis-cli ping)" = PONG ]

echo "== rabbitmq (loopback only)"
install -d /etc/rabbitmq
# rabbit@localhost: the cloud hostname resolves to the private IP, which a loopback-only epmd cannot serve.
cat > /etc/rabbitmq/rabbitmq-env.conf <<'X'
NODENAME=rabbit@localhost
NODE_IP_ADDRESS=127.0.0.1
ERL_EPMD_ADDRESS=127.0.0.1
SERVER_ADDITIONAL_ERL_ARGS="-kernel inet_dist_use_interface {127,0,0,1}"
X
install -d /etc/systemd/system/epmd.socket.d
printf '[Socket]\nListenStream=\nListenStream=127.0.0.1:4369\n' > /etc/systemd/system/epmd.socket.d/loopback.conf
systemctl daemon-reload
systemctl stop rabbitmq-server epmd.service epmd.socket 2>/dev/null || true
systemctl start epmd.socket
cat > /etc/rabbitmq/rabbitmq.conf <<'X'
listeners.tcp.default = 127.0.0.1:5672
loopback_users.guest = true
vm_memory_high_watermark.absolute = 256MB
disk_free_limit.absolute = 1GB
X
systemctl enable -q rabbitmq-server && systemctl restart rabbitmq-server
install -d -m 700 "$ETC"
RABBIT=$(secret rabbit)
rabbitmqctl -q add_vhost starhub 2>/dev/null || true
rabbitmqctl -q add_user starhub "$RABBIT" 2>/dev/null || rabbitmqctl -q change_password starhub "$RABBIT"
rabbitmqctl -q set_permissions -p starhub starhub '.*' '.*' '.*'

echo "== mysql (starhub_* only)"
APPDB=$(secret app-db); MKTDB=$(secret marketing-db); IMDB=$(secret im-db)
mysql -e "CREATE USER IF NOT EXISTS 'starhub'@'127.0.0.1' IDENTIFIED BY '$APPDB'; ALTER USER 'starhub'@'127.0.0.1' IDENTIFIED BY '$APPDB'; GRANT SELECT ON starhub_demo.* TO 'starhub'@'127.0.0.1';"
for f in schema seed v03 v04 v05 trade-demo v11 errand-demo v12 community-demo v14 v16 v23 v24; do mysql < "$HERE/sql/$f.sql"; done
mysql -e "GRANT INSERT ON starhub_demo.student_account TO 'starhub'@'127.0.0.1';"
for f in marketing marketing-v08 marketing-v13 marketing-v17 marketing-v18 marketing-v19 marketing-v20 marketing-v21 marketing-v22 im im-v19; do mysql < "$HERE/sql/$f.sql"; done
mysql -e "CREATE USER IF NOT EXISTS 'starhub_mkt'@'127.0.0.1' IDENTIFIED BY '$MKTDB'; ALTER USER 'starhub_mkt'@'127.0.0.1' IDENTIFIED BY '$MKTDB'; GRANT SELECT, INSERT, UPDATE ON starhub_marketing.* TO 'starhub_mkt'@'127.0.0.1';
CREATE USER IF NOT EXISTS 'starhub_im'@'127.0.0.1' IDENTIFIED BY '$IMDB'; ALTER USER 'starhub_im'@'127.0.0.1' IDENTIFIED BY '$IMDB'; GRANT SELECT, INSERT, UPDATE ON starhub_im.* TO 'starhub_im'@'127.0.0.1';"

echo "== files"
id starhub >/dev/null 2>&1 || useradd --system --home-dir "$DATA" --shell /usr/sbin/nologin starhub
install -d -o starhub -g starhub "$DATA" "$DATA/uploads" /var/log/starhub
install -d "$APP/jars" "$APP/web" "$APP/h5"
# Rename into place: overwriting a jar a running JVM still reads makes it fail to load classes.
for j in "$HERE"/jars/*.jar; do n=$(basename "$j"); cp "$j" "$APP/jars/.$n.new" && mv -f "$APP/jars/.$n.new" "$APP/jars/$n"; done
rm -rf "$APP/web" "$APP/h5" && cp -r "$HERE/web" "$APP/web" && cp -r "$HERE/h5" "$APP/h5"
JWT=$(secret jwt); INTERNAL=$(secret internal)
URL='?allowPublicKeyRetrieval=true&sslMode=DISABLED&connectionTimeZone=UTC'
common="SPRING_PROFILES_ACTIVE=local
SERVER_ADDRESS=127.0.0.1
SPRING_DATA_REDIS_PORT=6379
STARHUB_REDIS_PORT=6379"
rabbit="SPRING_RABBITMQ_HOST=127.0.0.1
SPRING_RABBITMQ_PORT=5672
SPRING_RABBITMQ_USERNAME=starhub
SPRING_RABBITMQ_PASSWORD=$RABBIT
SPRING_RABBITMQ_VIRTUAL_HOST=starhub"
umask 077
cat > "$ETC/core.env" <<X
$common
$rabbit
SERVER_PORT=8100
DB_URL=jdbc:mysql://127.0.0.1:3306/starhub_demo$URL
DB_USER=starhub
DB_PASSWORD=$APPDB
STARHUB_JWT_KEY=$JWT
STARHUB_INTERNAL_KEY=$INTERNAL
STARHUB_STUDENT1=$DEMO_PASSWORD
STARHUB_STUDENT2=$DEMO_PASSWORD
STARHUB_STUDENT3=$DEMO_PASSWORD
STARHUB_OUTBOX_ENABLED=true
STARHUB_STORAGE=local
STARHUB_UPLOAD_DIR=$DATA/uploads
STARHUB_SEARCH_URL=http://127.0.0.1:9
X
cat > "$ETC/marketing.env" <<X
$common
$rabbit
SERVER_PORT=8130
MKT_DB_URL=jdbc:mysql://127.0.0.1:3306/starhub_marketing$URL
MKT_DB_USER=starhub_mkt
MKT_DB_PASSWORD=$MKTDB
STARHUB_JWT_KEY=$JWT
STARHUB_INTERNAL_KEY=$INTERNAL
STARHUB_MARKETING_ASYNC=true
STARHUB_DINING_ENABLED=$DINING
X
cat > "$ETC/im.env" <<X
$common
SERVER_PORT=8140
IM_DB_URL=jdbc:mysql://127.0.0.1:3306/starhub_im$URL
IM_DB_USER=starhub_im
IM_DB_PASSWORD=$IMDB
STARHUB_JWT_KEY=$JWT
STARHUB_INTERNAL_KEY=$INTERNAL
STARHUB_IM_ORIGINS=$ORIGIN
X
cat > "$ETC/gateway.env" <<X
$common
SERVER_PORT=8090
STARHUB_WS_ORIGINS=$ORIGIN
X
umask 022
chown -R root:starhub "$ETC" && chmod 750 "$ETC" && chmod 640 "$ETC"/*.env && chmod 600 "$ETC"/*.key

echo "== services"
cp "$HERE/linux/starhub@.service" /etc/systemd/system/
systemctl daemon-reload
wait_up() { for i in $(seq 1 120); do curl -fs "$1" >/dev/null 2>&1 && return 0; sleep 2; done; echo "timeout: $1"; journalctl -u "starhub@$2" -n 30 --no-pager; return 1; }
for s in core marketing im gateway; do
  systemctl enable -q "starhub@$s"
  systemctl restart "starhub@$s"
  case $s in
    core) wait_up http://127.0.0.1:8100/api/v1/ping core ;;
    gateway) wait_up http://127.0.0.1:8090/api/v1/ping gateway ;;
    *) sleep 5 ;;
  esac
done

echo "== nginx"
sed "s#__ROOT__#$APP#g" "$HERE/linux/nginx-starhub.conf" > /etc/nginx/sites-available/starhub
ln -sf /etc/nginx/sites-available/starhub /etc/nginx/sites-enabled/starhub
rm -f /etc/nginx/sites-enabled/default
nginx -t -q && systemctl enable -q nginx && systemctl reload-or-restart nginx
wait_up http://127.0.0.1/api/v1/marketing/health marketing
wait_up http://127.0.0.1/api/v1/im/health im
echo "== demo coupon campaign (renewed daily by cron)"
install -m 750 "$HERE/linux/demo-campaign.sh" "$APP/demo-campaign.sh"
"$APP/demo-campaign.sh"
echo "17 4 * * * root $APP/demo-campaign.sh >> /var/log/starhub/demo-campaign.log 2>&1" > /etc/cron.d/starhub-demo
if [ "$DINING" = true ]; then
  echo "== demo campus ordering shops"
  rm -rf "$APP/demo-dining" && cp -r "$HERE/linux/demo-dining" "$APP/demo-dining"
  install -m 750 "$HERE/linux/demo-dining.sh" "$APP/demo-dining.sh"
  "$APP/demo-dining.sh"
fi
echo "StarHub is up: $ORIGIN/  (H5: $ORIGIN/h5/)"
