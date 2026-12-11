# CallBridge

Answer and make your **iPhone's calls on your Android phone** (Galaxy Z Fold 7), using your home server as the bridge.

```
 caller ──EE──▶ iPhone ──Bluetooth (car-kit / HFP)──▶ ZimaOS server ──Wi-Fi or Tailscale (TLS)──▶ Fold 7 app
```

The server pairs with the iPhone the same way a car stereo does. The iPhone tells it who's calling, and it can answer, hang up, dial and carry the call audio. The Fold app rings like a normal call and sends your voice back. Calls still go out and come in on your EE number.

## What you need

- The ZimaOS server **within Bluetooth range of where the iPhone sits at home** (same room or the next one).
- Bluetooth on the server. Most ZimaBoards don't have it, so plug in a USB Bluetooth dongle. Pick one that works with Linux, such as a TP-Link UB500 or any Realtek RTL8761B-based dongle.
- Tailscale on the Fold if you want calls while you're away from home. The server already runs it.

## 1. Put the project on GitHub

Create an empty repo called `callbridge` on your account and push this folder to it. Two workflows run:

- **Server image**: builds `ghcr.io/dlegion98/callbridge-server:latest`. After the first build, open GitHub → your profile → Packages → `callbridge-server` → Package settings and **change visibility to Public**. Otherwise ZimaOS can't pull it unless you log in.
- **Android app**: builds the APK and publishes it as a GitHub Release.

### Signing key (do this once, so updates install over the top)

```bash
keytool -genkeypair -v -keystore callbridge.jks -alias callbridge -keyalg RSA -keysize 4096 -validity 36500
base64 -i callbridge.jks | pbcopy   # macOS: copies it to the clipboard
```

In the repo, go to Settings → Secrets and variables → Actions and add `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS` (`callbridge`) and `KEY_PASSWORD`. Keep `callbridge.jks` safe and don't commit it.

## 2. Run the server on ZimaOS

1. Plug in the Bluetooth dongle.
2. In ZimaOS, go to App Store → **Custom Install** → Import, and paste `docker-compose.yml`. You can also run `docker compose up -d` over SSH.
3. Open the app's logs. You should see `starting bridge` and a **pairing QR code**. If you see `no Bluetooth adapter found`, the dongle isn't detected.

The container runs its own BlueZ, so if ZimaOS itself ever starts a Bluetooth service, turn that off.

## 3. Pair the iPhone with the server

Over SSH on the server:

```bash
docker exec callbridge callbridge-btpair     # opens a 3-minute pairing window
```

On the iPhone, go to **Settings → Bluetooth** and tap **CallBridge**, then tap **Pair**. Allow "Show notifications" and "Sync contacts" if iOS asks; they're optional. From then on the server reconnects to the iPhone on its own whenever it's in range.

Also on the iPhone, check **Settings → Accessibility → Touch → Call Audio Routing** is set to **Automatic**.

## 4. Set up the Fold

1. Install the APK from the repo's latest Release.
2. Open CallBridge → **Scan QR code**, and scan the QR from the container logs. To see it again, run `docker exec callbridge callbridge-pair`.
3. Tap every button under **Finish setup**: microphone, notifications, contacts, full-screen calls and background running.
4. Samsung kills background apps aggressively. Go to **Settings → Battery → Background usage limits → Never sleeping apps** and add **CallBridge**.

The status card should show **Home server: Connected** and **iPhone: … connected**.

## Using it

- **Incoming call:** the Fold rings full-screen. Answer it and the audio comes to the Fold.
- **Answering on the iPhone instead:** the server hands the audio back to the iPhone automatically.
- **During a call:** use Mute, Speaker or Keypad (for menus), or **Move call to iPhone**. If you answered on the iPhone, use **Take here** to move the call to the Fold.
- **Outgoing calls:** use the keypad in the app. Tapping a phone number anywhere and choosing **Call via iPhone** also works.
- **Away from home:** keep Tailscale on and the app connects through the server's Tailscale address automatically.

## Ring sync (RingConn on both phones)

The RingConn ring only pairs to one phone, so CallBridge shares its data between them: heart rate, resting heart rate, SpO2,
breathing rate, steps, active calories and sleep stages, both ways, between Health Connect on the Fold and Apple Health on the iPhone.
It's built into the server, so there's nothing extra to install there, and it works even without the Bluetooth dongle.

1. **Fold:** on the home screen, tap **Turn on ring sync** and allow everything.
2. **iPhone:** in SideStore, go to **Sources → +** and add
   `https://github.com/dlegion98/callbridge/releases/download/tandem-ios/sidestore-source.json`,
   then install **Tandem** from it. New builds show up as updates there. (No Xcode needed: GitHub builds it, SideStore signs it.
   With a free Apple ID it uses one of your 3 app slots and SideStore refreshes it every 7 days like your other apps.)
3. On the Fold, tap **Pair iPhone**. On the iPhone, tap **Scan** and point it at the code, then allow Health access.

It then syncs by itself: the Fold every 15 minutes and whenever it reconnects, and the iPhone when RingConn writes new data,
when you open Tandem, and on a background refresh. Each phone only sends what RingConn wrote on it, so it doesn't matter which
phone the ring is paired to, and moving it needs no changes.

- **Steps counted twice?** Pick the source order in Health → Steps → Data Sources & Access on the iPhone, and in
  Health Connect → App priority on the Fold.
- **Not mirrored:** HRV (the two platforms use different HRV measures) and skin temperature (Apple Health doesn't let apps write it).
- Data is only as fresh as RingConn's last sync on the phone the ring is paired to.

Protocol: `ring_push` / `ring_pull` messages on the same TLS WebSocket; the iPhone connects as a ring-only client (`"device":"iphone"`)
that never sees calls. See `server/callbridge/ring.py`. Tests: `cd server && python -m pytest -q tests`.

## Travelling with both phones

The server can't reach the iPhone when it's in your bag. Set up EE's "forward when unreachable" once, on the iPhone:

```
*62*07XXXXXXXXX#    ← your Vodafone number; dial it and press call
#62#                ← turns it off again
```

When you travel, switch the iPhone off or put it in Airplane Mode, and EE forwards calls straight to the Fold. Check with EE how forwarded calls are charged when you're abroad.

## Limitations of this first version

- The iPhone also rings. Use a Focus mode on it if that bothers you.
- Texts aren't relayed yet.
- Audio is sent uncompressed (about 256 kbit/s each way). That's fine on Wi-Fi and 4G/5G, but Opus compression is the obvious next step for weak signal.
- One iPhone per server.

## How it's built

| Part | What it does |
|---|---|
| `server/` | Debian container running BlueZ (Bluetooth), oFono (HFP hands-free: the call control) and PulseAudio (the call audio), plus a Python service (`callbridge/`) that exposes it all over a TLS WebSocket on port 8765. |
| `ios/` | Tandem, the iPhone companion for ring sync (SwiftUI + HealthKit). |
| `android/` | Kotlin + Jetpack Compose app. It has a foreground service that holds the connection, full-screen call notifications, a call screen, a dialer and two-way 16 kHz voice audio with echo cancellation. |

Security: the server makes its own certificate and a random access token. The pairing code holds both, and the app pins the certificate's fingerprint, so only your Fold can connect and the traffic is encrypted even on your home Wi-Fi.

Protocol: JSON text frames for control (`state`, `answer`, `hangup`, `dial`, `dtmf`, `take`, `give`) and binary frames for audio (16 kHz mono s16le, 20 ms per frame). See `server/callbridge/server.py`.
