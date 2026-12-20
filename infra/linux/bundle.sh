#!/usr/bin/env bash
# Builds the Linux server bundle that install.sh expects: jars/ web/ h5/ sql/ linux/.
#   bash infra/linux/bundle.sh [out-dir] [--no-build]
# Needs JDK 21, Maven and Node 24 with `npm ci` done in apps/web and apps/mobile. The web and H5 are
# built with VITE_DINING=1 so the campus ordering entry shows (install.sh turns the service on).
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
OUT=${1:-$ROOT/.local/bundle}
NAME=${STARHUB_BUNDLE_NAME:-starhub-linux}
cd "$ROOT"
if [ "${2:-}" != --no-build ]; then
  mvn -B -ntp -q -f server/pom.xml -pl core,gateway,im,marketing -am package -DskipTests
  (cd apps/web && VITE_DINING=1 npm run build)
  (cd apps/mobile && VITE_DINING=1 npm run build:h5)
fi
B=$OUT/$NAME
rm -rf "$B" && mkdir -p "$B/jars" "$B/sql"
for m in core gateway im marketing; do cp "server/$m/target/$m-1.0-SNAPSHOT.jar" "$B/jars/"; done
cp -r apps/web/dist "$B/web"
cp -r apps/mobile/dist/build/h5 "$B/h5"
cp infra/*.sql "$B/sql/"
cp -r infra/linux "$B/linux"
cp README.md LICENSE "$B/"
tar -czf "$OUT/$NAME.tar.gz" -C "$OUT" "$NAME"
echo "bundle: $OUT/$NAME.tar.gz"
