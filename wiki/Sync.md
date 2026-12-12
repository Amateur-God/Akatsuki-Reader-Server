# Sync between devices

The server hosts the API of [SyncYomi](https://github.com/syncyomi/syncyomi), the sync service built into Akatsuki
Reader. Every device set up this way keeps the same library, categories, reading progress and history. Nothing else
has to be installed.

## Set it up

On each device, in Akatsuki Reader:

1. Connect the device to the server (**Browse → Akatsuki Server → settings**).
2. Tap **Sync this library through the server**.

The app fills in the server address and the server's sync API key, switches its sync service to SyncYomi and syncs
straight away. When to sync automatically (on start, on resume, every few hours) is set in
**Settings → Data and storage → Sync**.

## How it works

The server keeps one copy of the library. A device downloads it, merges its own changes in and uploads the result. If
another device uploaded in between, the upload is refused and the device merges again on its next sync, so nothing is
lost.

| What | Where |
| :--- | :--- |
| The synced library | `<data folder>/akatsuki-sync/backup.pb` |
| The sync API key | `<data folder>/akatsuki-sync/api-key` |

The sync endpoints (`/api/sync/...`) use the API key, not the server login. To lock out a device, delete the
`api-key` file and restart the server, then set up sync again on the devices you keep.

## Other SyncYomi clients

Any SyncYomi client works: set its host to the server address (for example `http://192.168.1.10:4567`) and its API key
to the contents of the `api-key` file.
