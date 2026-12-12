# FlareSolverr

[FlareSolverr](https://github.com/FlareSolverr/FlareSolverr) gets past most Cloudflare checks without you. On x86-64
Linux and Windows, the server manages its own copy:

- downloads the newest release into `/var/lib/akatsuki-server/flaresolverr`;
- runs it on port 8191 and restarts it if it stops;
- checks for a new version once a day, and rolls back if the new one doesn't start;
- points the server's FlareSolverr settings at it.

Its status is shown in the app (**Akatsuki Server → settings → Server: FlareSolverr**). If something else already
answers on port 8191, such as a FlareSolverr in Docker, the server uses that one and the status says
`running (already on the port)`.

## Sharing it with other services

By default it only listens on `127.0.0.1`. To let other machines and containers use it:

```bash
grep -q '^AKATSUKI_FLARESOLVERR_SHARED=' /etc/akatsuki-server/env \
  || echo 'AKATSUKI_FLARESOLVERR_SHARED=true' | sudo tee -a /etc/akatsuki-server/env
sudo systemctl restart akatsuki-server
```

Then point them at `http://<server-ip>:8191`. Remove any old FlareSolverr container on the same port first.

## Turning it off

To use your own FlareSolverr instead, set `AKATSUKI_FLARESOLVERR_MANAGED=false` in `/etc/akatsuki-server/env`,
restart, and set its address in the WebUI (Settings → Server → FlareSolverr).

## When it won't start

The status and the log say why, with FlareSolverr's own last log line:

```bash
journalctl -u akatsuki-server | grep -i flaresolverr | tail
sudo tail -30 /var/lib/akatsuki-server/flaresolverr/flaresolverr.log
```

Its own log is `/var/lib/akatsuki-server/flaresolverr/flaresolverr.log`. A missing library usually means the
install script should be run again.
