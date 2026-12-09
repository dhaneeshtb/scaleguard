#!/bin/sh
# Builds what the installer downloads, with the admin UI built into the jar:
#   dist/scaleguard.jar          the whole server and admin UI in one file:  java -jar scaleguard.jar
#   dist/scaleguard.tar.gz       the same jar packaged for install.sh / update.sh
#   (+ a .sha256 for each)
# Usage: ./make-release.sh [--no-ui] [TAG]
#   --no-ui   build the server without the admin UI (it then serves /adminui from an adminui/ folder, if there is one)
# With GH_TOKEN set it then uploads them to that GitHub release (publish-release.sh), which is what
#   curl -fsSL https://raw.githubusercontent.com/dhaneeshtb/scaleguard/main/install.sh | sh   installs and update.sh updates.
set -eu
cd "$(dirname "$0")"
UI=yes
[ "${1:-}" = --no-ui ] && { UI=no; shift; }

if [ "$UI" = yes ]; then
  (cd admin-ui && { [ -d node_modules ] || npm ci --no-audit --no-fund; } && sh build.sh)
  mvn -q -DskipTests clean package
  unzip -l target/scaleguard-*-SNAPSHOT.jar | grep -q ' adminui/index.html' || { echo "the admin UI is missing from the jar" >&2; exit 1; }
  unzip -l target/scaleguard-*-SNAPSHOT.jar | grep -q ' adminui/static/js/main\.' || { echo "the admin UI's scripts are missing from the jar" >&2; exit 1; }
else
  mvn -q -DskipTests -Dui.dir=none clean package
fi

rm -rf dist; mkdir -p dist/pkg/scaleguard
cp target/scaleguard-*-SNAPSHOT.jar dist/scaleguard.jar
cp dist/scaleguard.jar dist/pkg/scaleguard/scaleguard.jar
tar czf dist/scaleguard.tar.gz -C dist/pkg scaleguard
rm -rf dist/pkg
for f in scaleguard.tar.gz scaleguard.jar; do
  (cd dist && { shasum -a 256 "$f" 2>/dev/null || sha256sum "$f"; } > "$f.sha256")
done
ls -l dist; cat dist/*.sha256
if [ -n "${GH_TOKEN:-}" ]; then ./publish-release.sh "$@"; else echo "GH_TOKEN not set: built only. To publish: export GH_TOKEN=... && ./publish-release.sh"; fi
