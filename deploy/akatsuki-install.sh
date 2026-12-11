#!/usr/bin/env bash
# Akatsuki Reader Server installer for Ubuntu Server (x86-64).
#
#   curl -fsSL https://raw.githubusercontent.com/Amateur-God/Akatsuki-Reader-Server/akatsuki/deploy/akatsuki-install.sh | sudo bash
#
# Without a terminal (automation), pass the login: AKATSUKI_USER=admin AKATSUKI_PASSWORD=secret bash akatsuki-install.sh
#
# Installs Java and the libraries the server's browser (KCEF) and FlareSolverr need, downloads the latest
# Akatsuki server release, and runs it as the `akatsuki-server` systemd service on port 4567. The server
# downloads, runs and updates FlareSolverr by itself; a daily timer updates the server.
# Re-running the script is safe: it updates the server and keeps your data and settings.
set -euo pipefail

REPO="${AKATSUKI_REPO:-Amateur-God/Akatsuki-Reader-Server}"
INSTALL_DIR=/opt/akatsuki-server
DATA_DIR=/var/lib/akatsuki-server
CONF_DIR=/etc/akatsuki-server
SERVICE_USER=akatsuki
PORT="${AKATSUKI_PORT:-4567}"

if [[ $EUID -ne 0 ]]; then
  echo "Run this as root (sudo)." >&2
  exit 1
fi
if [[ "$(uname -m)" != "x86_64" ]]; then
  echo "Warning: FlareSolverr only ships x86-64 Linux builds. On $(uname -m) use deploy/docker-compose.yml instead." >&2
fi

echo "==> Installing packages"
export DEBIAN_FRONTEND=noninteractive
apt-get update -qq
apt-get install -y -qq --no-install-recommends \
  openjdk-21-jre-headless curl ca-certificates jq tar xvfb \
  libnss3 libatk1.0-0t64 libatk-bridge2.0-0t64 libcups2t64 libdrm2 libxkbcommon0 libxcomposite1 \
  libxdamage1 libxfixes3 libxrandr2 libgbm1 libpango-1.0-0 libcairo2 libasound2t64 libxshmfence1 \
  2>/dev/null || apt-get install -y -qq --no-install-recommends \
  openjdk-21-jre-headless curl ca-certificates jq tar xvfb \
  libnss3 libatk1.0-0 libatk-bridge2.0-0 libcups2 libdrm2 libxkbcommon0 libxcomposite1 \
  libxdamage1 libxfixes3 libxrandr2 libgbm1 libpango-1.0-0 libcairo2 libasound2 libxshmfence1

echo "==> Creating user and folders"
id -u "$SERVICE_USER" >/dev/null 2>&1 || useradd --system --home "$DATA_DIR" --shell /usr/sbin/nologin "$SERVICE_USER"
install -d -o "$SERVICE_USER" -g "$SERVICE_USER" "$DATA_DIR"
install -d "$INSTALL_DIR" "$CONF_DIR"

echo "==> Installing the updater"
install -m 0755 /dev/stdin /usr/local/bin/akatsuki-server-update <<'UPDATER'
#!/usr/bin/env bash
# Downloads the newest Akatsuki server release if it is not installed yet. Restarts the service after an update.
set -euo pipefail
REPO="${AKATSUKI_REPO:-Amateur-God/Akatsuki-Reader-Server}"
INSTALL_DIR=/opt/akatsuki-server
API="${AKATSUKI_GITHUB_API:-https://api.github.com}"
release_json="$(curl -fsSL "$API/repos/$REPO/releases/latest")" || {
  echo "Could not read the latest release of $REPO (no release yet, or GitHub rate limit)." >&2
  exit 1
}
tag="$(jq -r .tag_name <<<"$release_json")"
url="$(jq -r '.assets[] | select(.name | endswith(".jar")) | .browser_download_url' <<<"$release_json" | head -n1)"
if [[ -z "$url" || "$url" == "null" ]]; then
  echo "No server jar in release $tag" >&2
  exit 1
fi
if [[ -f "$INSTALL_DIR/VERSION" && "$(cat "$INSTALL_DIR/VERSION")" == "$tag" ]]; then
  echo "Akatsuki server $tag is up to date"
  exit 0
fi
echo "Installing Akatsuki server $tag"
tmp="$(mktemp)"
curl -fsSL "$url" -o "$tmp"
install -m 0644 "$tmp" "$INSTALL_DIR/akatsuki-server.jar.new"
rm -f "$tmp"
mv -f "$INSTALL_DIR/akatsuki-server.jar.new" "$INSTALL_DIR/akatsuki-server.jar"
echo "$tag" > "$INSTALL_DIR/VERSION"
if systemctl is-active --quiet akatsuki-server; then
  systemctl restart akatsuki-server
fi
UPDATER

/usr/local/bin/akatsuki-server-update

if [[ ! -f "$CONF_DIR/env" ]]; then
  echo "==> Login for the server (used by the app and the web UI)"
  # The values end up on the java command line, so they must be one word without quotes, backslashes or $.
  valid_login() { [[ -n "$1" && "$1" != *[[:space:]\"\'\\\$\`]* ]]; }
  AK_USER="${AKATSUKI_USER:-}"
  AK_PASS="${AKATSUKI_PASSWORD:-}"
  if [[ -z "$AK_PASS" ]]; then
    if ! { exec 3</dev/tty; } 2>/dev/null; then
      echo "No terminal to ask for a login. Re-run with AKATSUKI_USER=... AKATSUKI_PASSWORD=... set." >&2
      exit 1
    fi
    if [[ -z "$AK_USER" ]]; then
      read -r -p "Username [admin]: " AK_USER <&3 || true
    fi
    while true; do
      read -r -s -p "Password: " AK_PASS <&3 || true
      echo
      valid_login "$AK_PASS" && break
      echo "Use a non-empty password without spaces, quotes, backslashes or \$."
    done
    exec 3<&-
  fi
  AK_USER="${AK_USER:-admin}"
  if ! valid_login "$AK_USER" || ! valid_login "$AK_PASS"; then
    echo "The username and password must not contain spaces, quotes, backslashes or \$." >&2
    exit 1
  fi
  umask 077
  cat > "$CONF_DIR/env" <<EOF
# Settings passed to the server as Java system properties. Only root can read this file.
AKATSUKI_OPTS=-Dsuwayomi.tachidesk.config.server.ip=0.0.0.0 -Dsuwayomi.tachidesk.config.server.port=$PORT -Dsuwayomi.tachidesk.config.server.authMode=UI_LOGIN -Dsuwayomi.tachidesk.config.server.authUsername=$AK_USER -Dsuwayomi.tachidesk.config.server.authPassword=$AK_PASS -Dsuwayomi.tachidesk.config.server.systemTrayEnabled=false -Dsuwayomi.tachidesk.config.server.initialOpenInBrowserEnabled=false
EOF
fi

echo "==> Installing systemd units"
cat > /etc/systemd/system/akatsuki-server.service <<EOF
[Unit]
Description=Akatsuki Reader Server
After=network-online.target
Wants=network-online.target

[Service]
User=$SERVICE_USER
Group=$SERVICE_USER
EnvironmentFile=$CONF_DIR/env
WorkingDirectory=$DATA_DIR
# A virtual display for the server's browser and FlareSolverr's Chromium.
ExecStart=/usr/bin/xvfb-run -a -s "-screen 0 1280x1024x24" /usr/bin/java -Xmx1g -Djava.awt.headless=false \\
  -Dsuwayomi.tachidesk.config.server.rootDir=$DATA_DIR \$AKATSUKI_OPTS -jar $INSTALL_DIR/akatsuki-server.jar
Restart=always
RestartSec=10
KillMode=mixed
TimeoutStopSec=30

[Install]
WantedBy=multi-user.target
EOF

cat > /etc/systemd/system/akatsuki-server-update.service <<'EOF'
[Unit]
Description=Update the Akatsuki Reader Server
After=network-online.target
Wants=network-online.target

[Service]
Type=oneshot
ExecStart=/usr/local/bin/akatsuki-server-update
EOF

cat > /etc/systemd/system/akatsuki-server-update.timer <<'EOF'
[Unit]
Description=Daily update check for the Akatsuki Reader Server

[Timer]
OnCalendar=daily
RandomizedDelaySec=2h
Persistent=true

[Install]
WantedBy=timers.target
EOF

systemctl daemon-reload
systemctl enable --now akatsuki-server-update.timer
systemctl enable akatsuki-server
systemctl restart akatsuki-server

ip_addr="$(hostname -I 2>/dev/null | awk '{print $1}')"
echo
echo "Akatsuki Reader Server is starting on http://${ip_addr:-<server-ip>}:$PORT"
echo "In the app: Browse → Akatsuki Server → settings, enter that address and your login."
echo "Logs: journalctl -u akatsuki-server -f"
