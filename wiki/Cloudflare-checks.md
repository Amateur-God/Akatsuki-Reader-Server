# Cloudflare checks

Some sites put a Cloudflare check in front of their pages. [[FlareSolverr]] passes most of them by itself. When it
can't, the site needs a human, once:

1. The server lists the site as waiting for a check, and pauses that site's downloads.
2. You're told:
   - **WebUI:** a banner at the bottom names the site.
   - **App:** if you're using it, the check opens straight away; otherwise you get a notification.
3. You solve the check in the **server's own browser**, streamed to your screen. Because the server's browser solves
   it, the clearance is valid for the server's IP and user agent.
4. The server notices the clearance, clears the banner and retries the downloads that failed.

In the WebUI banner:
- **Solve** opens the check.
- **Done** tells the server you solved it, if it hasn't noticed by itself.
- **Dismiss** hides it until the site asks again.

While FlareSolverr works on a site for something the app asked for, the app shows its **Bypassing Cloudflare via
FlareSolverr** banner with the site's name (when **Settings → Advanced → Network → Cloudflare bypass banner** is on).
The app's own Cloudflare settings (popup, FlareSolverr address) don't apply to server sources: the server's checks
always open in the app.

## "has blocked this server"

That's a different thing: Cloudflare refused the server's IP outright ("Sorry, you have been blocked"). There is
nothing to solve. The server skips that site for an hour at a time. Try again later, or route the server through a
different IP (see [[Proxy and VPN]]).

## The check keeps coming back

- Update the server. Older versions disguised the server browser as an Android phone, but Cloudflare's check runs in
  a frame that still saw the real browser, so every solved check was answered with a new one. The browser now uses
  its own identity, and the server sends each site the user agent its check was solved with.
- If you use a proxy or VPN, restart the server after changing it, so the browser uses it too. Some VPN exit IPs get a
  check Cloudflare never clears: try with the proxy off to rule that out.

## Captchas inside a source

A few extensions show their own captcha (for example a Turnstile widget) when downloading. Those sources are paused
with a message saying the source wants a captcha. Solving them from the WebUI and the app is being worked on.
