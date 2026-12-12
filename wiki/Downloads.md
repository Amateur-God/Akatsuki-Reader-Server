# Downloads

## Adding a manga downloads every chapter

Adding a manga to the library, from the app, the WebUI or the API, downloads all of its chapters, oldest first.
A big library would make a queue of tens of thousands of chapters, so the server keeps the queue short and adds more
as it empties:
- up to 20 chapters per source at a time;
- up to 300 in the queue in total.

The rest wait in `/var/lib/akatsuki-server/akatsuki-download-backlog.txt`. Chapters that were deleted, already
downloaded, or whose manga left the library are skipped.

## When a source pushes back

| What happens | What the server does |
| :--- | :--- |
| The source rate-limits (HTTP 429) | Waits 1, 2, 5, 10, then 10 minutes before trying again. If it is still rate-limited after those 5 waits, that source is paused. |
| 5 chapters in a row fail | That source is paused. |
| The source wants a Cloudflare check | That source is paused until the check is solved (see [[Cloudflare checks]]). |
| The source wants its own captcha | That source is paused. |

"Paused" means that source's chapters are marked failed, and nothing new is added for it, so one broken source
doesn't hold up the rest. Other sources carry on.

To resume a paused source, retry its failed downloads from the WebUI's download queue. A solved Cloudflare check
retries them by itself.

Each failure is one line in the log. Full stack traces are only logged with debug logging on.
