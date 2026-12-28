#!/bin/sh
# ScaleGuard updater for macOS and Linux: replaces the program with the latest release and restarts it.
#
#   curl -fsSL https://scaleguard.dev/update.sh | sh
#   curl -fsSL https://raw.githubusercontent.com/dhaneeshtb/scaleguard/main/update.sh | sh      (the same file)
#   ./update.sh                   from a checkout: builds this checkout and installs it instead
#
# Settings, login and data in ~/.scaleguard are kept. Like install.sh it registers ScaleGuard as a service (systemd on
# Linux, launchd on macOS; --no-service to skip). If it was running it is restarted on the new version, and if that
# doesn't start the previous version is put back; if it was stopped it stays stopped.
# Options are passed to install.sh (e.g. --from-source); the install location is found from the `scaleguard` command.
# Environment: SCALEGUARD_URL (scaleguard.jar location), SCALEGUARD_INSTALLER (install.sh location).
set -eu

REPO="dhaneeshtb/scaleguard"
INSTALLER="${SCALEGUARD_INSTALLER:-https://raw.githubusercontent.com/$REPO/main/install.sh}"

say()  { printf '==> %s\n' "$*"; }
die()  { printf 'scaleguard update: %s\n' "$*" >&2; exit 1; }

# ---- find the installation: the `scaleguard` command knows where the program is
BIN_DIR="${SCALEGUARD_BIN:-$HOME/.local/bin}"
CMD="$BIN_DIR/scaleguard"
[ -x "$CMD" ] || CMD="$(command -v scaleguard 2>/dev/null || true)"
[ -n "$CMD" ] && [ -x "$CMD" ] || die "ScaleGuard is not installed here. Install it:  curl -fsSL https://raw.githubusercontent.com/$REPO/main/install.sh | sh"
APP="$(sed -n 's/^APP="\(.*\)"$/\1/p' "$CMD" | head -n1)"
[ -n "$APP" ] && [ -f "$APP/scaleguard.jar" ] || die "can't find the installed program from $CMD; re-run install.sh"
PREFIX="$(dirname "$APP")"; BIN_DIR="$(dirname "$CMD")"
# the same settings folder it was installed with, so install.sh keeps them instead of starting fresh
HOME_DIR="$(sed -n 's/^HOME_DIR="\(.*\)"$/\1/p' "$CMD" | head -n1)"
[ -n "$HOME_DIR" ] && export SCALEGUARD_HOME="$HOME_DIR"

# ---- is it running now (as a service, from the scaleguard command, or a java process started by hand)?
OS="$(uname -s)"
jar_pids() { command -v pgrep >/dev/null 2>&1 && pgrep -f "$APP/scaleguard.jar" 2>/dev/null || true; }
RUNNING=no
if "$CMD" status >/dev/null 2>&1 || [ -n "$(jar_pids)" ]; then RUNNING=yes
elif [ "$OS" = Linux ] && command -v systemctl >/dev/null 2>&1 && { systemctl is-active --quiet scaleguard 2>/dev/null || systemctl --user is-active --quiet scaleguard 2>/dev/null; }; then RUNNING=yes
elif [ "$OS" = Darwin ] && { launchctl print "gui/$(id -u)/io.scaleguard" 2>/dev/null || launchctl print system/io.scaleguard 2>/dev/null; } | grep -q "state = running"; then RUNNING=yes
fi
[ "$RUNNING" = yes ] && say "Updating ScaleGuard in $APP (running: it restarts on the new version)" || say "Updating ScaleGuard in $APP (not running: it stays stopped)"

# ---- keep the current version until the new one is up
rm -rf "$PREFIX/app.prev"; cp -R "$APP" "$PREFIX/app.prev"

# ---- install the new version (install.sh keeps scaleguard.env and everything in ~/.scaleguard)
failed() {
  [ -f "$APP/scaleguard.jar" ] || { rm -rf "$APP"; mv "$PREFIX/app.prev" "$APP"; }
  rm -rf "$PREFIX/app.prev"; die "install failed; the previous version is still in place"
}
SCRIPT_DIR="$(cd "$(dirname "$0")" 2>/dev/null && pwd || echo .)"
if [ -f "$SCRIPT_DIR/install.sh" ] && [ -f "$SCRIPT_DIR/pom.xml" ]; then
  sh "$SCRIPT_DIR/install.sh" --prefix "$PREFIX" --bin "$BIN_DIR" --no-start "$@" || failed
else
  command -v curl >/dev/null 2>&1 || die "curl is required"
  tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
  curl -fsSL --connect-timeout 15 --retry 3 "$INSTALLER" -o "$tmp/install.sh" || die "could not download $INSTALLER"
  (cd "$tmp" && sh ./install.sh --prefix "$PREFIX" --bin "$BIN_DIR" --no-start "$@") || failed
fi

# ---- restart (the new scaleguard command drives the service), and roll back if the new version doesn't come up
restart() {
  [ "$RUNNING" = yes ] || return 0
  "$CMD" stop >/dev/null 2>&1 || true
  # one started by hand (no pid file, no service) still holds the ports: stop it too
  pids="$(jar_pids)"
  if [ -n "$pids" ]; then
    kill $pids 2>/dev/null || true
    for _ in 1 2 3 4 5 6 7 8 9 10; do [ -z "$(jar_pids)" ] && break; sleep 1; done
    pids="$(jar_pids)"; [ -z "$pids" ] || kill -9 $pids 2>/dev/null || true
  fi
  "$CMD" start
}
if restart; then
  rm -rf "$PREFIX/app.prev"
  [ "$RUNNING" = yes ] && say "Updated and restarted" || say "Updated. ScaleGuard wasn't running; start it with: scaleguard start"
else
  say "The new version didn't start; putting the previous one back (log: ~/.scaleguard/scaleguard.log)"
  rm -rf "$APP"; mv "$PREFIX/app.prev" "$APP"
  restart || true
  die "update rolled back"
fi
