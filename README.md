# CORS Proxy Host

Android app (Kotlin, Jetpack Compose, Material 3) that runs the Go CORS proxy in `go/main.go` as a
child process inside a foreground service. The proxy listens on `127.0.0.1` only. The app adds no
tunnelling, auth or networking of its own; expose the port separately (for example with a
Cloudflare Tunnel).

The APK is built **only by GitHub Actions**. No Android SDK is needed locally.

## Layout

```
.github/workflows/build.yml   CI: builds the Go binary, then the debug APK
go/main.go                    the proxy (one added line: exits when its stdin closes in APP_MODE=1)
go/fwd.go                     optional forward proxy (unmodified; compiled into the same binary)
go/go.mod                     module corsproxy, Go 1.27.4 (required by tailscale.com v1.106.3)
go/tsfunnel.go                optional embedded Tailscale Funnel front end (enabled by TS_HOSTNAME)
go/roots.go                   Plan B only (build tag plan_b): embedded fallback TLS roots
app/                          Android app (package com.example.corsproxyhost)
  src/main/jniLibs/arm64-v8a/ libcorsproxy.so is written here by CI (never committed)
gradle/libs.versions.toml     version catalog
```

How it works: CI compiles the Go program as `libcorsproxy.so` into `jniLibs/arm64-v8a`. With
`extractNativeLibs="true"` / `useLegacyPackaging = true` Android extracts it to the app's native
library directory, and `ProxyService` runs it from there with `ProcessBuilder`. The stdin pipe is
kept open while the proxy should run; if the app dies the pipe closes and the proxy exits.

Environment passed to the proxy: `APP_MODE=1`, `ADDR=127.0.0.1:<port>`, `SECRET_PATH`, `ALLOW`
(only if not empty), `DNS` (default `1.1.1.1:53`). When the forward proxy is enabled in the app, also
`FWD_ADDR=127.0.0.1:<port>`, `FWD_USER` and `FWD_PASS` (environment only, never the command line).
When Tailscale publishing is enabled: `TS_HOSTNAME`, `TS_STATE_DIR` (app private storage) and, if
you entered one, `TS_AUTHKEY`.

## Push to a GitHub repo

This project is pushed to a public repo, so keep real secrets out of it (the app generates its own
at first launch). To create a new repo instead, with the GitHub CLI:

```powershell
git init -b main
git add .
git commit -m "Initial commit"
gh repo create cors-proxy-host --private --source=. --remote=origin --push
```

Without it: create an empty repo on github.com, then

```powershell
git init -b main
git add .
git commit -m "Initial commit"
git remote add origin https://github.com/<you>/cors-proxy-host.git
git push -u origin main
```

## Build and download the APK

1. Every push starts the workflow. You can also open the repo's **Actions** tab, choose
   **Build debug APK** and click **Run workflow**.
2. When the run is green, the APK is published as a GitHub Release:
   - pushes to `main` update a rolling **Latest build** pre-release (`latest`);
   - pushing a tag such as `v1.0.0` (`git tag v1.0.0; git push origin v1.0.0`) creates a versioned release.

   Download `corsproxy-host-debug.apk` from the repo's **Releases** page. The run also keeps the
   **corsproxy-host-apk** artifact (a zip containing `app-debug.apk`).
3. If the build fails, download the **gradle-reports** artifact and/or paste the log here.

The workflow tries Plan A first (cgo with the NDK clang) and falls back to Plan B (pure Go,
`CGO_ENABLED=0`, embedded root certificates) only if Plan A fails. A step then checks that the
output is an aarch64 ELF.

## Install on the phone

1. Copy `app-debug.apk` to the phone.
2. Open it. When asked, allow installs from this source ("Install unknown apps") for the app you
   opened it with.
3. Open **CORS Proxy Host**, allow notifications, and tap **Disable battery optimization**.

The debug APK is signed with a debug key that Android Gradle Plugin generates on the CI runner, so
every workflow run uses a different key. To install a newer build, **uninstall the old one first**
(this clears the app's settings, including the secret path).

## Change the secret path

Open the app, stop the proxy, then either tap **Edit secret** on the **Secret path** card, edit the
field in the Settings card, or tap **Generate random** (24 hex chars, asks for confirmation). The
secret needs at least 8 letters, digits, `-` or `_`; the card updates immediately. Then Start. The **Secret
path** card at the top of the main screen always shows the current value (eye icon to hide it; the
choice is remembered) and has **Copy secret**, **Copy URL path** and **Copy full local URL**
buttons that always copy the real value. Copies are flagged as sensitive on Android 13+. A random
secret is generated at first launch and stored only on the phone; nothing secret is in this repo.
The hardcoded `secretPath` constant in `main.go` is only a fallback that the app always overrides.

While the secret (or the forward proxy password) is shown, the window is protected with
`FLAG_SECURE`: screenshots and the recent-apps thumbnail are blocked. Turn on **Allow screenshots**
in Settings if you want to screenshot the screen.

## Forward proxy

An optional HTTP/HTTPS (CONNECT) forward proxy from `go/fwd.go`, running inside the same process.
It listens on `127.0.0.1` only, requires Basic proxy authentication and blocks private, loopback,
link-local and CGNAT addresses.

- **Enable:** switch on **Enable forward proxy** in the *Forward proxy* card and Start the proxy
  (changes apply the next time it starts). The forward port (default 3128) must differ from the CORS
  port, otherwise Start fails with "Ports must differ".
- **Credentials:** shown in the same card and both are typed directly into their fields. The
  username (letters, digits, `.`, `-`, `_`) defaults to `proxy`; the password (at least 8 printable
  characters, no spaces) is generated at first launch (20 letters/digits) and can be replaced by your
  own, or by **Generate random** with confirmation. Show/Hide only affects the display. Both are
  editable only while the proxy is stopped. Use the **Copy** buttons (host:port, username, password,
  proxy URL; special characters in the proxy URL are percent-encoded).
- **Use it:** point a browser or tool at `127.0.0.1:<port>` with those credentials, for example
  `curl -x http://USER:PASS@127.0.0.1:3128 https://ifconfig.me/ip` from Termux or `adb shell`.
- To reach it from elsewhere you need a separate tunnel that supports CONNECT; the app has none.

### Publishing both proxies on the internet with Tailscale Funnel (nothing to install on clients)

The app embeds a Tailscale node (`tsnet`, in `go/tsfunnel.go`; no Tailscale app or CLI needed) and
publishes both proxies through **Tailscale Funnel**, which gives each a public TLS endpoint:

| What | Public address | Goes to |
| --- | --- | --- |
| CORS proxy | `https://<machine>.<tailnet>.ts.net/<secret>/` | `127.0.0.1:<CORS port>` |
| Forward proxy | `https://<machine>.<tailnet>.ts.net:8443` | `127.0.0.1:<forward port>` |

Funnel terminates TLS inside the app and passes the decrypted stream to the loopback listeners, so
the proxies are unchanged and still enforce the secret path and the Basic proxy login.

**One-time setup in the Tailscale admin console** (https://login.tailscale.com/admin):

1. Create a free Tailscale account and enable **MagicDNS** and **HTTPS certificates** (DNS page).
2. In the access policy (ACL) allow Funnel for your devices, for example
   `"nodeAttrs": [{"target": ["autogroup:member"], "attr": ["funnel"]}]`.

**In the app:**

1. Switch on **Publish through Tailscale Funnel** in the *Public access* card and choose a machine
   name (this becomes the first part of the address).
2. Either paste an auth key (Settings > Keys > Generate auth key; one-time use is fine) or leave it
   empty. Without a key the card shows a **login link** after Start: open it and sign in. The key
   is erased from the app as soon as the node is online, and it is never written to the log.
3. Tap Start. When the chip says **Running** the card shows the public CORS URL and the forward
   `host:8443`. If the chip says Error, the message says what is missing (usually MagicDNS, HTTPS
   certificates or the Funnel policy); the app retries every 30 seconds, so just fix it in the console.
4. Node state is kept in the app's private storage, so the next Start needs no key or login.

**Using the forward proxy from a browser:** it is an *HTTPS proxy* on port 8443. Chrome, Edge and
Firefox accept a PAC file (the card has a **Copy PAC script** button):

```
function FindProxyForURL(url, host) { return "HTTPS <machine>.<tailnet>.ts.net:8443"; }
```

The browser then asks for the forward proxy username and password. For `curl` use
`curl --proxy https://<machine>.<tailnet>.ts.net:8443 --proxy-user USER:PASS https://ifconfig.me/ip`.

Limits and cautions:

- Funnel only allows the public ports 443, 8443 and 10000 and has non-configurable bandwidth limits.
- Both proxies are now reachable by anyone who knows the hostname. Keep the secret path long and
  the forward password strong (the generated 20 characters are fine). Do not use weak passwords.
- The app turns off Tailscale log uploads (`TS_NO_LOGS_NO_SUPPORT`).
- The binary is much larger (about 21 MB) because Tailscale is linked into it.
- WebSockets are not supported by this setup (the CORS proxy strips `Upgrade` headers).

SSL errors on the public URL: before saying "funnel ready" the app now fetches the HTTPS
certificate and logs `tailscale: requesting HTTPS certificate ...` then
`tailscale: HTTPS certificate ready`. If it fails you will see
`tailscale error: HTTPS certificate for ...: <reason>` (retried every 30 s). Typical causes:
HTTPS Certificates not enabled on the DNS page of the admin console, the phone cannot reach
Let's Encrypt, or Let's Encrypt rate limits. Failed browser handshakes are logged as
`tailscale: TLS handshake failed: ...`. The first certificate can take a minute or two.

### Using the forward proxy through Cloudflare Tunnel (needs cloudflared on the client)

A normal Cloudflare Tunnel route (service type **HTTP**) will **not** work for a forward proxy,
and neither will PocketHost's port proxy: both are HTTP reverse proxies. Browsers and `curl` send
`CONNECT host:443` (or an absolute-URI request) to a proxy, and Cloudflare's edge and a path-based
reverse proxy do not forward that. The Self test passes because it talks to the port directly on
the phone.

What works is a **TCP** route plus `cloudflared` on the client:

1. In Cloudflare Zero Trust, open your tunnel (the same one PocketHost uses, or a new one running
   `cloudflared` on the phone) and add a route: subdomain `proxy`, your domain, service type
   **TCP**, URL `localhost:3128` (the forward port). It must be a separate hostname from the
   HTTP route.
2. On the computer that wants to use the proxy, install `cloudflared` and run:
   `cloudflared access tcp --hostname proxy.example.com --url 127.0.0.1:3128`
3. Point the browser or `curl` at `127.0.0.1:3128` with the username and password, for example
   `curl -x http://USER:PASS@127.0.0.1:3128 https://ifconfig.me/ip`.

The proxy password still protects the port, so do not publish the hostname without it.

Forward proxy test checklist:

- [ ] With the switch on, the log shows `forward proxy listening on 127.0.0.1:3128` and the chip says **Running**.
- [ ] The forward **Self test** returns an IP address, and the "without credentials" line shows 407.
- [ ] `curl -x http://user:pass@127.0.0.1:3128 https://ifconfig.me/ip` works from Termux or `adb shell`.
- [ ] A request to a private address (e.g. `http://192.168.1.1` through the proxy) returns 502 / "blocked address".
- [ ] With the switch off, nothing listens on the forward port.
- [ ] A wrong password returns 407.
- [ ] Stopping the proxy releases both ports.

Tailscale Funnel test checklist:

- [ ] With the switch on and Start tapped, the log shows `tailscale funnel ready: <machine>.<tailnet>.ts.net` and the chip says **Running** (or a login link appears first).
- [ ] From another network (mobile data on another phone, no VPN) `curl -i https://<machine>.<tailnet>.ts.net/wrong/` returns 404 and `https://<machine>.<tailnet>.ts.net/<secret>/?url=https://ifconfig.me/ip` returns an IP address.
- [ ] `curl --proxy https://<machine>.<tailnet>.ts.net:8443 --proxy-user USER:PASS https://ifconfig.me/ip` returns an IP address; without `--proxy-user` it returns 407.
- [ ] A browser using the PAC script asks for the proxy login and then loads pages.
- [ ] Stop, then Start again: it comes back Running without a key or login link.

## Test checklist

- [ ] Start shows **Running**; the log says `listening on 127.0.0.1:8080` and `secret path enabled`.
- [ ] **Self test** returns an IP address.
- [ ] A wrong path returns 404 (e.g. `curl -i http://127.0.0.1:8080/wrong/` from `adb shell`, or via the tunnel).
- [ ] Stop frees the port (Start again works immediately; nothing listens after Stop).
- [ ] Killing the app (swipe away, or `adb shell am force-stop com.example.corsproxyhost`) leaves no
      orphan proxy process (`adb shell ps -A | grep corsproxy` shows nothing).
- [ ] The proxy restarts if killed (`adb shell pkill libcorsproxy.so` or kill its PID): log shows
      "restarting in 2s" and the status returns to Running.
- [ ] It still answers with the screen off for 30 minutes.

## Notes

- Battery alerts ("Phone is hot") are raised by the service, so they only fire while the proxy runs;
  they never stop the proxy. The alert re-arms once the temperature falls 3 C below the threshold.
- Android 13+ may hide the foreground notification if the notification permission is denied; the
  service still runs.
