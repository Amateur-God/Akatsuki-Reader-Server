#!/usr/bin/env bash
# Akatsuki Reader Server installer for Ubuntu Server (x86-64).
#
#   curl -fsSL https://raw.githubusercontent.com/Amateur-God/Akatsuki-Reader-Server/akatsuki/deploy/akatsuki-install.sh | sudo bash
#
# Without a terminal (automation), pass the login: AKATSUKI_USER=admin AKATSUKI_PASSWORD=secret bash akatsuki-install.sh
#
# The server runs as a system user and group you choose when installing (default akatsuki:akatsuki). Pick a
# group that can write to your media folders (for example `media`) so downloads can go there. Without a
# terminal, pass them as AKATSUKI_SERVICE_USER=... AKATSUKI_SERVICE_GROUP=... Re-runs keep the earlier choice
# unless these are set.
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
INSTALL_CONF="$CONF_DIR/install.conf"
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

# A terminal to ask questions on, also when the script itself is piped into bash. None in automation.
HAVE_TTY=false
if { exec 3</dev/tty; } 2>/dev/null; then HAVE_TTY=true; fi

valid_name() { [[ "$1" =~ ^[a-z_][a-z0-9_-]{0,31}$ ]]; }

echo "==> Service user and group"
install -d "$INSTALL_DIR" "$CONF_DIR"
PREV_USER="" PREV_GROUP=""
if [[ -f "$INSTALL_CONF" ]]; then
  PREV_USER="$(sed -n 's/^SERVICE_USER=//p' "$INSTALL_CONF")"
  PREV_GROUP="$(sed -n 's/^SERVICE_GROUP=//p' "$INSTALL_CONF")"
fi
SERVICE_USER="${AKATSUKI_SERVICE_USER:-}"
SERVICE_GROUP="${AKATSUKI_SERVICE_GROUP:-}"
if [[ -z "$SERVICE_USER" && -n "$PREV_USER" ]]; then
  SERVICE_USER="$PREV_USER"
  SERVICE_GROUP="${SERVICE_GROUP:-$PREV_GROUP}"
  echo "Keeping $SERVICE_USER:$SERVICE_GROUP (set AKATSUKI_SERVICE_USER / AKATSUKI_SERVICE_GROUP to change it)"
fi
if [[ -z "$SERVICE_USER" ]] && $HAVE_TTY; then
  echo "The server runs as this user. It is created if it does not exist."
  while true; do
    read -r -p "Service user [akatsuki]: " SERVICE_USER <&3 || true
    SERVICE_USER="${SERVICE_USER:-akatsuki}"
    valid_name "$SERVICE_USER" && break
    echo "Use a Linux user name: lowercase letters, digits, - and _, starting with a letter or _."
  done
fi
SERVICE_USER="${SERVICE_USER:-akatsuki}"
if [[ -z "$SERVICE_GROUP" ]] && $HAVE_TTY; then
  echo "Downloads and other files the server creates belong to this group. Choose one that can write to"
  echo "where you want downloads to go (for example the group that owns your media folders)."
  default_group="$SERVICE_USER"
  if id -u "$SERVICE_USER" >/dev/null 2>&1; then default_group="$(id -gn "$SERVICE_USER")"; fi
  while true; do
    read -r -p "Service group [$default_group]: " SERVICE_GROUP <&3 || true
    SERVICE_GROUP="${SERVICE_GROUP:-$default_group}"
    valid_name "$SERVICE_GROUP" && break
    echo "Use a Linux group name: lowercase letters, digits, - and _, starting with a letter or _."
  done
fi
SERVICE_GROUP="${SERVICE_GROUP:-$SERVICE_USER}"
if ! valid_name "$SERVICE_USER" || ! valid_name "$SERVICE_GROUP"; then
  echo "Invalid service user or group name: $SERVICE_USER:$SERVICE_GROUP" >&2
  exit 1
fi
if [[ "$SERVICE_USER" == root ]]; then
  echo "Refusing to run the server as root; choose another user." >&2
  exit 1
fi

echo "==> Creating user and folders"
getent group "$SERVICE_GROUP" >/dev/null || groupadd --system "$SERVICE_GROUP"
if id -u "$SERVICE_USER" >/dev/null 2>&1; then
  # An existing user keeps its own groups and also joins the service group.
  [[ "$(id -gn "$SERVICE_USER")" == "$SERVICE_GROUP" ]] || usermod -aG "$SERVICE_GROUP" "$SERVICE_USER"
else
  useradd --system --home "$DATA_DIR" --shell /usr/sbin/nologin --gid "$SERVICE_GROUP" "$SERVICE_USER"
fi
if [[ -d "$DATA_DIR" && "$(stat -c %U:%G "$DATA_DIR")" != "$SERVICE_USER:$SERVICE_GROUP" ]]; then
  echo "Giving $DATA_DIR to $SERVICE_USER:$SERVICE_GROUP"
  chown -R "$SERVICE_USER:$SERVICE_GROUP" "$DATA_DIR"
fi
install -d -o "$SERVICE_USER" -g "$SERVICE_GROUP" "$DATA_DIR"
printf 'SERVICE_USER=%s\nSERVICE_GROUP=%s\n' "$SERVICE_USER" "$SERVICE_GROUP" > "$INSTALL_CONF"

echo "==> Installing the updater"
install -m 0755 /dev/stdin /usr/local/bin/akatsuki-server-update <<'UPDATER'
#!/usr/bin/env bash
# Downloads the newest Akatsuki server release if it is not installed yet, keeps this updater and the service file
# in step with that release, and restarts the service when anything changed.
#
# The service file: changes made with `systemctl edit akatsuki-server` live in a drop-in
# (/etc/systemd/system/akatsuki-server.service.d/) and are never touched. A service file changed in place
# (`systemctl edit --full`, or by hand) is left alone; AKATSUKI_REPLACE_UNIT=1 replaces it anyway.
set -euo pipefail
REPO="${AKATSUKI_REPO:-Amateur-God/Akatsuki-Reader-Server}"
INSTALL_DIR=/opt/akatsuki-server
DATA_DIR=/var/lib/akatsuki-server
CONF_DIR=/etc/akatsuki-server
UNIT=/etc/systemd/system/akatsuki-server.service
# A copy of the service file this updater last wrote, to tell it from one changed since.
UNIT_WRITTEN="$INSTALL_DIR/akatsuki-server.service.written"
API="${AKATSUKI_GITHUB_API:-https://api.github.com}"
RAW="${AKATSUKI_GITHUB_RAW:-https://raw.githubusercontent.com}"
SELF="$(readlink -f "${BASH_SOURCE[0]}")"
# An update asked for from the WebUI (see akatsuki-server-update.path): taken now, so it never repeats.
rm -f "$DATA_DIR/akatsuki-update-requested"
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

# 1. This updater, as of the release: a newer one takes over, once per run.
if [[ -z "${AKATSUKI_UPDATER_REFRESHED:-}" ]]; then
  if installer="$(curl -fsSL "$RAW/$REPO/$tag/deploy/akatsuki-install.sh")"; then
    latest="$(awk -v q="'" '$0 ~ ("<<" q "UPDATER" q "$") { f = 1; next } /^UPDATER$/ { f = 0 } f' <<<"$installer")"
    if [[ "$latest" == '#!/usr/bin/env bash'* ]] && bash -n <(printf '%s\n' "$latest") && [[ "$latest" != "$(cat "$SELF")" ]]; then
      echo "Updating the updater to $tag"
      printf '%s\n' "$latest" | install -m 0755 /dev/stdin "$SELF.new"
      mv -f "$SELF.new" "$SELF"
      AKATSUKI_UPDATER_REFRESHED=1 exec "$SELF" "$@"
    fi
  else
    echo "Could not read the installer of $tag; keeping this updater" >&2
  fi
fi

# 2. The service file.
SERVICE_USER="$(sed -n 's/^SERVICE_USER=//p' "$CONF_DIR/install.conf" 2>/dev/null || true)"
SERVICE_GROUP="$(sed -n 's/^SERVICE_GROUP=//p' "$CONF_DIR/install.conf" 2>/dev/null || true)"
SERVICE_USER="${SERVICE_USER:-akatsuki}"
SERVICE_GROUP="${SERVICE_GROUP:-$SERVICE_USER}"
unit() {
  cat <<UNIT
[Unit]
Description=Akatsuki Reader Server
After=network-online.target
Wants=network-online.target

[Service]
User=$SERVICE_USER
Group=$SERVICE_GROUP
# Files the server creates stay writable for the group (shared media folders).
UMask=0002
# A /tmp of its own, so temp files left by an earlier service user can't block downloads.
PrivateTmp=true
EnvironmentFile=$CONF_DIR/env
WorkingDirectory=$DATA_DIR
# A virtual display for the server's browser and FlareSolverr's Chromium.
# Memory: up to 40% of the machine's RAM (a fixed 1 GB was too little for a big library and the server spent its
# time collecting garbage). An -Xmx in AKATSUKI_OPTS in $CONF_DIR/env overrides it.
ExecStart=/usr/bin/xvfb-run -a -s "-screen 0 1280x1024x24" /usr/bin/java -XX:MaxRAMPercentage=40 -Djava.awt.headless=false \\
  -Dsuwayomi.tachidesk.config.server.rootDir=$DATA_DIR \$AKATSUKI_OPTS -jar $INSTALL_DIR/akatsuki-server.jar
Restart=always
RestartSec=10
KillMode=mixed
TimeoutStopSec=30

[Install]
WantedBy=multi-user.target
UNIT
}
# The file the installer wrote before the updater looked after it, to recognise one nobody has changed.
installer_unit() {
  cat <<UNIT
[Unit]
Description=Akatsuki Reader Server
After=network-online.target
Wants=network-online.target

[Service]
User=$SERVICE_USER
Group=$SERVICE_GROUP
# Files the server creates stay writable for the group (shared media folders).
UMask=0002
# A /tmp of its own, so temp files left by an earlier service user can't block downloads.
PrivateTmp=true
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
UNIT
}
unit_changed=false
wanted="$(unit)"
if [[ -f "$UNIT_WRITTEN" ]]; then written="$(cat "$UNIT_WRITTEN")"; else written="$(installer_unit)"; fi
if [[ ! -f "$UNIT" ]] || [[ "$(cat "$UNIT")" != "$wanted" ]]; then
  if [[ ! -f "$UNIT" || "${AKATSUKI_REPLACE_UNIT:-}" == 1 || "$(cat "$UNIT")" == "$written" ]]; then
    echo "Updating the service file"
    printf '%s\n' "$wanted" >"$UNIT"
    unit_changed=true
  elif [[ "$wanted" != "$written" ]]; then
    # changed in place, and this release brings a new service file: say so, and keep the file
    echo "Not replacing $UNIT: it was changed in place (systemctl edit --full, or by hand)." >&2
    echo "Keep your changes in a drop-in instead (sudo systemctl edit akatsuki-server), then run" >&2
    echo "sudo AKATSUKI_REPLACE_UNIT=1 akatsuki-server-update to take the new service file." >&2
  fi
fi
if [[ -f "$UNIT" && "$(cat "$UNIT")" == "$wanted" ]]; then
  printf '%s\n' "$wanted" >"$UNIT_WRITTEN"
fi
if $unit_changed; then systemctl daemon-reload; fi

# 3. The server.
server_changed=false
if [[ -f "$INSTALL_DIR/VERSION" && "$(cat "$INSTALL_DIR/VERSION")" == "$tag" ]]; then
  echo "Akatsuki server $tag is up to date"
else
  echo "Installing Akatsuki server $tag"
  tmp="$(mktemp)"
  curl -fsSL "$url" -o "$tmp"
  install -m 0644 "$tmp" "$INSTALL_DIR/akatsuki-server.jar.new"
  rm -f "$tmp"
  mv -f "$INSTALL_DIR/akatsuki-server.jar.new" "$INSTALL_DIR/akatsuki-server.jar"
  echo "$tag" > "$INSTALL_DIR/VERSION"
  server_changed=true
fi
if { $server_changed || $unit_changed; } && systemctl is-active --quiet akatsuki-server; then
  systemctl restart akatsuki-server
fi
UPDATER

/usr/local/bin/akatsuki-server-update

# Server settings (address, port, login) live in the server's own config file, readable only by the service user,
# where the WebUI's settings also go. /etc/akatsuki-server/env only holds optional overrides.
SERVER_CONF="$DATA_DIR/server.conf"
ENV_FILE="$CONF_DIR/env"
FIRST_INSTALL=true
[[ -f "$ENV_FILE" ]] && FIRST_INSTALL=false

# Sets server.<key> in server.conf, replacing any earlier line for it. $3=raw writes the value unquoted.
conf_set() {
  local key="$1" value="$2" line
  if [[ "${3:-}" == raw ]]; then
    line="server.$key = $value"
  else
    value="${value//\\/\\\\}"
    value="${value//\"/\\\"}"
    line="server.$key = \"$value\""
  fi
  touch "$SERVER_CONF"
  sed -i "/^[[:space:]]*server\.$key[[:space:]]*[=:]/d" "$SERVER_CONF"
  printf '%s\n' "$line" >> "$SERVER_CONF"
}

write_env() {
  umask 077
  local opts="${1:-}" extra="${2:-}"
  {
    echo "# Optional overrides for the server; its settings live in $SERVER_CONF and the WebUI."
    echo "# Extra Java options:"
    echo "AKATSUKI_OPTS=$opts"
    [[ -n "$extra" ]] && printf '%s\n' "$extra"
  } > "$ENV_FILE"
  umask 022
}

if ! $FIRST_INSTALL && grep -q '^AKATSUKI_OPTS=.*-Dsuwayomi\.tachidesk\.config\.server\.' "$ENV_FILE"; then
  echo "==> Moving server settings from $ENV_FILE to $SERVER_CONF"
  cp -p "$ENV_FILE" "$ENV_FILE.bak"
  opts="$(sed -n 's/^AKATSUKI_OPTS=//p' "$ENV_FILE" | tail -1)"
  # systemd strips one pair of quotes around a value
  if [[ "$opts" =~ ^\"(.*)\"$ || "$opts" =~ ^\'(.*)\'$ ]]; then opts="${BASH_REMATCH[1]}"; fi
  keep=()
  set -f
  for opt in $opts; do
    if [[ "$opt" =~ ^-Dsuwayomi\.tachidesk\.config\.server\.([A-Za-z0-9.]+)=(.*)$ ]]; then
      key="${BASH_REMATCH[1]}" value="${BASH_REMATCH[2]}"
      case "$key" in
        rootDir) ;; # set by the service itself
        *)
          if [[ "$value" =~ ^(true|false|[0-9]+)$ ]]; then conf_set "$key" "$value" raw; else conf_set "$key" "$value"; fi
          ;;
      esac
    else
      keep+=("$opt")
    fi
  done
  set +f
  # other lines, once each (the last value wins, as it did before)
  extra="$({ grep -v '^AKATSUKI_OPTS=\|^#\|^[[:space:]]*$' "$ENV_FILE" || true; } | awk -F= '{last[$1]=$0; if (!($1 in seen)) {seen[$1]=1; order[++n]=$1}} END {for (i=1;i<=n;i++) print last[order[i]]}' || true)"
  write_env "${keep[*]:-}" "$extra"
  echo "The old file is kept as $ENV_FILE.bak; delete it once the server starts fine."
fi

if $FIRST_INSTALL; then
  echo "==> Login for the server (used by the app and the web UI)"
  AK_USER="${AKATSUKI_USER:-}"
  AK_PASS="${AKATSUKI_PASSWORD:-}"
  if [[ -z "$AK_PASS" ]]; then
    if ! $HAVE_TTY; then
      echo "No terminal to ask for a login. Re-run with AKATSUKI_USER=... AKATSUKI_PASSWORD=... set." >&2
      exit 1
    fi
    if [[ -z "$AK_USER" ]]; then
      read -r -p "Username [admin]: " AK_USER <&3 || true
    fi
    while true; do
      read -r -s -p "Password: " AK_PASS <&3 || true
      echo
      [[ -n "$AK_PASS" ]] && break
      echo "The password can't be empty."
    done
  fi
  AK_USER="${AK_USER:-admin}"
  conf_set ip "0.0.0.0"
  conf_set port "$PORT" raw
  conf_set authMode UI_LOGIN
  conf_set authUsername "$AK_USER"
  conf_set authPassword "$AK_PASS"
  conf_set systemTrayEnabled false raw
  conf_set initialOpenInBrowserEnabled false raw
  write_env ""
fi
if [[ -f "$SERVER_CONF" ]]; then
  chown "$SERVICE_USER:$SERVICE_GROUP" "$SERVER_CONF"
  chmod 0600 "$SERVER_CONF"
fi

echo "==> Installing systemd units"
# akatsuki-server.service itself is written by the updater (run above), which keeps it in step with releases.

cat > /etc/systemd/system/akatsuki-server-update.service <<'EOF'
[Unit]
Description=Update the Akatsuki Reader Server
After=network-online.target
Wants=network-online.target

[Service]
Type=oneshot
ExecStart=/usr/local/bin/akatsuki-server-update
EOF

# "Update now" in the WebUI: the server, which can't replace its own jar, writes a request file into its data
# folder, and this starts the updater as root.
cat > /etc/systemd/system/akatsuki-server-update.path <<EOF
[Unit]
Description=Update the Akatsuki Reader Server when the WebUI asks

[Path]
PathExists=$DATA_DIR/akatsuki-update-requested
Unit=akatsuki-server-update.service

[Install]
WantedBy=multi-user.target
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
systemctl enable --now akatsuki-server-update.path
systemctl enable akatsuki-server
systemctl restart akatsuki-server

if $HAVE_TTY; then exec 3<&-; fi

ip_addr="$(hostname -I 2>/dev/null | awk '{print $1}')"
echo
echo "Akatsuki Reader Server is starting on http://${ip_addr:-<server-ip>}:$PORT"
echo "In the app: Browse → Akatsuki Server → settings, enter that address and your login."
echo "Logs: journalctl -u akatsuki-server -f"
echo "The server runs as $SERVICE_USER:$SERVICE_GROUP. A downloads folder (web UI: Settings → Downloads) must be"
echo "writable by that user or group; check with: sudo -u $SERVICE_USER touch <folder>/test"
