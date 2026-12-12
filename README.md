# namedrop-re

An implementation of Apple's NameDrop protocol on a rooted Pixel 9. Bump an iPhone against the
Pixel and the two phones exchange contact cards, in both directions, from one button. The same
bump can send or receive files (NFC-initiated AirDrop). Once started, NameDrop stays on like on an
iPhone: bump from the home screen or any app, and the animation plays over whatever is on screen.
Everything runs on the phone: NFC, Google's built-in AWDL stack, and the QUIC/HTTP-3 exchange.

https://github.com/user-attachments/assets/15ed99de-e87d-4f65-9167-f80e8ceb8592

> [!WARNING]
> This needs a rooted phone. Use one you can afford to lose.
> - Unlocking the bootloader **wipes the phone**.
> - Root can break Google Wallet and banking apps, and weakens the phone's security.
> - Leave automatic updates off while patched.
> - **Never relock the bootloader with a patched image.**

Can't or don't want to root? The bump can also be answered by a Proxmark3 or an unrooted Android phone,
with the exchange running on a Linux machine with a USB Wi-Fi adapter. That setup is slower and
takes more parts; see [docs/linux-setup.md](docs/linux-setup.md).

## How it works

```
ECP   iPhone polls with a NameDrop ECP frame; we answer with NameDrop-TCI and AirDrop-TCI
      frames, which makes iOS treat us as a peer instead of a tag
SNAP  iOS selects the boop applet and both sides exchange ServerInfo. Ours carries
      key 1 (our P-256 public key) and key 2 (our listenerUUID)
UI    iPhone shows the NameDrop prompt; the user taps Share
mDNS  iPhone resolves <listenerUUID>._asquic._udp to our link-local address
QUIC  iPhone connects to [fe80::...]:60192, ALPN h3, TLS 1.3, no SNI
TLS   iOS accepts our certificate because its public key matches key 1
HTTP3 POST /Hello, POST /Ask, POST /Exchange (their vCard in, ours out)
```

After an exchange the iPhone often switches to being the NFC card, and the roles flip: the Pixel
reads it, and connects to the iPhone's own `_asquic` listener as the QUIC client.

<details>
<summary>Terms</summary>

| Term | Meaning |
|---|---|
| ECP | Apple's extension to ISO 14443-A polling: a frame sent before any card is selected that says what kind of reader this is. See [docs/ecp-frame.md](docs/ecp-frame.md). |
| TCI | Three bytes in an ECP frame that identify the type: `01 00 01` NameDrop, `01 00 00` AirDrop. |
| ISO-DEP | ISO 14443-4, the card protocol that carries APDUs. |
| boop AID | The applet iOS selects for a peer: `A0 00 00 08 58 04 4F 53 45 2E 43 48 2E 01`. "boop" is Apple's name. |
| SNAP | `com.apple.boop.SNAP`, the CBOR-over-APDU handshake on that applet. |
| ServerInfo | The CBOR map each side sends during SNAP. Key 1 is a P-256 public key, key 2 is a listenerUUID. |
| listenerUUID | The instance name of the `_asquic._udp` service iOS looks up after the bump. |
| AWDL | Apple Wireless Direct Link, the Wi-Fi link mDNS and QUIC run over. [OWL](https://github.com/seemoo-lab/owl) is an open implementation. |

</details>

More in [Protocol notes](#protocol-notes) below, and the app side in
[android/namedrop-card/README.md](android/namedrop-card/README.md#how-it-works).

## What you need

- A **Pixel 9**, bootloader unlocked and rooted with Magisk. Other Pixels with Google's `mosey`
  AWDL stack probably work, but are untested. Read the warning at the top first.
- [Vector](https://github.com/JingMatrix/Vector) (the maintained LSPosed) for the NFC hook.
  Recommended, not required: see [step 4](android/namedrop-card/README.md#4-enable-the-nfc-hook) of the app setup.
- An **iPhone** (tested on iOS 26.6.x).
- A computer with `adb`, the Android SDK, JDK 17 (Android Studio's bundled JBR works), and
  Python 3 with `cryptography`.

**Tested on:** Pixel 9 (Android 17), Magisk v31.1, against iPhones on iOS 26.6.x. In the last test
run, six bumps in a row each completed a full bidirectional exchange, about one every five seconds.

## Quick start

```bash
git clone https://github.com/enkai-liu/namedrop-re-public.git namedrop-re && cd namedrop-re
python3 -m pip install cryptography
python3 scripts/build-snap-serverinfo.py --header "" && ./scripts/mint-snapkey-cert.sh   # your identity + TLS cert
./android/namedrop-card/flupke-patch/build.sh && ./android/namedrop-card/kwik-patch/build.sh
cd android/namedrop-card && ./gradlew assembleDebug && adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Then, on the phone:

1. Allow **NameDrop Card** in Magisk → Superuser.
2. Run the two `adb` grants that keep NameDrop on in the background.
3. Recommended: enable the app as an LSPosed module in Vector, for fewer missed bumps.

The details for each, and what to re-run if you regenerate your identity, are in the app's
[Setup](android/namedrop-card/README.md#setup).

## Using it

### Where to bump

NFC reaches only a few centimetres, so the two phones' antennas must overlap.

- **iPhone:** antenna at the top edge. **Pixel 9:** just below the camera bar.
- Hold the Pixel on top, back to back, with the bottom of its camera bar at the iPhone's top edge.
- Thick or metal cases, magnetic wallets and ring holders can block it.
- Nothing happening? Pull the phones apart and bump again, shifting a centimetre or two if needed.

### Contacts

1. Open **NameDrop Card**, set your card with **Edit** (it needs a phone number or an email: an
   iPhone keeps only cards that carry one), and tap **Start NameDrop**. **NameDrop then stays on,
   like on an iPhone:** close the app, use any other app or the home screen, and bump. It runs from a
   foreground service ("NameDrop is on" notification, with **Stop**), only while the screen is on and
   unlocked, and comes back after a reboot.
2. iPhone: unlocked, AirDrop on **Contacts Only** (the default) or Everyone, any screen **without a
   share sheet up** (a share sheet makes it the *sender* of a file: see [Files](#files)).
3. Bump the phones as in [Where to bump](#where-to-bump). Tap **Share** on the iPhone when NameDrop appears. The Pixel shows the iPhone's card; **Save to
   Contacts** keeps it. **Receive Only** works on either phone, as between two iPhones: the Pixel
   sends its card only after you tap Share, and shows "Contact Shared" when the iPhone chose Receive
   Only.
4. Bump again whenever you like. Exchanges back to back work.

Keep **Quick Share closed** (split screen counts: Google Play services then takes the NFC card slot
and answers the bump itself) and the **Wi-Fi hotspot off** (it blocks the AWDL link).

### Files

The same bump also moves files, as NFC-initiated AirDrop. Switch the home screen to **Files**.

- **iPhone → Pixel:** on the iPhone, share something, tap AirDrop, keep the share sheet open and
  bump. There is no prompt on either phone; the file lands in `Download/AirDrop`.
- **Pixel → iPhone:** tap **Send a file…** (or Android Share → **NameDrop to iPhone**), then bump an
  iPhone on its home screen and accept on the iPhone.

### When it doesn't work

See [Logs](android/namedrop-card/README.md#logs) and
[Troubleshooting](android/namedrop-card/README.md#troubleshooting) in the app's README.

## Protocol notes

### AWDL on a Pixel

Pixels already speak AWDL: Google's Quick Share uses it for AirDrop interop, through a stack
called `mosey` that exposes the link as `mosey0`. Apps can't use it, but root can. We raise the
link by calling Google's `IMoseyService` directly, announce our `_asquic` instance on it, add the
routing rule the link is missing, and run the QUIC/HTTP-3 receiver in Java on the phone.
Details in [android/namedrop-card/README.md](android/namedrop-card/README.md#how-it-works).

### No Apple trust needed

iOS doesn't validate a certificate chain. It accepts any certificate whose public key matches
the one sent in ServerInfo key 1, and since you generated that key, a self-signed certificate
works. No Apple ID, keychain extraction, or Mac is involved.

### Why not a PN532

The bump needs a device that acts as an NFC card. A PN532 can only be a reader, so the iPhone
shows the NameDrop animation and then waits at "Keep Holding Nearby to Share" indefinitely.
Android's host card emulation is a card, and an ordinary app can send ECP frames by briefly
switching to reader mode. More in [docs/hardware.md](docs/hardware.md).

### What isn't fully tested

The firmware change that first got iOS to select the boop applet changed three things at
once: it added the NameDrop-TCI frame, stopped answering iOS's NDEF read, and sent fewer ECP
frames per burst. I haven't isolated which of these matters, and haven't tried swapping the
order of the two frames. [firmware/hf_namedrop.c](firmware/hf_namedrop.c) lists the tests
that would.

## Layout

```
android/     namedrop-card: the Pixel app (NFC card and reader; as root also AWDL + QUIC)
             namedrop-ui: the NameDrop animation library the app's "iOS" look uses
scripts/     identity and cert generation, tests; for the Linux setup also AWDL, receivers, preflight
docs/        Linux setup, hardware notes, ECP frame reference
firmware/    Proxmark3 standalone mode for the Linux setup (GPL-3.0)
patches/     Flupke patch; for the Linux setup an OWL patch and a Proxmark3 Makefile patch
samples/     the contact card the Linux receiver sends back
```

Code comments refer to test runs by name (e.g. `asquic-quic-connect-20260814`). Those captures
aren't published; the comment states the result.

## Prior art

| Layer | Project |
|---|---|
| AWDL | [seemoo-lab/owl](https://github.com/seemoo-lab/owl) |
| NFC ECP | [kormax/apple-enhanced-contactless-polling](https://github.com/kormax/apple-enhanced-contactless-polling) |
| Proxmark3 | [RfidResearchGroup/proxmark3](https://github.com/RfidResearchGroup/proxmark3) |
| QUIC / HTTP-3 | [ptrd/kwik](https://github.com/ptrd/kwik) + [ptrd/flupke](https://github.com/ptrd/flupke) on Android, [aiortc/aioquic](https://github.com/aiortc/aioquic) on Linux |

## License

MIT, see [LICENSE](LICENSE). `firmware/hf_namedrop.c` is GPL-3.0-or-later, per its header.
`patches/flupke-0.9.4-no-authority.patch` and `android/namedrop-card/flupke-patch/src/` modify
Flupke and are LGPL-3.0, like Flupke; `android/namedrop-card/kwik-patch/build.sh` patches Kwik
(LGPL-3.0) at build time.

This is experimental research software for exchanging contacts between devices you own.
Apple, AirDrop and NameDrop are trademarks of Apple Inc. This project is not affiliated with
or endorsed by Apple.
