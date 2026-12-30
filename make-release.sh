#!/bin/sh
# Builds what the installer downloads, with the admin UI built into the jar:
#   dist/scaleguard.jar          the whole server and admin UI in one file:  java -jar scaleguard.jar
#                                (install.sh / update.sh download this same file)
#   dist/scaleguard-agent.jar    the Java agent for application servers (agent/, docs/LOAD_REPORTING.md)
#   dist/scaleguard-proxy-agent-linux-*  the load agent for every other language (agent/proxy; needs Go to build)
#   dist/scaleguard-control-agent-{linux,darwin}-*  the agent that starts, stops and restarts applications on other machines (agent/control)
#   dist/*.sha256                their checksums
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

mvn -q -f agent/pom.xml clean package

rm -rf dist; mkdir -p dist
cp target/scaleguard-*-SNAPSHOT.jar dist/scaleguard.jar
cp agent/target/scaleguard-agent.jar dist/
if command -v go >/dev/null; then
  for arch in amd64 arm64; do
    (cd agent/proxy && CGO_ENABLED=0 GOOS=linux GOARCH=$arch go build -trimpath -ldflags='-s -w' -o ../../dist/scaleguard-proxy-agent-linux-$arch .)
    (cd agent/control && CGO_ENABLED=0 GOOS=linux GOARCH=$arch go build -trimpath -ldflags='-s -w' -o ../../dist/scaleguard-control-agent-linux-$arch .)
    (cd agent/control && CGO_ENABLED=0 GOOS=darwin GOARCH=$arch go build -trimpath -ldflags='-s -w' -o ../../dist/scaleguard-control-agent-darwin-$arch .)
  done
else
  echo "Go isn't installed: leaving out the load agent for other languages (agent/proxy) and the control agent (agent/control)" >&2
fi
(cd dist && for f in *; do { shasum -a 256 $f 2>/dev/null || sha256sum $f; } > $f.sha256; done)
ls -l dist; cat dist/*.sha256
if [ -n "${GH_TOKEN:-}" ]; then ./publish-release.sh "$@"; else echo "GH_TOKEN not set: built only. To publish: export GH_TOKEN=... && ./publish-release.sh"; fi
