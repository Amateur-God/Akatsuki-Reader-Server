<div align="center">

<img src="branding/banner.png" alt="Akatsuki Reader" width="100%"/>

# Akatsuki Reader Server

**The self-hosted half of Akatsuki Reader: your extensions, your library and every chapter, on your own machine.**

[![Latest release](https://img.shields.io/github/v/release/Amateur-God/Akatsuki-Reader-Server?label=Release&labelColor=09090B&color=FF1018)](https://github.com/Amateur-God/Akatsuki-Reader-Server/releases/latest)
[![Build](https://img.shields.io/github/actions/workflow/status/Amateur-God/Akatsuki-Reader-Server/akatsuki-sync.yml?branch=akatsuki&label=Build&labelColor=09090B&color=1A1A20)](https://github.com/Amateur-God/Akatsuki-Reader-Server/actions/workflows/akatsuki-sync.yml)
[![License](https://img.shields.io/github/license/Amateur-God/Akatsuki-Reader-Server?labelColor=09090B&color=1A1A20)](../LICENSE)

</div>

---

## What it is

A fork of [Suwayomi-Server](https://github.com/Suwayomi/Suwayomi-Server) that backs the
[Akatsuki Reader](https://github.com/Amateur-God/Akatsuki-Reader) app. Install extensions here once, and the app
browses and reads every server source as if the extensions were on the phone. It also serves the
[Akatsuki Reader WebUI](https://github.com/Amateur-God/Akatsuki-Reader-WebUI) at `http://<server-ip>:4567`.

## Features

- **Every chapter, downloaded.** Adding a manga to the library, from the app, the WebUI or the API, downloads all of
  its chapters. A big library is queued a little at a time, so the download queue stays responsive.
- **Polite to sources.** A source that rate-limits gets increasing waits. A source that keeps failing, or wants a
  captcha, is paused instead of retried in a loop. Its downloads resume once that's sorted.
- **FlareSolverr built in.** The server downloads FlareSolverr, runs it, restarts it if it stops and updates it
  daily, rolling back if an update fails. It can share it with your other services on the network, and uses an
  existing FlareSolverr if one is already on the port.
- **Cloudflare checks a human can solve.** When FlareSolverr can't pass a check, the WebUI shows a banner and the
  app opens the check (or notifies you). You solve it in the server's own browser, so the clearance is valid for the
  server's IP, and the failed downloads retry on their own.
- **Works with a SOCKS proxy or VPN.** Source traffic, FlareSolverr and the built-in browser all go through it.
- **Its own updates.** New Suwayomi releases are merged in automatically and released here with a changelog. The
  installer adds a daily update timer.

## Install

### Ubuntu (and other Debian-based systems)

```bash
curl -fsSL https://raw.githubusercontent.com/Amateur-God/Akatsuki-Reader-Server/akatsuki/deploy/akatsuki-install.sh | sudo bash
```

The script installs Java 21 and the libraries the browser needs, and asks which user and group to run as and for a
login. It then runs the server as the `akatsuki-server` service on port 4567 and adds a daily update timer.
Run it again at any time to update.

Logs: `journalctl -u akatsuki-server -f`

### Docker

See [`deploy/docker-compose.yml`](../deploy/docker-compose.yml). Images are published to
`ghcr.io/amateur-god/akatsuki-reader-server`.

### Connect the app

In Akatsuki Reader, open **Browse → Akatsuki Server → settings**. Enter `http://<server-ip>:4567` and your login,
then tap **Test connection**.

## Documentation

- [Wiki](https://github.com/Amateur-God/Akatsuki-Reader-Server/wiki): install, FlareSolverr, Cloudflare checks,
  proxies and troubleshooting.
- [AKATSUKI.md](../AKATSUKI.md): what the fork changes and how it is kept in step with Suwayomi.
- Upstream: [Suwayomi-Server README](../README.md).

## Credits

Built on [Suwayomi-Server](https://github.com/Suwayomi/Suwayomi-Server) and its
[WebUI](https://github.com/Suwayomi/Suwayomi-WebUI). Thanks to the Suwayomi contributors.

Akatsuki Reader Server ships no extensions and is not affiliated with any content provider.

## License

[Mozilla Public License 2.0](../LICENSE), like Suwayomi-Server.
