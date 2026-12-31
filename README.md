# iJoyCompanion

Android phone companion for the **iJoyDash** head-unit dashboard. It bridges the phone and the
car over **Bluetooth SPP** (a JSON-line protocol): notifications, time, battery, media metadata & cover
art, music queue / like (Yandex Music), navigation turn prompts, climate control, HU settings, and a
mirror of the trip journal.

> Current version: **v0.38**. Pairs with **iJoyDash v46_18**.
> No Yandex API / token is used — media data comes from the phone's own `MediaSession` and notification
> listener, the same mechanisms the stock apps use.

## Features

- **Status** — connection to the HU, notification access, sender-app whitelist, music app chooser.
- **HU settings** — remote toggles (wheel keys / intercepts / climate / guards / notification popup).
- **Climate** — live readout + remote control (temp / fan / modes / power), gated by the HU.
- **Journal** — trip list + detail mirrored from the HU, **cached locally** so trips are viewable offline;
  syncs on connect.
- **Maintenance** — Bluetooth dashboard updates (`.ijapk`/`.apk`), theme transfer and diagnostics.
- Auto-connect when Bluetooth is already up (no ACL edge needed); event-driven reconnect with backoff.
- Shows its **own version** in the header.

## Requirements

- Android 8+ (minSdk 26), Bluetooth.
- Notification-listener access (for media sessions + notifications), contacts (photos), phone state (network).
- Build toolchain (not bundled): JDK, Android SDK `platforms/android-28` and `build-tools/34.0.0`, Eclipse
  `ecj.jar`, and a local Android debug keystore.

## Build

```bash
export ANDROID_SDK_ROOT=/path/to/android-sdk
export ECJ_JAR=/path/to/ecj.jar
export COMPANION_KEYSTORE=/path/to/debug.keystore
./build.sh
```

aapt2 → ecj → d8 → zipalign → apksigner (no Gradle). The output is `build/iJoyCompanion-v0.38.apk`.
The script uses the standard Android debug alias and passwords; the keystore is not included.
Locally signed builds can only update an installed copy when both use the same signing certificate.

## Protocol

JSON lines over SPP UUID `00001101-0000-1000-8000-00805F9B34FB`. Types include `hello/time/bat/notif/
music/art/queue/like_state/nav/clim/cfg/trips/trip/theme`. Cross-version tolerant (hello + caps).

## License

MIT — see [LICENSE](LICENSE).
