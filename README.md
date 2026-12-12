# Tandem

Your **iPhone's calls, texts and notifications on your Galaxy Z Fold 7**, using your home server as the bridge. The Fold's own calls and notifications carry on as normal, so one phone shows both.

```
                ┌ calls ─────── Bluetooth HFP (car-kit) ┐
 iPhone (EE) ───┼ texts ─────── Bluetooth MAP           ├──▶ ZimaOS server ──Wi-Fi or Tailscale (TLS)──▶ Fold 7 app
                └ notifications Bluetooth LE (ANCS)     ┘
```

There are two ways to connect, and the app switches between them by itself:

- **Direct mode** (both phones with you): the Fold talks to the iPhone itself over Bluetooth, like a smartwatch. No server, no Wi-Fi. See [Direct mode](#direct-mode-both-phones-with-you).
- **Home server mode** (iPhone left at home): the server below talks to the iPhone, and the Fold reaches the server from anywhere over Tailscale.

In home server mode, the server connects to the iPhone the way a car stereo and a smartwatch do. iOS doesn't let apps read other apps' notifications or your texts, so Bluetooth accessory profiles are the only way in:

| | What works | Limits (set by iOS) |
|---|---|---|
| **Calls** | Rings on the Fold, answer/decline/dial, call audio on the Fold | The iPhone rings too |
| **Texts** | SMS and most iMessages arrive in the **Texts** tab and as notifications; reply from the notification or the app | Sent from the Fold as an SMS. No photos, no group chats, recent messages only |
| **Notifications** | Every iPhone app's notifications, with their buttons (e.g. Clear, Accept); swipe away to clear on the iPhone | No replying to WhatsApp etc. from the notification |

## What you need

- The ZimaOS server **within Bluetooth range of where the iPhone sits at home** (same room or the next one).
- Bluetooth on the server. Most ZimaBoards don't have it, so plug in a USB Bluetooth dongle. Pick one that works with Linux, such as a TP-Link UB500 or any Realtek RTL8761B-based dongle.
- Tailscale on the Fold if you want calls while you're away from home. The server already runs it.

## 1. Put the project on GitHub

The code lives in `dlegion98/tandem` (renamed from `callbridge`). Two workflows run on every push to `main`:

- **Server image**: builds `ghcr.io/dlegion98/tandem-server:latest`. After the first build, open GitHub → your profile → Packages → `tandem-server` → Package settings and **change visibility to Public**. Otherwise ZimaOS can't pull it unless you log in.
- **Android app**: builds the APK and publishes it as a GitHub Release.

### Signing key (do this once, so updates install over the top)

```bash
keytool -genkeypair -v -keystore tandem.jks -alias tandem -keyalg RSA -keysize 4096 -validity 36500
base64 -i tandem.jks | pbcopy   # macOS: copies it to the clipboard
```

In the repo, go to Settings → Secrets and variables → Actions and add `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS` (`tandem`) and `KEY_PASSWORD`. Keep `tandem.jks` safe and don't commit it.

## 2. Run the server on ZimaOS

1. Plug in the Bluetooth dongle.
2. In ZimaOS, go to App Store → **Custom Install** → Import, and paste `docker-compose.yml`. You can also run `docker compose up -d` over SSH.
3. Open the app's logs. You should see `starting bridge` and a **pairing QR code**. If you see `no Bluetooth adapter found`, the dongle isn't detected.

The container runs its own BlueZ, so if ZimaOS itself ever starts a Bluetooth service, turn that off.

## 3. Pair the iPhone with the server

Over SSH on the server:

```bash
docker exec tandem tandem-btpair     # opens a 3-minute pairing window
```

On the iPhone, go to **Settings → Bluetooth** and tap **Tandem**, then tap **Pair**. When iOS asks, **allow "Show Notifications"** (this is what shares your texts) and "Sync Contacts". From then on the server reconnects to the iPhone on its own whenever it's in range.

Also on the iPhone, check **Settings → Accessibility → Touch → Call Audio Routing** is set to **Automatic**.

**Texts:** if you missed the prompt, go to **Settings → Bluetooth → ⓘ next to Tandem** and turn on **Show Notifications**.

**Notifications (all apps):** these come over Bluetooth LE, which iOS treats as a second connection:

1. Run `docker exec tandem tandem-btpair` again.
2. On the iPhone, in **Settings → Bluetooth**, a second **Tandem** may appear under Other Devices. Tap it and pair. If iOS asks to **allow Tandem to receive your notifications**, tap Allow.
3. In the app, the **Alerts** tab should say *Connected to your iPhone*.

The server logs `iPhone notifications connected` when this works. This is the part most likely to need tweaking for your iPhone and dongle, so send me the logs if it doesn't connect.

## 4. Set up the Fold

1. Install the APK: download [`apk/Tandem.apk`](apk/Tandem.apk) from the repo (it's rebuilt automatically on every change), or get it from the latest Release. After that, update from inside the app: the **Calls** tab has an update card, and the app tells you when a new version is out. If Tandem is allowed superuser in KernelSU, updates install silently; otherwise Android asks you to confirm.
2. Open Tandem → **Scan QR code**, and scan the QR from the container logs. To see it again, run `docker exec tandem tandem-pair`.
3. Tap every button under **Finish setup**: microphone, notifications, contacts, full-screen calls and background running.
4. Samsung kills background apps aggressively. Go to **Settings → Battery → Background usage limits → Never sleeping apps** and add **Tandem**.

The status card should show **Home server: Connected**, plus **Connected** next to iPhone calls, Texts and Notifications.

If you used CallBridge before: the app has a new package name, so uninstall CallBridge, then install Tandem and scan the QR code again. On ZimaOS, remove the old `callbridge` container and install from the new `docker-compose.yml`; then forget "CallBridge" on the iPhone and pair "Tandem".

## Battery

Tandem keeps one quiet connection open and only wakes the radio for actual calls, texts and notifications, plus an occasional keep-alive. In **Settings › Battery**:

- **Automatic** (default): normal, switching to battery saver whenever the phone's Power saving is on.
- **Normal:** keep-alive every 90 seconds; notices a dropped connection quickly.
- **Battery saver:** keep-alive every 4 minutes, slower reconnect attempts (up to 10 minutes apart), lowest Bluetooth power, and update checks once a day.
- **Pause home server when iPhone is nearby** (on by default): while the iPhone is connected directly it's with you, so the server link is dropped and picked up again when the iPhone goes out of range.

Direct mode always uses low-power Bluetooth advertising and a slow connection interval once connected. Calls, texts and notifications still arrive instantly in every mode.

## Direct mode (both phones with you)

1. Install the app (step 4 above, without the server pairing).
2. Open the **Alerts** tab and turn on **Connect directly to my iPhone**. Allow **Nearby devices** when asked.
3. On the iPhone, go to **Settings → Bluetooth**. Your Fold appears under **Other Devices**; tap it and pair. When iOS asks whether the Fold may **receive your notifications**, tap **Allow**.
4. The card should say **Connected**. From now on the iPhone reconnects whenever the phones are near each other.

What you get in direct mode:

- **Every iPhone notification** on the Fold, with its buttons, and swipe-to-clear.
- **iPhone calls ring on the Fold** (full screen, with the caller's name) with **Answer** and **Decline**. Answering picks up on the iPhone, so the call audio stays on the iPhone or on earbuds connected to it. Getting the audio onto the Fold needs Bluetooth features Samsung switches off; that's the next thing to try, using your root.
- **Texts** arrive as notifications (from Messages). Replying from the Fold works in home server mode only for now.

If the Fold doesn't show up on the iPhone, turn the switch off and on again and keep the Alerts tab open while you look.

## Ring sync (RingConn on both phones)

The RingConn ring only pairs to one phone at a time, and its app allows one account per phone. Tandem shares the ring's
data between them: heart rate, resting heart rate, SpO2, breathing rate, steps, active calories and sleep stages, both
ways, between Health Connect on the Fold and Apple Health on the iPhone. It goes through the home server, which needs
nothing extra (and works for this even without the Bluetooth dongle).

1. **Fold:** Settings › **Ring sync** › **Turn on ring sync**, and allow everything.
2. **iPhone:** install **Tandem** from **TestFlight**. GitHub signs it with your Apple Developer account and uploads every
   build (`.github/workflows/testflight.yml`; it needs the four secrets listed at the top of that file, and an app record for
   `com.dlegion.tandem` in App Store Connect). SideStore installs don't work for this, because SideStore can't add HealthKit when
   it re-signs, so Apple Health access fails with "Missing com.apple.developer.healthkit entitlement".
3. On the Fold tap **Pair iPhone**; in Tandem on the iPhone tap **Scan**, point it at the code and allow Health access.

From then on it runs by itself. The Fold syncs every 15 minutes (hourly in battery saver) over its own short connection,
so it keeps working in direct mode while the main server connection is paused. The iPhone syncs when RingConn writes
new data, when you open Tandem, and on iOS's background refresh. Each phone only sends what RingConn wrote on it, so it
doesn't matter which phone the ring is paired to.

- **Steps counted twice?** Pick the source order in Health › Steps › Data Sources & Access on the iPhone, and in
  Health Connect › App priority on the Fold.
- **Not shared:** HRV (the two platforms use different HRV measures) and skin temperature (Apple Health doesn't let apps write it).

Protocol: a ring-only WebSocket connection (`{"type":"auth","token":...,"ring":"fold"|"iphone"}`) with `ring_push` /
`ring_pull`; see `server/tandem/ring.py`. Tests: `cd server && python -m pytest -q tests/test_ring.py`.

## Using it

The app has four tabs. On the cover screen they sit along the bottom; unfolded, they move to a rail on the left and screens use the extra width.

- **Calls:** recent iPhone calls (missed ones in red), with call and text buttons, and a keypad. Status pills at the top show what's connected.
- **Texts:** conversations with search, a contact picker for new texts, and long-press to copy. Unfolded, the list and the chat sit side by side.
- **Alerts:** what's on the iPhone right now, with its buttons, **Clear all**, and **Mute app**.
- **Settings:** direct mode, home server pairing, notification options, a permissions checklist, Material You colours, updates and the setup guide.

**Which app is it from?** Tandem matches each iPhone app to its Android version on the Fold. Notifications show that app's icon, and tapping one (or **Open WhatsApp**, **Open Gmail**…) opens it. iPhone Messages and Phone open Tandem's own Texts and Calls tabs; Mail, Calendar, Maps and Music open the Fold's default app of that kind. If an app isn't on the Fold, **Find app** searches the Play Store. Matching uses a list of popular apps, the same app ID on both stores, or an installed app with the same name.

**Direct mode extras:** the iPhone's **battery level** shows in the status bar, the Calls tab and the tile. When music plays on the iPhone, a **Now Playing** card in Alerts and a media notification let you play/pause, skip and change the volume.

**History:** Alerts › History keeps iPhone notifications, searchable, even after you clear them. In **Settings › Notification history**, choose how long to keep them (1 day, 1 week, 30 days, 3 months, 1 year or forever; 30 days to start). History survives app updates, is included in your phone's backup (together with call history and settings, never the server pairing code), and can be **exported** to a JSON file and **imported** back, for example after a reset.

**Quiet hours** (Settings › Notifications): iPhone notifications and texts arrive silently between the times you pick; calls still ring.

**Widget:** long-press the home screen › Widgets › Tandem for an "iPhone at a glance" widget: connection, battery, unread texts and missed calls.

**If something goes wrong:** after a crash, the Calls tab shows a banner with **Share report**; any time, use Settings › Help & diagnostics › **Share diagnostics**. Reports include the app version, phone model, connection status, recent errors and Tandem's own log only.

There's also a Quick Settings tile called **iPhone**: it shows whether the iPhone is connected and turns direct mode on or off.

- **Incoming call:** the Fold rings full-screen. Answer it and the audio comes to the Fold.
- **Answering on the iPhone instead:** the server hands the audio back to the iPhone automatically.
- **During a call:** use Mute, Speaker or Keypad (for menus), or **Move call to iPhone**. If you answered on the iPhone, use **Take here** to move the call to the Fold.
- **Outgoing calls:** use the keypad in the app. Tapping a phone number anywhere and choosing **Call via iPhone** also works.
- **Away from home:** keep Tailscale on and the app connects through the server's Tailscale address automatically.

## Travelling with both phones

The server can't reach the iPhone when it's in your bag. Set up EE's "forward when unreachable" once, on the iPhone:

```
*62*07XXXXXXXXX#    ← your Vodafone number; dial it and press call
#62#                ← turns it off again
```

When you travel, switch the iPhone off or put it in Airplane Mode, and EE forwards calls straight to the Fold. Check with EE how forwarded calls are charged when you're abroad.

## Limitations of this first version

- The iPhone also rings. Use a Focus mode on it if that bothers you.
- Everything goes through the home server, so the iPhone has to be at home, within Bluetooth range of it. A direct Fold-to-iPhone mode for when both phones are with you is the next step.
- Messages notifications from the iPhone are hidden while texts are connected, so you don't get each one twice.
- Audio is sent uncompressed (about 256 kbit/s each way). That's fine on Wi-Fi and 4G/5G, but Opus compression is the obvious next step for weak signal.
- One iPhone per server.

## How it's built

| Part | What it does |
|---|---|
| `server/` | Debian container running BlueZ (Bluetooth), oFono (HFP hands-free: the call control), obexd (MAP: texts) and PulseAudio (the call audio), plus a Python service (`tandem/`) that also reads iPhone notifications over ANCS and exposes it all over a TLS WebSocket on port 8765. |
| `ios/` | Tandem for iPhone: the ring sync companion (SwiftUI + HealthKit), built by CI for SideStore. |
| `android/` | Kotlin + Jetpack Compose app. A foreground service holds the connection; it shows full-screen call notifications, mirrored iPhone notifications and conversation notifications with Reply. There's a call screen, a dialer, a texts screen and an alerts screen, plus two-way 16 kHz voice audio with echo cancellation. |

Security: the server makes its own certificate and a random access token. The pairing code holds both, and the app pins the certificate's fingerprint, so only your Fold can connect and the traffic is encrypted even on your home Wi-Fi.

Protocol: JSON text frames for control (calls: `state`, `answer`, `hangup`, `dial`, `dtmf`, `take`, `give`; notifications: `notifs`, `notif`, `notif_removed`, `notif_action`; texts: `messages`, `message`, `send_text`, `read`) and binary frames for audio (16 kHz mono s16le, 20 ms per frame). See `server/tandem/server.py`.
