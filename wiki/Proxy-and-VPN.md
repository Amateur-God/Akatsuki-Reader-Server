# Proxy and VPN

The server can send its traffic through a SOCKS proxy: WebUI **Settings → Server → SOCKS proxy**.

What goes through it:

| Traffic | When the setting applies |
| :--- | :--- |
| Source requests and downloads | straight away |
| [[FlareSolverr]] | straight away (passed on each request) |
| The server's own browser (for [[Cloudflare checks]]) | **after a restart**: `sudo systemctl restart akatsuki-server` |

Connections to `127.0.0.1` stay direct. Nothing changes for apps connecting *to* the server.

## Use a proxy without a login

The server's browser and FlareSolverr can't log in to a SOCKS proxy. Cloudflare ties a solved check to the IP that
solved it, so if only some traffic goes through the proxy, checks pass in one place and fail in another. Use a proxy
that needs no login (one running on the server itself), and leave the username and password empty.

## Mullvad (or any WireGuard VPN) as a local proxy

You don't have to connect the whole machine to the VPN.
[wireproxy](https://github.com/whyvl/wireproxy) turns a WireGuard config into a SOCKS5 proxy on the server:

1. Download a WireGuard config from your VPN account.
2. Run wireproxy with a `[Socks5]` section listening on `127.0.0.1:1080`.
3. In the WebUI, set host `127.0.0.1`, port `1080`, version 5, and enable the proxy.
4. Restart the server.

A gluetun container sharing its network with a SOCKS5 container works too, if you prefer Docker.

## Checking it works

```bash
# the proxy itself
curl --socks5-hostname 127.0.0.1:1080 https://am.i.mullvad.net/connected
# the server picked up the setting
journalctl -u akatsuki-server | grep "Socks Proxy changed" | tail -1
# the server's traffic uses it (while something downloads)
sudo ss -tnp | grep ':1080'
```

For the browser, open the WebUI's WebView and visit a "what is my IP" page.

VPN IPs can get more Cloudflare checks than a home connection.
