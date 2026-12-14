#!/usr/bin/env bash
# Keeps one open demo coupon campaign on the public server (a campaign may last at most 31 days).
# Run daily from cron: creates and warms up a new 30-day campaign when none ends more than 3 days
# from now with stock left.
set -euo pipefail
open=$(mysql -N -e "SELECT COUNT(*) FROM starhub_marketing.campaign WHERE shop_id=1 AND end_at > UTC_TIMESTAMP() + INTERVAL 3 DAY AND remaining > 0")
[ "$open" -gt 0 ] && exit 0
K=$(cat /etc/starhub/internal.key)
S=$(date -u -d "-2 min" +%FT%TZ); E=$(date -u -d "+30 days" +%FT%TZ); V=$(date -u -d "+60 days" +%FT%TZ)
api() { curl -fsS -H "X-Internal-Key: $K" -H "X-Operator-Id: 1" -H "Content-Type: application/json" -d "$2" "http://127.0.0.1:8130/internal/marketing$1"; }
title='湖畔咖啡 美式半价券'
desc='在线演示活动，每人限领一张'
id=$(api /campaigns "{\"shopId\":1,\"title\":\"$title\",\"description\":\"$desc\",\"startAt\":\"$S\",\"endAt\":\"$E\",\"voucherExpiresAt\":\"$V\",\"total\":2000}" \
  | python3 -c 'import sys,json;print(json.load(sys.stdin)["data"]["id"])')
api "/campaigns/$id/warmup" '{}' >/dev/null
echo "$(date -u +%FT%TZ) demo campaign $id open until $E"
