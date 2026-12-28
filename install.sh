#!/bin/sh
# ScaleGuard installer for macOS and Linux (no Docker).
#
#   ./install.sh                  from a checkout: builds the jar and the admin UI, installs, starts
#   curl -fsSL https://scaleguard.dev/install.sh | sh
#                                 from anywhere: downloads the latest release (jar + admin UI) and installs it
#
# Options:  --prefix DIR   where the program goes        (default ~/.local/share/scaleguard)
#           --bin DIR      where the `scaleguard` command goes (default ~/.local/bin)
#           --port N --https-port N   (defaults 8080/8443; 80/443 when run as root)
#           --user NAME    admin user (default scaleguard)
#           --no-service   don't register it as a service. By default it is one, so it starts at boot and restarts if it
#                          stops: on Linux a systemd service (system-wide when run as root, else a user service),
#                          on macOS a launchd service. Without systemd it runs as a background process.
#           --no-start     install only
#           --from-source  build even when not run from a checkout (needs git, Maven, Java 25)
#           --uninstall [--purge]   remove it (--purge also deletes ~/.scaleguard: settings, login and data)
# Everything ScaleGuard keeps is in ~/.scaleguard (set SCALEGUARD_HOME to use <dir>/.scaleguard instead).
# Environment: SCALEGUARD_URL (scaleguard.jar location; an older .tar.gz package also works), SCALEGUARD_ADMIN_PASSWORD (otherwise asked, or generated).
set -eu

REPO="dhaneeshtb/scaleguard"
PREFIX="${SCALEGUARD_PREFIX:-$HOME/.local/share/scaleguard}"
BIN_DIR="${SCALEGUARD_BIN:-$HOME/.local/bin}"
# one folder for everything: the settings file (scaleguard.env), DuckDB cache + analytics, SQLite store, certificates, log, pid
HOME_DIR="${SCALEGUARD_HOME:-$HOME}"
DATA="$HOME_DIR/.scaleguard"
CONF_DIR="$DATA"
URL="${SCALEGUARD_URL:-https://github.com/$REPO/releases/latest/download/scaleguard.jar}"
ADMIN_USER="scaleguard"; HTTP_PORT=""; HTTPS_PORT=""; SERVICE=auto; START=yes; FROM_SOURCE=no; UNINSTALL=no; PURGE=no

say()  { printf '==> %s\n' "$*"; }
warn() { printf 'WARNING: %s\n' "$*" >&2; }
die()  { printf 'scaleguard install: %s\n' "$*" >&2; exit 1; }

while [ $# -gt 0 ]; do
  case "$1" in
    --prefix) PREFIX="$2"; shift ;;
    --bin) BIN_DIR="$2"; shift ;;
    --port) HTTP_PORT="$2"; shift ;;
    --https-port) HTTPS_PORT="$2"; shift ;;
    --user) ADMIN_USER="$2"; shift ;;
    --service) SERVICE=yes ;;
    --no-service) SERVICE=no ;;
    --no-start) START=no ;;
    --from-source) FROM_SOURCE=yes ;;
    --uninstall) UNINSTALL=yes ;;
    --purge) PURGE=yes ;;
    -h|--help) sed -n '2,19p' "$0" 2>/dev/null | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) die "unknown option $1 (try --help)" ;;
  esac
  shift
done

OS="$(uname -s)"
case "$OS" in Linux|Darwin) ;; *) die "this installer supports macOS and Linux (found $OS); on Windows or elsewhere use Docker: ./scaleguard-docker.sh" ;; esac
APP="$PREFIX/app"
SCRIPT_DIR="$(cd "$(dirname "$0")" 2>/dev/null && pwd || echo .)"
UNIT_USER="$HOME/.config/systemd/user/scaleguard.service"
UNIT_SYS="/etc/systemd/system/scaleguard.service"
PLIST_GUI="$HOME/Library/LaunchAgents/io.scaleguard.plist"
PLIST_SYS="/Library/LaunchDaemons/io.scaleguard.plist"
ROOT=no; [ "$(id -u)" = 0 ] && ROOT=yes

# which service manager can run it here: systemd-system, systemd-user, launchd-system, launchd-gui, or none
service_kind() {
  if [ "$OS" = Linux ]; then
    if ! [ -d /run/systemd/system ] || ! command -v systemctl >/dev/null 2>&1; then echo none
    elif [ "$ROOT" = yes ]; then echo systemd-system
    elif systemctl --user show-environment >/dev/null 2>&1; then echo systemd-user
    else echo none; fi
  elif [ "$ROOT" = yes ]; then echo launchd-system
  else echo launchd-gui; fi
}
# unregister any ScaleGuard service this user (or root) set up
remove_services() {
  if [ -f "$UNIT_USER" ]; then systemctl --user disable --now scaleguard >/dev/null 2>&1 || true; rm -f "$UNIT_USER"; systemctl --user daemon-reload >/dev/null 2>&1 || true; fi
  if [ "$ROOT" = yes ] && [ -f "$UNIT_SYS" ]; then systemctl disable --now scaleguard >/dev/null 2>&1 || true; rm -f "$UNIT_SYS"; systemctl daemon-reload >/dev/null 2>&1 || true; fi
  if [ -f "$PLIST_GUI" ]; then launchctl bootout "gui/$(id -u)/io.scaleguard" >/dev/null 2>&1 || true; rm -f "$PLIST_GUI"; fi
  if [ "$ROOT" = yes ] && [ -f "$PLIST_SYS" ]; then launchctl bootout system/io.scaleguard >/dev/null 2>&1 || true; rm -f "$PLIST_SYS"; fi
}

# ------------------------------------------------------------------------------------------------ uninstall
if [ "$UNINSTALL" = yes ]; then
  [ -x "$BIN_DIR/scaleguard" ] && "$BIN_DIR/scaleguard" stop 2>/dev/null || true
  remove_services
  rm -rf "$APP"; rmdir "$PREFIX" 2>/dev/null || true; rm -f "$BIN_DIR/scaleguard"
  if [ "$PURGE" = yes ]; then rm -rf "$DATA"; say "Removed ScaleGuard and everything in $DATA"; else say "Removed ScaleGuard (settings, login and data in $DATA are kept; add --purge to delete them)"; fi
  exit 0
fi

# ------------------------------------------------------------------------------------------------ java
java_major() { java -version 2>&1 | awk -F'[".]' '/version/ { print ($2 == "1") ? $3 : $2; exit }'; }
java_help() {
  echo "  macOS:          brew install openjdk@25        (then: sudo ln -sfn \$(brew --prefix openjdk@25)/libexec/openjdk.jdk /Library/Java/JavaVirtualMachines/openjdk-25.jdk)"
  echo "  Debian/Ubuntu:  sudo apt install openjdk-25-jre-headless"
  echo "  Fedora/RHEL:    sudo dnf install java-25-openjdk-headless"
  echo "  Anywhere:       https://adoptium.net"
}
JAVA_OK=yes
if ! command -v java >/dev/null 2>&1; then
  JAVA_OK=no; warn "Java was not found. ScaleGuard needs Java 25 or newer. Install it, for example:"; java_help >&2
elif [ "$(java_major)" -lt 25 ] 2>/dev/null; then
  JAVA_OK=no; warn "Java $(java_major) found, but ScaleGuard needs Java 25 or newer. Install a newer one, for example:"; java_help >&2
else
  say "Java $(java_major) found"
fi

# ------------------------------------------------------------------------------------------------ get the program
mkdir -p "$PREFIX" "$BIN_DIR" "$DATA"
sha256_of() { if command -v sha256sum >/dev/null 2>&1; then sha256sum "$1" | awk '{print $1}'; else shasum -a 256 "$1" | awk '{print $1}'; fi; }

build_from() {                      # $1 = checkout directory
  src="$1"
  command -v mvn >/dev/null 2>&1 || die "Maven is needed to build from source (https://maven.apache.org). Or install a release: curl -fsSL https://raw.githubusercontent.com/$REPO/main/install.sh | sh"
  [ "$JAVA_OK" = yes ] || die "building needs Java 25 (see above)"
  # the admin UI first: the jar build puts it inside the jar
  if [ -f "$src/adminui/index.html" ] && [ -z "$(find "$src/admin-ui/src" "$src/admin-ui/package.json" -newer "$src/adminui/index.html" -print -quit 2>/dev/null)" ]; then
    say "Admin UI is up to date"
  elif command -v npm >/dev/null 2>&1; then
    say "Building the admin UI"
    (cd "$src/admin-ui" && { [ -d node_modules ] || npm ci --no-audit --no-fund; } && sh build.sh) || warn "the admin UI build failed; the server works, /adminui will be missing"
  else
    warn "npm not found: the admin UI is not built (install Node.js 22 and re-run, or use a release)"
  fi
  jar="$(ls "$src"/target/scaleguard-*-SNAPSHOT.jar 2>/dev/null | head -n1 || true)"
  if [ -z "$jar" ] || [ -n "$(find "$src/src" "$src/pom.xml" "$src/adminui" -newer "$jar" -print -quit 2>/dev/null)" ]; then
    say "Building the jar (a few minutes the first time)"
    (cd "$src" && mvn -q -DskipTests package) || die "the Maven build failed"
    jar="$(ls "$src"/target/scaleguard-*-SNAPSHOT.jar | head -n1)"
  else
    say "Jar is up to date: $jar"
  fi
  rm -rf "$APP.new"; mkdir -p "$APP.new"
  cp "$jar" "$APP.new/scaleguard.jar"
  return 0                          # the admin UI is inside the jar
}

if [ "$FROM_SOURCE" = no ] && [ -f "$SCRIPT_DIR/pom.xml" ] && [ -d "$SCRIPT_DIR/src" ]; then
  say "Installing from this checkout ($SCRIPT_DIR)"
  build_from "$SCRIPT_DIR"
elif [ "$FROM_SOURCE" = yes ]; then
  command -v git >/dev/null 2>&1 || die "git is needed for --from-source"
  tmp="$(mktemp -d)"; say "Cloning $REPO"; git clone -q --depth 1 "https://github.com/$REPO.git" "$tmp/src" || die "clone failed"
  build_from "$tmp/src"
else
  command -v curl >/dev/null 2>&1 || die "curl is required"
  say "Downloading $URL"
  tmp="$(mktemp -d)"
  if [ -t 2 ]; then curl -fL --connect-timeout 15 --retry 3 --progress-bar "$URL" -o "$tmp/pkg" || fetch_failed=1
  else curl -fsSL --connect-timeout 15 --retry 3 "$URL" -o "$tmp/pkg" || fetch_failed=1; fi
  if [ "${fetch_failed:-0}" = 1 ]; then
    die "could not download a release. If none is published yet, install from source:  git clone https://github.com/$REPO.git && cd scaleguard && ./install.sh"
  fi
  if sum="$(curl -fsSL --connect-timeout 15 "$URL.sha256" 2>/dev/null)"; then
    [ "$(printf '%s' "$sum" | awk '{print $1}')" = "$(sha256_of "$tmp/pkg")" ] || die "checksum mismatch, nothing installed"
    say "Checksum OK"
  else
    warn "no checksum published; skipping verification"
  fi
  rm -rf "$APP.new"; mkdir -p "$APP.new"
  case "$URL" in
    *.tar.gz|*.tgz) tar xzf "$tmp/pkg" -C "$APP.new" --strip-components=1 || die "could not unpack the download" ;;
    *) mv "$tmp/pkg" "$APP.new/scaleguard.jar" ;;
  esac
  [ -f "$APP.new/scaleguard.jar" ] || die "the download does not contain scaleguard.jar"
fi
[ -x "$BIN_DIR/scaleguard" ] && "$BIN_DIR/scaleguard" stop >/dev/null 2>&1 || true      # stop the old version before replacing it
# older versions ran from the program folder and kept these there: move them to the data folder so they survive updates
# (a lost user.key means a new Let's Encrypt account on every update; a lost hostkey.ser a new SSH host key)
for f in user.key domain.key hostkey.ser postgres.properties; do
  [ -f "$APP/$f" ] && [ ! -f "$DATA/$f" ] && cp -p "$APP/$f" "$DATA/$f"
done
rm -rf "$APP.old"; [ -d "$APP" ] && mv "$APP" "$APP.old"
mv "$APP.new" "$APP"; rm -rf "$APP.old"
say "Installed to $APP"

# ------------------------------------------------------------------------------------------------ settings (kept across upgrades)
ENV_FILE="$CONF_DIR/scaleguard.env"
sq() { printf "'%s'" "$(printf '%s' "$1" | sed "s/'/'\\\\''/g")"; }     # single-quoted for the env file: any character is safe
getv() { [ -f "$ENV_FILE" ] && sed -n "s/^$1=//p" "$ENV_FILE" | tail -n1 || true; }
if [ ! -f "$ENV_FILE" ]; then
  pw="${SCALEGUARD_ADMIN_PASSWORD:-}"
  if [ -z "$pw" ] && [ -t 0 ]; then
    stty -echo 2>/dev/null || true; printf 'Choose an admin password (Enter to generate one): '; read -r pw || pw=""; stty echo 2>/dev/null || true; echo
  fi
  if [ -z "$pw" ]; then
    pw="$(dd if=/dev/urandom bs=512 count=1 2>/dev/null | LC_ALL=C tr -dc 'A-Za-z0-9' | cut -c1-24)"
    say "Generated an admin password: $pw   (saved in $ENV_FILE)"
  fi
  if [ "$(id -u)" = 0 ]; then def_http=80; def_https=443; else def_http=8080; def_https=8443; fi
  umask 077
  cat > "$ENV_FILE" <<EOF
# ScaleGuard settings, read by the \`scaleguard\` command. Change them and run: scaleguard restart
SCALEGUARD_ADMIN_USER=$ADMIN_USER
SCALEGUARD_ADMIN_PASSWORD=$(sq "$pw")
SCALEGUARD_HTTP_PORT=${HTTP_PORT:-$def_http}
SCALEGUARD_HTTPS_PORT=${HTTPS_PORT:-$def_https}
# The DuckDB cache (cache.duckdb) and analytics (analytics.duckdb), the SQLite store and certificates are in this same folder.
SCALEGUARD_CACHE_BACKEND=duckdb
# extra JVM flags, e.g. -Dscaleguard.http3=false
SCALEGUARD_EXTRA_OPTS=
EOF
  chmod 600 "$ENV_FILE"
else
  say "Keeping your settings in $ENV_FILE"
  [ -n "$HTTP_PORT" ] && sed "s/^SCALEGUARD_HTTP_PORT=.*/SCALEGUARD_HTTP_PORT=$HTTP_PORT/" "$ENV_FILE" > "$ENV_FILE.tmp" && cat "$ENV_FILE.tmp" > "$ENV_FILE" && rm -f "$ENV_FILE.tmp"
  [ -n "$HTTPS_PORT" ] && sed "s/^SCALEGUARD_HTTPS_PORT=.*/SCALEGUARD_HTTPS_PORT=$HTTPS_PORT/" "$ENV_FILE" > "$ENV_FILE.tmp" && cat "$ENV_FILE.tmp" > "$ENV_FILE" && rm -f "$ENV_FILE.tmp"
fi

# ------------------------------------------------------------------------------------------------ service: decide how it runs (the command below drives it)
SVC=none; UNIT=""; DOMAIN=""
if [ "$SERVICE" = no ]; then
  remove_services
else
  SVC="$(service_kind)"
  if [ "$SVC" = none ]; then
    [ "$SERVICE" = yes ] && die "--service: no systemd here (or no systemd user session; run as root for a system service)"
    warn "No systemd here (or no systemd user session), so ScaleGuard runs as a background process and won't start at boot. Run the installer as root for a system service."
  fi
fi
case "$SVC" in
  systemd-user) UNIT="$UNIT_USER" ;;
  systemd-system) UNIT="$UNIT_SYS" ;;
  launchd-gui) UNIT="$PLIST_GUI"; DOMAIN="gui/$(id -u)" ;;
  launchd-system) UNIT="$PLIST_SYS"; DOMAIN="system" ;;
esac

# ------------------------------------------------------------------------------------------------ the `scaleguard` command
cat > "$BIN_DIR/scaleguard" <<EOF
#!/bin/sh
# ScaleGuard control: scaleguard start | stop | restart | status | logs | run | password [reset [NEW]] | version
set -eu
APP="$APP"
ENV_FILE="$ENV_FILE"
SVC="$SVC"     # how it runs: systemd-system, systemd-user, launchd-system, launchd-gui, or none (a background process)
UNIT="$UNIT"
DOMAIN="$DOMAIN"
[ -f "\$ENV_FILE" ] || { echo "scaleguard: settings not found (\$ENV_FILE). Re-run the installer." >&2; exit 1; }
set -a; . "\$ENV_FILE"; set +a
HOME_DIR="$HOME_DIR"
DATA="$DATA"
PID="\$DATA/scaleguard.pid"; LOG="\$DATA/scaleguard.log"
mkdir -p "\$DATA"

pid_running() { [ -f "\$PID" ] && kill -0 "\$(cat "\$PID")" 2>/dev/null; }
is_running() {
  case "\$SVC" in
    systemd-system) systemctl is-active --quiet scaleguard ;;
    systemd-user) systemctl --user is-active --quiet scaleguard ;;
    launchd-*) launchctl print "\$DOMAIN/io.scaleguard" 2>/dev/null | grep -q "state = running" ;;
    *) pid_running ;;
  esac
}

java_cmd() {
  command -v java >/dev/null 2>&1 || { echo "scaleguard: Java 25 or newer is required but was not found (macOS: brew install openjdk@25, Debian/Ubuntu: sudo apt install openjdk-25-jre-headless, Fedora: sudo dnf install java-25-openjdk-headless, or https://adoptium.net)" >&2; exit 1; }
  export adminUser="\$SCALEGUARD_ADMIN_USER" adminPassword="\$SCALEGUARD_ADMIN_PASSWORD"
  cd "\$DATA"                                  # keys and certificates live in \$DATA; versions before 2.0.0 kept them in the working folder
  if [ "\${SCALEGUARD_CACHE_BACKEND:-duckdb}" = duckdb ]; then CACHE="-Dcache.backend=duckdb -Dduckdb.cache.path=\$DATA/cache.duckdb"; else CACHE="-Dcache.backend=memory"; fi
  # shellcheck disable=SC2086
  exec java \${SCALEGUARD_JAVA_OPTS:--XX:+UseParallelGC} -XX:InitialRAMPercentage=50 -XX:MaxRAMPercentage=50 \\
    -Dio.netty.buffer.checkAccessible=false -Dio.netty.buffer.checkBounds=false \\
    -Duser.home="\$HOME_DIR" -Dport="\$SCALEGUARD_HTTP_PORT" -Dsport="\$SCALEGUARD_HTTPS_PORT" \\
    \$CACHE \${SCALEGUARD_EXTRA_OPTS:-} -jar "\$APP/scaleguard.jar"
}

case "\${1:-status}" in
  run) java_cmd ;;                                  # foreground (used by the service)
  start)
    if is_running; then echo "ScaleGuard is already running"; exit 0; fi
    case "\$SVC" in
      systemd-system) systemctl start scaleguard ;;
      systemd-user) systemctl --user start scaleguard ;;
      launchd-*) launchctl bootstrap "\$DOMAIN" "\$UNIT" 2>/dev/null || launchctl kickstart "\$DOMAIN/io.scaleguard" ;;
      *) ( java_cmd >>"\$LOG" 2>&1 & echo \$! >"\$PID" ) ;;
    esac
    sleep 4
    if is_running; then
      how="PID \$(cat "\$PID" 2>/dev/null || true)"; [ "\$SVC" = none ] || how="\$SVC service"
      echo "ScaleGuard started (\$how). Admin UI: http://localhost:\$SCALEGUARD_HTTP_PORT/adminui/   Log: \$LOG"
    else
      echo "ScaleGuard did not start; last log lines:" >&2; tail -n 15 "\$LOG" >&2 || true; [ "\$SVC" = none ] && rm -f "\$PID"; exit 1
    fi ;;
  stop)
    case "\$SVC" in
      systemd-system) systemctl stop scaleguard 2>/dev/null || true ;;
      systemd-user) systemctl --user stop scaleguard 2>/dev/null || true ;;
      launchd-*) launchctl bootout "\$DOMAIN/io.scaleguard" 2>/dev/null || true; for _ in 1 2 3 4 5 6 7 8 9 10; do is_running || break; sleep 1; done ;;
    esac
    if pid_running; then kill "\$(cat "\$PID")"; for _ in 1 2 3 4 5 6 7 8 9 10; do pid_running || break; sleep 1; done; pid_running && kill -9 "\$(cat "\$PID")" || true; fi
    rm -f "\$PID"; echo "ScaleGuard stopped" ;;
  restart) "\$0" stop; "\$0" start ;;
  status)
    how="PID \$(cat "\$PID" 2>/dev/null || true)"; [ "\$SVC" = none ] || how="\$SVC service"
    if is_running; then echo "ScaleGuard is running (\$how), http://localhost:\$SCALEGUARD_HTTP_PORT/adminui/"; else echo "ScaleGuard is not running"; exit 3; fi ;;
  logs) tail -n 100 -f "\$LOG" ;;
  password)
    if [ "\${2:-}" != reset ]; then printf 'user: %s\npassword: %s\n' "\$SCALEGUARD_ADMIN_USER" "\$SCALEGUARD_ADMIN_PASSWORD"; exit 0; fi
    # scaleguard password reset [NEW]: asks (hidden) when NEW isn't given; Enter generates one
    new="\${3:-}"; gen=no
    if [ -z "\$new" ] && [ -t 0 ]; then
      stty -echo 2>/dev/null || true; printf 'New admin password (Enter to generate one): '; read -r new || new=""; stty echo 2>/dev/null || true; echo
    fi
    if [ -z "\$new" ]; then new="\$(dd if=/dev/urandom bs=512 count=1 2>/dev/null | LC_ALL=C tr -dc 'A-Za-z0-9' | cut -c1-24)"; gen=yes; fi
    umask 077
    # single-quoted in the file, so any character is safe when the file is read back
    NEWPW="\$new" awk 'BEGIN { q = sprintf("%c", 39); v = ENVIRON["NEWPW"]; out = ""
        for (i = 1; i <= length(v); i++) { c = substr(v, i, 1); out = out (c == q ? q "\\\\" q q : c) }
        line = "SCALEGUARD_ADMIN_PASSWORD=" q out q }
      /^SCALEGUARD_ADMIN_PASSWORD=/ { print line; done = 1; next } { print } END { if (!done) print line }' "\$ENV_FILE" > "\$ENV_FILE.tmp"
    cat "\$ENV_FILE.tmp" > "\$ENV_FILE"; rm -f "\$ENV_FILE.tmp"
    if [ "\$gen" = yes ]; then printf 'New admin password for %s: %s\n' "\$SCALEGUARD_ADMIN_USER" "\$new"; else echo "Admin password changed for \$SCALEGUARD_ADMIN_USER"; fi
    if is_running; then echo "Restarting so it takes effect (everyone signed in must sign in again)"; "\$0" restart; else echo "It takes effect when ScaleGuard starts"; fi ;;
  version) ls -l "\$APP/scaleguard.jar" ;;
  *) echo "usage: scaleguard start|stop|restart|status|logs|run|password [reset [NEW]]|version" >&2; exit 2 ;;
esac
EOF
chmod +x "$BIN_DIR/scaleguard"

# ------------------------------------------------------------------------------------------------ register the service (starts at boot/login, restarted if it stops)
LOG_FILE="$DATA/scaleguard.log"
case "$SVC" in
  systemd-*)
    if [ "$SVC" = systemd-system ]; then want=multi-user.target; limits="LimitNOFILE=1048576"; sysd="systemctl"
    else want=default.target; limits=""; sysd="systemctl --user"; fi
    mkdir -p "$(dirname "$UNIT")"
    cat > "$UNIT" <<EOF
[Unit]
Description=ScaleGuard
After=network-online.target
Wants=network-online.target

[Service]
ExecStart=/bin/sh -c 'exec "$BIN_DIR/scaleguard" run >>"$LOG_FILE" 2>&1'
Restart=on-failure
RestartSec=5
# java exits 143 on SIGTERM: a normal stop, not a failure
SuccessExitStatus=143
$limits

[Install]
WantedBy=$want
EOF
    $sysd daemon-reload && $sysd enable scaleguard >/dev/null 2>&1 || die "could not register the systemd service ($UNIT)"
    if [ "$SVC" = systemd-system ]; then say "Registered the systemd service scaleguard: starts at boot"
    elif loginctl enable-linger "$(id -un)" >/dev/null 2>&1; then say "Registered the systemd user service scaleguard: starts at boot"
    else say "Registered the systemd user service scaleguard: starts when you log in"; warn "To start it at boot without logging in: sudo loginctl enable-linger $(id -un)"; fi ;;
  launchd-*)
    mkdir -p "$(dirname "$UNIT")"
    cat > "$UNIT" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
  <key>Label</key><string>io.scaleguard</string>
  <key>ProgramArguments</key><array><string>$BIN_DIR/scaleguard</string><string>run</string></array>
  <key>RunAtLoad</key><true/><key>KeepAlive</key><true/>
  <key>StandardOutPath</key><string>$LOG_FILE</string>
  <key>StandardErrorPath</key><string>$LOG_FILE</string>
</dict></plist>
EOF
    [ "$SVC" = launchd-system ] && say "Registered the launchd service io.scaleguard: starts at boot" || say "Registered the launchd service io.scaleguard: starts when you log in" ;;
esac

# ------------------------------------------------------------------------------------------------ start and summarise
# restart so the new version (and service definition) is what runs
if [ "$START" = yes ] && [ "$JAVA_OK" = yes ]; then "$BIN_DIR/scaleguard" stop >/dev/null 2>&1 || true; "$BIN_DIR/scaleguard" start || true; fi
case ":$PATH:" in *":$BIN_DIR:"*) ;; *) warn "$BIN_DIR is not on your PATH. Add it:  export PATH=\"$BIN_DIR:\$PATH\"" ;; esac
port="$(getv SCALEGUARD_HTTP_PORT)"
echo
say "ScaleGuard is installed"
echo "    Admin UI : http://localhost:${port:-8080}/adminui/"
echo "    Login    : $(getv SCALEGUARD_ADMIN_USER) / (scaleguard password)"
echo "    Control  : scaleguard start | stop | restart | status | logs | password | password reset"
case "$SVC" in none) echo "    Service  : none (background process; scaleguard start after a reboot)" ;; *) echo "    Service  : $SVC ($UNIT)" ;; esac
echo "    Folder   : $DATA   (settings in scaleguard.env, DuckDB cache.duckdb + analytics.duckdb, SQLite, certificates)"
[ "$JAVA_OK" = yes ] || echo "    Install Java 25 (see above), then run: scaleguard start"
if [ "${port:-8080}" -ge 1024 ] 2>/dev/null; then echo "    Ports    : using ${port:-8080}; ports below 1024 need root (re-run with sudo, or put a port-forward / --port 80 under sudo)"; fi
