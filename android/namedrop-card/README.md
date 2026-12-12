# `namedrop-card` — NameDrop on an Android phone

This app makes a Pixel do NameDrop with an iPhone. On a rooted Pixel it does everything: the NFC
bump, the AWDL link, the QUIC/HTTP-3 exchange, in both directions, behind one button. On an
unrooted phone it is only the NFC card, and the exchange runs on Linux.

- **Quick start and use (rooted Pixel):** the [main README](../../README.md#quick-start).
- **Unrooted phone + Linux:** [docs/linux-setup.md](../../docs/linux-setup.md).

This page has the full rooted setup, logs, troubleshooting, and how the app works.

```
iPhone ──NFC bump──▶ Pixel: this app's HCE card / reader     SNAP: key 1 + listener UUID
iPhone ◀─AWDL/QUIC─▶ Pixel: mosey0 + our receiver / client   (rooted)   or   Linux + AR9271
```

## Setup

Read the rooting warning at the top of the [main README](../../README.md) first.

### 1. Build and install

From the repo root:

```bash
python3 -m pip install cryptography
python3 scripts/build-snap-serverinfo.py --header ""   # your SNAP identity -> SnapBlobs.java
./scripts/mint-snapkey-cert.sh                         # your _asquic TLS cert, from that identity
./android/namedrop-card/flupke-patch/build.sh          # patched HTTP/3 library
./android/namedrop-card/kwik-patch/build.sh            # patched QUIC library
cd android/namedrop-card && ./gradlew assembleDebug && adb install -r app/build/outputs/apk/debug/app-debug.apk
```

The identity's private key is saved to `scratchpad/snap-identity.json` (gitignored, mode 0600),
and the build copies the TLS keypair (`scratchpad/asquic-keys/`) into the APK, stopping with a
clear message if it is missing. Your identity, keys and the generated `SnapBlobs.java` are all
gitignored. If you regenerate the identity (`--regenerate`), re-run the two identity commands and
rebuild together: the NFC half and the TLS half must match.

### 2. Grant root

On the phone, **Magisk → Superuser → allow "NameDrop Card"**. Magisk v31 does not prompt; without
the grant, Start shows `SU_DENIED`.

### 3. Grant background access

Two grants for always-on NameDrop (both over adb, no root; re-grant after an uninstall):

```bash
adb shell pm grant com.namedrop.card android.permission.WRITE_SECURE_SETTINGS   # NFC reader mode from the background
adb shell appops set com.namedrop.card SYSTEM_ALERT_WINDOW allow                  # the bump animation over other apps
```

Without the first, NameDrop works only while the app is on screen; without the second, a bump in
another app still exchanges cards, with a notification instead of the animation.

### 4. Enable the NFC hook

The APK is also an LSPosed module carrying the NFC hook (Java + a small native library), loaded
into the NFC service at boot. Without it NameDrop still works, on a slower timing with more missed
bumps, and only while the app is on screen if Google Wallet is installed. Tested with Vector v2.2:

1. Magisk → Settings → **Zygisk on**, reboot.
2. Install the Vector **Release** zip in Magisk → Modules → Install from storage, reboot.
3. In the Vector manager → Modules → **NameDrop Card**: enable it and tick
   **`com.google.android.nfc`** in its scope (untick "hide system apps" in the list's menu to see it).
4. Reboot. Reboot again after any app update that changes the module (`xposed/`, `cpp/`): the NFC
   service only loads module code when it starts.

Start then logs `HOOK active rm-listen+gap (LSPosed module)` within a second.

## Logs

`adb logcat -s NDHCE`, or, for anything older than a minute (logcat's buffer is small), the app's
own rolling log: `adb shell run-as com.namedrop.card cat files/logs/namedrop.log`. A good bump in
each direction:

```
iPhone reads us:   [SNAP] iOS pushed its ServerInfo … ANNOUNCING <uuid> … iOS RESUMED our session
                   NAMEDROP PEER …  NAMEDROP RECEIVED <name>
we read iPhone:    READER outcome REDIRECTED … READER outcome RESUMED
                   SEND found <uuid>._asquic._udp … /Hello -> 200 … /Ask -> 200 … /Exchange -> 200
                   NAMEDROP RECEIVED <name>
guard at work:     HOOK_GUARD {"ev":"drop",…,"card_ms":11}
```

To see the iPhone's side, cable it to a Mac and run `sudo ./scripts/iphone-log-collect.sh 2` after
a bump; read `nfcd`, `rapportd` and `sharingd` from the archive with `log show --archive`.

## Troubleshooting

| Symptom | Cause |
|---|---|
| `SU_DENIED` | Grant the app in Magisk → Superuser. |
| `HOOK unavailable: LSPosed/Vector is not installed` | Install Vector and enable the module (see [step 4](#4-enable-the-nfc-hook)). Without the hook it still works, with more misses. |
| `HOOK failed: LSPosed module without its native half` | The module loaded but its native library did not: check the Vector log (`/data/adb/lspd/log/modules_*.log`) for `NDHOOK` lines. The app runs unhooked meanwhile. |
| Start fails with a `NullPointerException` from `IMoseyService.start` | The Wi-Fi hotspot is on. Turn it off. |
| Works in the app, "Hold closer to share" from the home screen | Google Wallet keeps the NFC chip in observe mode when we are not on screen, and observe mode never answers. The LSPosed module refuses observe mode while NameDrop is on (`observe mode forced OFF at arm`); without the module, keep the app open. Reboot after updating the module. |
| `NAMEDROP background reader mode` missing / NameDrop stops when you leave the app | `WRITE_SECURE_SETTINGS` is not granted (see [step 3](#3-grant-background-access)). |
| `LINK_DOWN` then `LINK_UP … (re-raised)` | The system dropped `mosey0`; the engine brings it back by itself in ~3 s. |
| Only `D2760000850101` selects, never boop | iOS reads the Pixel as a plain tag. Check Quick Share is closed and the antennas line up ([Where to bump](../../README.md#where-to-bump)). |
| ServerInfo label `com.apple.airdrop.sharesheet` (248 B) | The iPhone had a share sheet up: it sends a file instead of exchanging cards. |

## How it works

**The bump (NFC).** iOS decides whether a device is a NameDrop peer from the ECP frame it hears in
the reader's polling loop. `EcpEmitter` puts Apple's NameDrop and AirDrop ECP frames into reader
mode's polling-loop annotation (`READER_TECH_A_POLLING_LOOP_ANNOTATION`), alternating 3:1. iOS
acts on the **first** frame it hears when it enters a field, and ignores the Pixel's default
polling frame, so whenever the hook is live the app never lets the default frame on the air.
`NameDropHceService` + `SnapApplet` answer the `com.apple.boop.SNAP` handshake as the card
(SELECT, mirror the reader's ServerInfo, redirect `6A88`, resume), and refuse NFC Forum tag reads
with `6A82` so iOS doesn't settle for a tag.

**Both roles.** After an exchange an iPhone often switches to being the *card*. Our poll then
catches it, and `SnapReader` runs the same handshake as the *reader*. The iPhone's redirect names a
delay (~0.7 s) and keeps card emulation up only ~1.0 s, so the app drops the link at once with
`NfcAdapter.ignore()` and re-finds the phone inside that window. In that role the iPhone is the
QUIC **server**: it announces its own `_asquic` listener on the link, and `MdnsPeerWatch` +
`NameDropSender` connect to it as the client (`/Hello`, `/Ask`, `/Exchange`), presenting our SNAP
key-1 certificate, which the iPhone requires before it answers.

**The link (AWDL, root).** Google already ships AWDL on the Pixel for Quick Share's AirDrop
interop: the `mosey` stack exposes the link as `mosey0`. Ordinary apps can't reach it. The app's
root engine (`root/Engine`, started through Magisk `su` with the APK as its classpath):
- calls `IMoseyService.start()` with the arguments Google's app uses, so `mosey0` comes up with
  Quick Share closed, for as long as the engine holds the Binder token;
- adds an IPv6 rule pointing `mosey0` at its routing table (a link raised this way has no Android
  `Network`, so without the rule every reply fails `ENETUNREACH` and the iPhone shows "Error
  Sharing");
- announces `<listenerUUID>._asquic._udp` on `mosey0` from port 5353, which `mosey_daemon` turns into
  an AWDL service response, and serves it with `h3/NameDropReceiver` (QUIC + HTTP/3).

**A fresh listener UUID per bump.** The listener UUID goes over NFC as SNAP key 2 and is the mDNS
instance the iPhone resolves. With a fixed one, an iPhone that had just exchanged with us answered
from its mDNS cache before its AWDL path was back, failed with "no route", and sat on "Waiting…".
iOS itself uses a new one per bump, so this app does too (`SnapIdentity`): a new UUID each
handshake, announced only from then on, with a TTL-0 goodbye for the previous one. The TLS key
(SNAP key 1) stays the same.

**The NFC hook (root).** Android can't ask for "poll with an annotation AND stay a card": the
framework disables listening in reader mode. The LSPosed module (`xposed/NfcCoexistModule.java` +
`cpp/nd_nfc_hook.cpp`), loaded into `com.google.android.nfc`, rewrites that one discovery
configuration so the Pixel emits and stays a card, and turns the app's listen-only gap into polling
off. It also refuses observe mode while NameDrop is on (Google Wallet would otherwise mute the card
in the background). It acts only while the engine runs (`debug.namedrop.hook=1`); otherwise every
call passes straight through to the stock code.

**Always on (`NameDropService`).** A foreground service owns the engine and the emit cycle
(`CycleDriver`). Reader mode normally belongs to a resumed Activity, but NfcService accepts it from
the background from a caller holding `WRITE_SECURE_SETTINGS`, so `ReaderSlot` calls
`INfcAdapter.setReaderMode` on the binder directly, with its own token and tag callback. Reader mode
is cleared whenever the screen is off or locked: left set, it would turn off card emulation, Wallet
included. The NFC Forum tag AIDs live in a separate service (`NdefTagService`) that is off by
default, so a tag read in the background never opens an app chooser. The engine re-raises `mosey0`
if the system drops it, and the announcer follows the new interface.

**The animation over other apps (`BumpOverlay`).** The home screen's glow and contact poster, in an
overlay window that exists only while a bump animates. An app can't read another app's pixels, so
the glow starts live over the screen (light, dim, and the compositor's blur-behind), and a
screenshot taken by the root engine fades in ~0.3 s later, under the blur, for the ripple at the
pop. The state machine (`ui/IosBump`) is shared with the in-app home screen.

**The QUIC/HTTP-3 stack on Android.** Kwik 0.12.1 + Agent15 4.0 + Flupke 0.9.4, with:
- the EC key and cert loaded through a PKCS12 `KeyStore` (Agent15's PEM path is RSA-only);
- `AndroidKeyExchangeFactory`: X25519 via Conscrypt's `XDH` (Agent15's needs JDK-only APIs);
- `flupke-patch`: accept requests with no `:authority` (iOS sends none);
- `kwik-patch`: advertise `max_udp_payload_size` 1350 (`mosey0`'s MTU drops larger iPhone
  packets) and accept an iPhone's Initial in a datagram under 1200 B;
- close only once the `/Exchange` reply is acknowledged (`h3/AckWatch`);
- a minimal HTTP/3 client for the sender role (`NameDropSender`), since Android has no
  `java.net.http`;
- small stand-ins for JDK classes Kwik and Flupke reference (`java.lang.management`,
  `javax.management`, `java.net.http.HttpHeaders`).

## Tests (desktop, no phone)

```bash
./scripts/test-snap-reader.sh   # SnapReader vs our own SnapApplet, byte-identical to a real iPhone reader
./scripts/test-sender.sh        # an iPhone's captured _asquic announcement; sender <-> receiver over a link-local
```

## The iOS look

`android/namedrop-ui` is a dependency-free Java library that draws the NameDrop animation, sound
and haptics, with a demo app of its own (see its README). The home screen uses it.
