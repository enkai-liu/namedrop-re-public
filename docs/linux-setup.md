# Linux setup (Proxmark3 or unrooted phone)

The main setup is a rooted Pixel 9, which does everything on its own: see the
[main README](../README.md). This page covers the alternative for when you can't root a Pixel.

Here the NFC bump is answered by a **Proxmark3** (Iceman fork) or an **unrooted Android phone**
(tested on a Pixel 9), and the contact exchange runs over AWDL on a **Linux machine** (I use
Ubuntu 24.04) with an **AR9271 USB Wi-Fi adapter**. The card only handles the bump.

The AR9271 works but is slow; [hardware.md](hardware.md#wi-fi-monitor-mode-and-frame-injection)
lists a faster MT7612U option that I haven't verified yet. All commands below run from the repo
root.

## Setup

```bash
git clone https://github.com/enkai-liu/namedrop-re-public.git namedrop-re
cd namedrop-re
./scripts/setup-linux.sh      # apt deps, patch and build OWL, create .venv
./scripts/check-hardware.sh
```

`setup-linux.sh` can be re-run. It patches OWL with `patches/owl-passive-monitor-fallback.patch`,
because the AR9271 only supports passive monitor mode and OWL otherwise exits.

## Running it

### 1. Create an identity

The card, the TLS certificate and the mDNS name are all generated from one identity, so
do this first:

```bash
.venv/bin/python scripts/build-snap-serverinfo.py \
  --header ~/proxmark3/armsrc/Standalone/hf_namedrop_snap.h    # Android: --header ""
```

The private key is saved to `scratchpad/snap-identity.json` (gitignored, mode 0600). Re-running
the script reuses it. `--regenerate` creates a new one, after which you have to rebuild the
card, re-run step 3, and restart the receivers.

The identity ends up in three places that must match:

| File | Used by |
|---|---|
| `hf_namedrop_snap.h` (in your Proxmark3 checkout) | Proxmark3 firmware |
| `android/namedrop-card/.../SnapBlobs.java` (gitignored) | Android app |
| `scratchpad/snap-identity.json` | mDNS name and TLS key |

### 2. Set up the card

**Proxmark3:** follow [firmware/README.md](../firmware/README.md). In short, apply
`patches/proxmark3-standalone-namedrop.patch` to an Iceman checkout, copy in
`firmware/hf_namedrop.c`, set `STANDALONE=HF_NAMEDROP`, then `make && ./pm3-flash-all`.

**Unrooted Android phone:** build and install the app as in
[step 1 of its setup](../android/namedrop-card/README.md#1-build-and-install), and skip steps 2–4
there (root, background grants, the LSPosed hook). Generate `SnapBlobs.java` **on the Linux receiver** (step 1 above) so
both halves share one identity; copy it to the build machine if that's a different computer.
Then arm the card over adb (the app persists this across restarts):

```bash
adb shell am broadcast -p com.namedrop.card -a com.namedrop.card.SET_MODE \
    --es mode emit_cycle --ei on_ms 500 --ei off_ms 2000 --ei nd_per_ad 3 --ez answer_ndef false
```

Keep the app in the foreground: unrooted, it is only a card while on screen. Without the root
engine, the app's ECP payload tells the iPhone to be the reader, since the phone can only be the card.

### 3. Create the TLS certificate

```bash
./scripts/mint-snapkey-cert.sh
```

This writes a self-signed certificate and key to `scratchpad/asquic-keys/`. iOS only checks
that the certificate's public key is the one sent over NFC, so subject and issuer are left
empty, as on a real iPhone. The script fails if the key doesn't match the identity.

### 4. Start AWDL and the receivers

Optional, no hardware needed: `.venv/bin/python scripts/test-receiver.py` checks the QUIC receiver
on loopback.

In three terminals:

```bash
sudo ./scripts/awdl-up.sh                         # AWDL via OWL, Ctrl-C to stop
.venv/bin/python scripts/mdns-advertise.py        # advertises <uuid>._asquic._udp
.venv/bin/python scripts/asquic-receiver.py       # QUIC/HTTP-3 server
```

Both receivers are needed: `asquic-receiver.py` does not do mDNS, and without
`mdns-advertise.py` the iPhone can't find it.

Check that you're discoverable before bumping:

```bash
.venv/bin/python scripts/receiver-preflight.py    # exit 0 = ready
```

If OWL restarts, `awdl0` is recreated and the advertiser silently stops working even though
the process is still running. Restart it and re-run the preflight.

### 5. Bump

**Proxmark3:** unlock the iPhone, hold its top edge to the antenna, and tap Share on the NameDrop
prompt.

**Unrooted Android phone:** keep the iPhone on its home screen with no share sheet open.
Line the phones' NFC antennas up as in [Where to bump](../README.md#where-to-bump).
**Tap, don't park:** touch, lift a few cm, and come back every 3–5 s. Unrooted, the phone can emit the ECP frame or be a card but not both at once, so it alternates
(0.5 s emitting, 2 s listening), and a tap in the wrong window reads as a tag. Expect several taps
per exchange.

Received cards are saved to `received/`. The card sent back is `samples/contact.vcf`; pass
`--vcard` to `asquic-receiver.py` to use your own.
