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

The server speaks SyncYomi's protocol v2, which the button turns on. The server keeps the library item by item
(every manga, chapter, history entry, category and setting) and merges what each device sends:

- A device sends only what changed since its last sync, and gets back only what other devices changed since then,
  so a sync with nothing new takes a fraction of a second even with a large library.
- Each change is merged on its own: a chapter read on one device and another chapter read on a second device both
  survive. When two devices changed the same thing, the higher version wins, then the newer change.
- Deleted chapters and categories are deleted on every device.
- Once a day, and whenever the server asks for it, a device sends its whole library as a safety net.

Devices still set to protocol v1 keep working: they download the whole library and upload it back, guarded so that
a device that is behind cannot overwrite another device's changes.

| What | Where |
| :--- | :--- |
| The synced library | `<data folder>/akatsuki-sync/store.mv.db` |
| The sync API key | `<data folder>/akatsuki-sync/api-key` |

A `backup.pb` there is the library from before the server had protocol v2. It was imported once and can be deleted.

The sync endpoints (`/api/sync/...`) use the API key, not the server login. To lock out a device, delete the
`api-key` file and restart the server, then set up sync again on the devices you keep.

## Other SyncYomi clients

Any SyncYomi client works: set its host to the server address (for example `http://192.168.1.10:4567`) and its API key
to the contents of the `api-key` file. Turn on **Use protocol v2** in the client when it has the option.
