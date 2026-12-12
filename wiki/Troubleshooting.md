# Troubleshooting

## Logs

```bash
journalctl -u akatsuki-server -f
```

The first line after a start shows the version: `Running Akatsuki-Reader-Server <release> (<suwayomi version>)`.

## Common messages

| Message | Meaning |
| :--- | :--- |
| `<site> has blocked this server` | Cloudflare refused the server's IP. Nothing to solve: wait, or use another IP ([[Proxy and VPN]]). |
| `Cloudflare challenge needs a human for <site>` | Solve the check from the WebUI banner or the app ([[Cloudflare checks]]). |
| `Source wants a captcha solved, which the server cannot show` | The extension shows its own captcha. That source's downloads are paused. |
| `rate limited by source (HTTP 429); waiting …` | The source asked the server to slow down. It retries on its own ([[Downloads]]). |
| `FlareSolverr exited while starting` | See [[FlareSolverr]]. The line includes FlareSolverr's own error. |
| `HTTP error 404` on a chapter | The chapter moved on the site. Update the extension and refresh the manga's chapter list. |

## The WebUI's WebView says "Unauthorized"

Log in on the form that appears. Older versions showed only the error; update the server.

## The app can't connect

- Check `http://<server-ip>:4567` opens in a browser on the same network.
- Check the username and password in **Browse → Akatsuki Server → settings**, and tap **Test connection**.
- If you run a firewall on the server, allow port 4567.

## Reporting a problem

Open an [issue](https://github.com/Amateur-God/Akatsuki-Reader-Server/issues) with the version line and the log
lines around the problem. Remove passwords and tokens first.
