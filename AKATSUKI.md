# Akatsuki Reader Server

A fork of [Suwayomi-Server](https://github.com/Suwayomi/Suwayomi-Server) that backs the
[Akatsuki Reader](https://github.com/Amateur-God/Akatsuki-Reader) app. Install extensions here, and the app browses and
reads every server source as if the extensions were installed on the phone.

## What the fork adds

| Feature | Where |
| --- | --- |
| **Download all chapters on library add.** Adding a manga to the library (app, web UI or API) queues every chapter. | `server/src/main/kotlin/suwayomi/tachidesk/akatsuki/LibraryAddDownloader.kt` |
| **Managed FlareSolverr.** Downloads the newest FlareSolverr release, runs it on `127.0.0.1:8191`, restarts it if it dies, updates it daily with rollback, and points the FlareSolverr settings at it. x86-64 Linux and Windows. | `akatsuki/flaresolverr/FlareSolverrManager.kt` |
| **Cloudflare challenge relay.** When FlareSolverr can't pass a check, the error carries `extensions.code = "CLOUDFLARE_CHALLENGE"` and the host is listed in `akatsukiPendingChallenges`. The app lets you solve it in the server's own browser (`/webview`), so the cookie matches the server's IP and User-Agent. Failed downloads are retried afterwards. | `akatsuki/cloudflare/` |
| **App API.** `akatsukiCapabilities`, `akatsukiSettings`, `akatsukiUpdateSettings`, `akatsukiFlareSolverrStatus`, `akatsukiEnsureManga`, `akatsukiMangaIdsByUrl`, `akatsukiCloudflareSolved`, `akatsukiChallengeSolved`. | `graphql/akatsuki/` |

The fork's settings are kept in `<data dir>/akatsuki.json`, not in `server.conf`.

## Install on Ubuntu Server

```bash
curl -fsSL https://raw.githubusercontent.com/Amateur-God/Akatsuki-Reader-Server/akatsuki/deploy/akatsuki-install.sh | sudo bash
```

The script:
- installs Java 21 and the libraries the browser needs;
- asks which user and group to run the server as (default `akatsuki:akatsuki`). To keep downloads on a shared
  media drive, pick the group that owns it, for example `media`;
- asks for a login;
- runs the server as the `akatsuki-server` service on port 4567;
- adds a daily update timer.

FlareSolverr installs and updates itself. Logs: `journalctl -u akatsuki-server -f`.

Re-running the script keeps the earlier user and group. To change them, run it with
`AKATSUKI_SERVICE_USER=... AKATSUKI_SERVICE_GROUP=...`; the data folder is handed over to the new owner. A downloads
folder set in the web UI (Settings → Downloads) must be writable by that user or group. Check it with
`sudo -u <user> touch <folder>/test`.

Docker, or any non-x86 machine: see `deploy/docker-compose.yml`.

In the app, open Browse → **Akatsuki Server** → settings, enter `http://<server-ip>:4567` and your login, then tap
**Test connection**.

## Staying up to date with Suwayomi

`.github/workflows/akatsuki-sync.yml` runs every 6 hours. When Suwayomi publishes a release, it replays the Akatsuki
commits onto that tag, then builds and releases `<tag>-akatsuki.N` (jar and GHCR image). If the replay conflicts,
nothing is released and an issue is opened with the steps to fix it.

`.akatsuki/upstream-base` records the upstream commit the branch is built on.

### One-time GitHub setup

1. Make `akatsuki` the default branch: Settings → General → Default branch. Scheduled workflows only run on the
   default branch.
2. Add a fine-grained personal access token for this repository as the `SYNC_TOKEN` secret, with **Contents** and
   **Workflows** set to read and write. The default token can't push a rebase that changes `.github/workflows`.
3. Under Actions, disable the upstream workflows (`CI Publish`, `winget`, `wiki`, and the others). They target
   Suwayomi's own infrastructure.

### Rules for fork changes

- New code goes in the `akatsuki` packages.
- Upstream files get one-line hooks only, written with fully-qualified names so no import lines change.
- These hooks exist today:
  - `CloudflareInterceptor.kt`
  - `TachideskGraphQLServer.kt` (error mapping)
  - `TachideskGraphQLSchema.kt` (query and mutation registration)
  - `MangaMutation.kt` and `Library.kt` (library add)
  - `ServerSetup.kt` (FlareSolverr start)
