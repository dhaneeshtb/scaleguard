#!/bin/sh
# ScaleGuard updater for macOS and Linux: replaces the program with the latest release and restarts it.
#
#   curl -fsSL https://scaleguard.dev/update.sh | sh
#   curl -fsSL https://raw.githubusercontent.com/dhaneeshtb/scaleguard/main/update.sh | sh      (the same file)
#   ./update.sh                   from a checkout: builds this checkout and installs it instead
#
# Settings, login and data in ~/.scaleguard are kept. It restarts ScaleGuard the way it runs now (background,
# systemd or launchd), and if the new version doesn't start it puts the previous one back.
# Options are passed to install.sh (e.g. --from-source); the install location is found from the `scaleguard` command.
# Environment: SCALEGUARD_URL (tarball location), SCALEGUARD_INSTALLER (install.sh location).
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

# ---- how it runs now, so it comes back the same way
OS="$(uname -s)"
UNIT_LINUX="$HOME/.config/systemd/user/scaleguard.service"
PLIST="$HOME/Library/LaunchAgents/io.scaleguard.plist"
# java processes running this installation's jar, however they were started (pid file or not)
jar_pids() { command -v pgrep >/dev/null 2>&1 && pgrep -f "$APP/scaleguard.jar" 2>/dev/null || true; }
MODE=stopped
if [ "$OS" = Linux ] && [ -f "$UNIT_LINUX" ] && systemctl --user is-active --quiet scaleguard 2>/dev/null; then MODE=systemd
elif [ "$OS" = Darwin ] && [ -f "$PLIST" ] && launchctl print "gui/$(id -u)/io.scaleguard" 2>/dev/null | grep -q "state = running"; then MODE=launchd
elif "$CMD" status >/dev/null 2>&1 || [ -n "$(jar_pids)" ]; then MODE=background
fi
[ "$MODE" = stopped ] && say "Updating ScaleGuard in $APP (not running: it stays stopped)" || say "Updating ScaleGuard in $APP (running: $MODE; it restarts after the update)"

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

# ---- restart, and roll back if the new version doesn't come up
restart() {
  case "$MODE" in
    systemd) systemctl --user restart scaleguard; sleep 5; systemctl --user is-active --quiet scaleguard ;;
    launchd) launchctl kickstart -k "gui/$(id -u)/io.scaleguard"; sleep 5; launchctl print "gui/$(id -u)/io.scaleguard" 2>/dev/null | grep -q "state = running" ;;
    background)
      "$CMD" stop >/dev/null 2>&1 || true
      # one started without the command (no pid file) still holds the ports: stop it too
      pids="$(jar_pids)"
      if [ -n "$pids" ]; then
        kill $pids 2>/dev/null || true
        for _ in 1 2 3 4 5 6 7 8 9 10; do [ -z "$(jar_pids)" ] && break; sleep 1; done
        pids="$(jar_pids)"; [ -z "$pids" ] || kill -9 $pids 2>/dev/null || true
      fi
      "$CMD" start ;;
    stopped) true ;;
  esac
}
if restart; then
  rm -rf "$PREFIX/app.prev"
  [ "$MODE" = stopped ] && say "Updated. ScaleGuard wasn't running; start it with: scaleguard start" || say "Updated and restarted"
else
  say "The new version didn't start; putting the previous one back (log: ~/.scaleguard/scaleguard.log)"
  rm -rf "$APP"; mv "$PREFIX/app.prev" "$APP"
  restart || true
  die "update rolled back"
fi
