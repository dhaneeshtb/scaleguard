#!/bin/sh
# Build ScaleGuard from this checkout and run it for development.
#
#   ./dev.sh         build what is missing, then run on http://localhost:8080/adminui/
#   ./dev.sh --ui    rebuild the admin UI too (after changing admin-ui/)
#
# Settings, certificates and databases go to ./.dev-home, never to ~/.scaleguard, so a development run cannot
# touch a real installation. Delete .dev-home to start clean. DEV_PORT and DEV_HTTPS_PORT change the ports.
set -eu
cd "$(dirname "$0")"

need() { command -v "$1" >/dev/null 2>&1 || { echo "dev.sh: $1 is required ($2)" >&2; exit 1; }; }
[ -n "${JAVA_HOME:-}" ] && PATH="$JAVA_HOME/bin:$PATH"
need java "Java 25, for example from https://adoptium.net"
need mvn "https://maven.apache.org"
MAJOR=$(java -version 2>&1 | awk -F'[".]' '/version/ { print $2; exit }')
[ "${MAJOR:-0}" -ge 25 ] 2>/dev/null || { echo "dev.sh: Java 25 or newer is required, found ${MAJOR:-unknown}" >&2; exit 1; }

if [ "${1:-}" = "--ui" ] || [ ! -f adminui/index.html ]; then
  need npm "Node.js 20 or newer, https://nodejs.org"
  echo "Building the admin UI..."
  ( cd admin-ui && { [ -d node_modules ] || npm ci --no-audit --no-fund; } && GENERATE_SOURCEMAP=false sh build.sh )
fi

echo "Building the server..."
mvn -q -B package -DskipTests

mkdir -p .dev-home
[ -s .dev-home/admin-password ] || ( umask 077; od -An -N9 -tx1 /dev/urandom | tr -d ' \n' > .dev-home/admin-password )
PORT="${DEV_PORT:-8080}"
echo
echo "  Admin UI  http://localhost:$PORT/adminui/"
echo "  Sign in   admin / $(cat .dev-home/admin-password)"
echo "  Stop      Ctrl+C"
echo
export SCALEGUARD_ADMIN_USER=admin SCALEGUARD_ADMIN_PASSWORD="$(cat .dev-home/admin-password)"
exec java -Duser.home="$PWD/.dev-home" -Dport="$PORT" -Dsport="${DEV_HTTPS_PORT:-8443}" \
  -jar target/scaleguard-1.0-SNAPSHOT.jar
