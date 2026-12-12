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

## Built-in VPN (WireGuard, with automatic switching)

The server can run a WireGuard VPN by itself through a bundled copy of
[wireproxy](https://github.com/windtf/wireproxy). It needs no root and doesn't touch the rest of the machine. Give it
several VPN servers and it **moves to another one when sites start blocking or rate-limiting the current one**.

WebUI **Settings → Server → VPN**:

1. Add one or more WireGuard configs: paste one, or upload several `.conf` files at once (each is named after its
   file). Configs from Mullvad, Proton, AirVPN, IVPN and the like work as downloaded. Configs written for a
   standalone wireproxy work too: their `[Socks5]` section is dropped.
2. Turn on **Use the VPN**.

The first time, the server downloads wireproxy (about 4 MB, from its GitHub release, checked against a pinned
checksum).

While the VPN is on:

- The server takes over the SOCKS proxy setting and points it at the VPN (`127.0.0.1:40180`). Your previous proxy
  setting is saved, and put back when you turn the VPN off.
- Source requests, downloads and [[FlareSolverr]] use the VPN straight away. The server's own browser uses it from
  the next restart (the WebUI says when one is needed). The server checks the VPN at startup, so after that it's
  covered from the start.
- Every minute the server checks that the VPN answers, and shows the exit IP.
- Sites are reached over IPv4 when they have an IPv4 address. wireproxy tries only one address per site and, for
  configs with an IPv6 `Address`, would otherwise pick IPv6, so a site whose IPv6 doesn't work through the VPN
  would fail with "SOCKS: Host unreachable" on every VPN server.

### When it switches

| What happened | What the server does |
| :--- | :--- |
| A site shows Cloudflare's "you have been blocked" page | switches to a VPN server that site hasn't blocked lately |
| A site answers "429 Too Many Requests" 3 times within 2 minutes | the same |
| The VPN stops answering twice in a row | switches straight away, to one that isn't failing |
| You press **Switch now** (or pick a server) | switches |

To avoid hopping around, automatic switches are at least 5 minutes apart and at most 6 an hour (a dead VPN skips
both limits). The server remembers which sites refused which VPN server for 6 hours, and VPN servers that didn't
answer for 10 minutes. It goes round the list in order. Turn off **Switch automatically** to switch only by hand.

A switch changes the server's IP, so Cloudflare clearances from before are no good. The server drops them, and sites
may ask for a check again ([[Cloudflare checks]]). A 403 from a site is *not* a reason to switch: image hosts send
those all the time.

### If every VPN server fails

**Block traffic when the VPN is down** (on by default): source requests fail until a VPN server answers, so your
home IP is never used by accident. Turn it off to fall back to your previous proxy setting (or a direct connection)
while the VPN is down.

### Several servers from one Mullvad key

Mullvad lets one key connect to any of its relays, so a single config becomes a whole list: keep the `[Interface]`
and change the `[Peer]` `PublicKey` and `Endpoint` to other relays (from `https://api.mullvad.net/www/relays/wireguard/`).
Then upload all the files together.

### Your config files

Configs are stored in `<data folder>/akatsuki-vpn/servers/`, readable only by the server's user. They hold your
WireGuard private key: the server never shows them, logs them or sends them anywhere. The WebUI only sees each
server's name and endpoint.

## Your own proxy instead

Any other proxy works through **Settings → Server → SOCKS proxy**: run it on the server (for example a standalone
wireproxy with a `[Socks5]` section on `127.0.0.1:1080`, or gluetun with a SOCKS5 container), set host, port and
version 5, enable it, and restart the server. Leave the built-in VPN off then.

With a standalone wireproxy, add this to its config so sites are reached over IPv4 (see above):

```ini
[Resolve]
ResolveStrategy = ipv4
```

## Checking it works

```bash
# the proxy itself (40180 for the built-in VPN, or your own proxy's port)
curl --socks5-hostname 127.0.0.1:40180 https://am.i.mullvad.net/connected
# the server picked up the setting
journalctl -u akatsuki-server | grep "Socks Proxy changed" | tail -1
# the server's traffic uses it (while something downloads)
sudo ss -tnp | grep ':40180'
```

For the browser, open the WebUI's WebView and visit a "what is my IP" page.

VPN IPs can get more Cloudflare checks than a home connection.
