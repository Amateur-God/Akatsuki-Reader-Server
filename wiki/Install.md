# Install

## Ubuntu (and other Debian-based systems)

```bash
curl -fsSL https://raw.githubusercontent.com/Amateur-God/Akatsuki-Reader-Server/akatsuki/deploy/akatsuki-install.sh | sudo bash
```

The script:
- installs Java 21 and the libraries the server's browser and FlareSolverr need;
- asks which user and group to run the server as (default `akatsuki:akatsuki`). To keep downloads on a shared media
  drive, pick the group that owns it;
- asks for a username and password;
- runs the server as the `akatsuki-server` systemd service on port 4567;
- adds a daily update timer.

| What | Where |
| :--- | :--- |
| Data (library, downloads by default, settings) | `/var/lib/akatsuki-server` |
| Extra settings for the service | `/etc/akatsuki-server/env` |
| Fork settings | `/var/lib/akatsuki-server/akatsuki.json` |
| Logs | `journalctl -u akatsuki-server -f` |

Open `http://<server-ip>:4567` for the WebUI.

## Updating

The timer checks for a new release once a day. To update now:

- **From the WebUI:** when a new version is out, the WebUI offers **Update now** (also under **Settings → About**).
  The server installs it and restarts; reload the page after a minute or two. Servers installed before this existed
  need the install command run once more to allow it.
- **From a terminal:** run the install command again, or `sudo /usr/local/bin/akatsuki-server-update`.

Both keep your data and settings. The log's first line shows the running version, for example
`Running Akatsuki-Reader-Server v2.4.2373-akatsuki.21`.

## Changing the user or group

```bash
curl -fsSL https://raw.githubusercontent.com/Amateur-God/Akatsuki-Reader-Server/akatsuki/deploy/akatsuki-install.sh \
  | sudo AKATSUKI_SERVICE_USER=media AKATSUKI_SERVICE_GROUP=media bash
```

The data folder is handed over to the new owner. A downloads folder set in the WebUI (Settings → Downloads) must be
writable by that user or group. Check with `sudo -u <user> touch <folder>/test`.

## Docker

See [`deploy/docker-compose.yml`](https://github.com/Amateur-God/Akatsuki-Reader-Server/blob/akatsuki/deploy/docker-compose.yml).
It runs the server next to a FlareSolverr container. Use it on machines that aren't x86-64, where the built-in
FlareSolverr isn't available.

## Connect the app

In Akatsuki Reader, open **Browse → Akatsuki Server → settings**, enter `http://<server-ip>:4567` and your login, then
tap **Test connection**.
