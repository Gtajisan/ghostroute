# GhostRoute

An Android "super app" style VPN client built for one job: keep a session alive when Meta
(Facebook / Instagram) throws an IP or device block at it. It changes the network exit,
isolates and shapes the browser fingerprint, and reacts to block walls in real time by
rotating to a new exit and, when needed, a fresh device identity.

Works on **non-rooted** phones. Everything is local: no accounts, no telemetry, no bundled
servers.

---

## Features

| Area | What it does |
| --- | --- |
| Transports | SOCKS5 (no-auth or user/pass, remote DNS) and HTTP `CONNECT` proxies, optional TLS to the proxy |
| Tunnel | `VpnService` TUN with a userspace IPv4 TCP relay, DNS-over-TCP through the exit, IPv6 blocked to prevent leaks |
| Scope | Split tunnel (only this app's traffic) or full device |
| Container | Isolated WebView per identity: separate storage dir, cookies, UA, injected fingerprint |
| Fingerprint | Canvas, WebGL vendor/renderer, audio, timezone + `Intl`, screen geometry, hardware hints, WebRTC disabled |
| Identity | Deterministic fake device: model, Android version, Chrome version, GPU, locale, timezone, screen, GPS coordinates |
| Rotation | Ban detector (URL + page text + HTTP status) → cooldown the exit, switch region, purge storage, optionally rotate identity |
| Location | Mock-location provider (GPS + network) feeding the identity's coordinates |
| Observability | Event log, per-exit probe (exit IP, country, latency), cooldown/ban counters |

---

## How it works

```
   WebView container (per identity)
     ├─ injected JS fingerprint (document start)
     ├─ proxy override  ──▶  loopback SOCKS5 bridge  ──┐
     └─ clear storage on rotation                      │
                                                       ▼
   VpnService TUN (IPv4) ── TunEngine TCP relay ──▶ Exit node (SOCKS5 / HTTP CONNECT)
     ├─ DNS-over-TCP via the exit (no local resolver)  │
     └─ IPv6 blocked                                   ▼
                                                target host
   Ban signal ──▶ RotationController
                    ├─ exit cooldown (exponential backoff, capped 30 min)
                    ├─ pick a different region
                    └─ regenerate identity on account-level blocks
```

### Why the WebView container

On a non-rooted device an ordinary app cannot change the IMEI, serial, real MAC or
advertising ID seen by a *native* app, and cannot hook another app's process (that needs
root or an Xposed-style framework). What it *can* do is own the whole session environment.
The container therefore runs the mobile web clients (`m.facebook.com`, `instagram.com`) in a
sandbox where the network path, device fingerprint, cookies, storage, timezone, locale and
GPS are all under the app's control. That is the only reliable non-root path, and it is what
the rotation logic targets.

### Rotation logic

1. `BanDetector` inspects every navigation URL, main-frame HTTP status and page text for
   Meta-style block walls (`/checkpoint/`, `/recover/`, "temporarily blocked",
   "account has been locked", "confirm your identity", HTTP 429, ...).
2. `RotationEngine` penalises the exit with exponential backoff (`60s → 120s → 240s …`,
   capped at 30 minutes) and picks the next healthy exit, preferring a different region.
3. Account-level blocks also regenerate the identity (new device, new fingerprint, new
   coordinates) because the exit alone will not clear that kind of flag.
4. The container clears cookies + WebStorage from `WebView`, and the next request uses the
   new exit (the bridge resolves the current exit on every new connection).

---

## Build

Requirements: JDK 17, Android SDK (platform 35, build-tools 35.0.0).

```bash
# local
echo "sdk.dir=/path/to/android-sdk" > local.properties
./gradlew assembleDebug          # app/build/outputs/apk/debug/app-debug.apk
./gradlew testDebugUnitTest      # JVM unit tests
./gradlew assembleRelease        # signed if GHOST_KS_* env vars are set
```

### Signed release build

```bash
keytool -genkeypair -v -keystore release.jks -alias ghostroute \
        -keyalg RSA -keysize 2048 -validity 10000

export GHOST_KS_FILE=$PWD/release.jks
export GHOST_KS_PASS=...   GHOST_KS_ALIAS=ghostroute   GHOST_KS_KEY_PASS=...
./gradlew assembleRelease
```

### GitHub Actions

`.github/workflows/android.yml` runs on push, pull request and manual dispatch:

1. JDK 17 + Gradle setup
2. `./gradlew testDebugUnitTest`
3. optional keystore decode from secrets
4. `./gradlew assembleDebug assembleRelease`
5. uploads both APKs as the `ghostroute-apks` artifact

Optional repository secrets for a signed release APK:

| Secret | Meaning |
| --- | --- |
| `ANDROID_KEYSTORE_BASE64` | base64 of the `.jks` file |
| `ANDROID_KEYSTORE_PASSWORD` | store password |
| `ANDROID_KEY_ALIAS` | key alias |
| `ANDROID_KEY_PASSWORD` | key password |

Without them the release APK is built unsigned and the debug APK is still installable.

---

## Setup on the phone

1. Install the APK.
2. **Exits** → add one or more SOCKS5 or HTTP CONNECT endpoints
   (host, port, optional credentials, optional region tag) → **Probe all** to record exit IP
   and latency.
3. **Identities** → a default identity is created on first launch; create more or regenerate
   to get a new fake device.
4. **Connect tunnel** → grant the VPN permission. Start in *This app* scope; switch to
   *Whole device* if you want every app on the phone routed through the exit.
5. **Facebook** / **Instagram** opens the sandboxed container.
6. Optional: enable *Spoof GPS* and pick GhostRoute as the mock-location app in
   Developer options (Android requires this selection for any mock provider).

### Tunnel scope

- **This app** — `addAllowedApplication(packageName)` split tunnel. The container's traffic
  goes through the exit, everything else behaves normally.
- **Whole device** — routes all IPv4 traffic; IPv6 is blocked by the VPN (via
  `allowFamily(AF_INET)`) so it cannot leak around the tunnel.

---

## Project layout

```
app/src/main/java/dev/ghostroute/app/
  GhostApp.kt                 per-identity WebView storage namespace
  core/
    Models.kt                 ExitNode, IdentityProfile, BanSignal, LogEvent
    IdentityFactory.kt        coherent fake device generator
    FingerprintScript.kt      document-start JS injection
    BanDetector.kt            URL / text / status block-wall detection (pure)
  net/
    ProxyTunnel.kt            SOCKS5 + HTTP CONNECT handshakes
    LocalSocksBridge.kt       loopback SOCKS5 for WebView proxy override
    ExitProbe.kt              exit IP / country / latency probe + HTTP helper
    RotationEngine.kt         ranking, cooldown, selection (pure)
    RotationController.kt     runtime state, ban reaction, listeners
  vpn/
    Ipv4Tcp.kt                IPv4 / TCP / UDP build + parse + checksums
    TunEngine.kt              userspace TCP relay, DNS-over-TCP via exit
    GhostVpnService.kt        VpnService + foreground notification
  web/
    ContainerActivity.kt      isolated WebView sandbox + ban handling
    WebViewSupport.kt         WebView feature probes
  location/
    GhostLocationService.kt   mock GPS provider
  ui/                         Main, Exits, Profiles, Logs screens
app/src/test/java/dev/ghostroute/app/CoreLogicTest.kt   22 JVM tests
.github/workflows/android.yml
```

---

## Verification status

- `./gradlew assembleDebug` — passes (APK produced).
- `./gradlew assembleRelease` — passes (R8 minified).
- `./gradlew testDebugUnitTest` — 22/22 pass, covering identity determinism, ban detection,
  rotation ranking/backoff, packet build/parse/checksums, TCP sequence wrap, and HTTP body
  parsing.
- Not verified in this build environment: on-device runtime behaviour (no Android device or
  emulator here). The userspace TCP stack in `TunEngine` is a compact v1 implementation
  (single-segment retransmit with backoff, no SACK, no window scaling) — expect to tune it
  against real traffic. The WebView proxy path (`ProxyController`) does not need it.

## Known constraints (non-rooted Android)

- Hardware identifiers (IMEI, serial, MAC, GAID at the native level) cannot be changed by a
  non-root app. The container solves this by not exposing native app bindings at all: the
  session lives in the web layer, which the app fully controls.
- Native Facebook / Instagram apps keep device bindings that a non-root app cannot rewrite.
  The container runs the mobile web clients instead.
- Mock location is detectable via `Location.isFromMockProvider()` by apps that check it.
- If the phone's WebView does not support `ProxyController` (very old builds), use the
  *This app* tunnel scope so the TUN relay carries the container traffic.

## License

MIT
