# Hardware for the Linux setup

The rooted-Pixel setup needs only the Pixel and an iPhone. Without root, these parts replace the
Pixel (setup in [linux-setup.md](linux-setup.md)). AWDL runs on a **Linux PC or Raspberry Pi**:
macOS can't do this, and stock Android has no API for it.

| Part | Cost | Role |
|---|---|---|
| **Atheros AR9271 USB Wi-Fi** | ~$20 | AWDL. |
| **Proxmark3** *or* an **unrooted Android phone** | ~$50–90 / — | The card. Answers the NFC bump. |
| **Linux PC / Raspberry Pi** | — | Runs OWL and the two receiver processes. |
| **iPhone, iOS 17+** | — | The peer. |

## Wi-Fi: monitor mode and frame injection

OWL needs both.

| Option | Notes |
|---|---|
| **Atheros AR9271 USB adapter** (`ath9k_htc`) | Recommended. Reliable monitor mode + injection. e.g. Alfa AWUS036NHA, TP-Link TL-WN722N **v1 only** (v2/v3 are a different chipset). |
| **Raspberry Pi 3/4 onboard Wi-Fi + [Nexmon](https://github.com/seemoo-lab/nexmon)** | No extra adapter, but you must flash patched firmware. |
| **MediaTek MT7612U USB adapter** (`mt76x2u`) | Faster: dual-band, and active monitor mode, so it can ACK. e.g. Alfa AWUS036ACM. Not yet verified with this repo; pass it with `awdl-up.sh -i`. |

Built-in Wi-Fi, Intel included, won't work: `iwlwifi` doesn't support frame injection.

**2.4 GHz only is fine.** iPhones keep channel 6 in their AWDL rotation alongside 44 and 149.

**Limitations.** `ath9k_htc` has no active monitor mode, so we never ACK and the iPhone keeps
retransmitting. That makes bumps intermittent and slow to connect, and it's why the mDNS
advertiser repeats itself. Contact cards are small enough that it rarely matters. The adapter
also runs hot; a USB extension cable helps.

## NFC: a Proxmark3 as the card

A bump is an ISO-DEP card transaction: after the ECP frames, the iPhone selects the peer as a
card and sends `SELECT-AID`. So whatever answers the bump must be selectable as a card. A
**PN532 can't do this**: it's only a reader, so the iPhone plays the animation and then hangs at
"Keep Holding Nearby to Share". The ACR122U is PN532-based, so it can't either.

Any Proxmark3 that runs the [Iceman fork](https://github.com/RfidResearchGroup/proxmark3)
works. See [../firmware/README.md](../firmware/README.md) to build and flash the standalone
mode.

## NFC: or an unrooted Android phone as the card

An unrooted Android phone can replace the Proxmark3. Host card emulation makes it a
selectable ISO-DEP card, and the reader-mode polling-loop annotation puts the ECP frames on
the air. See [linux-setup.md](linux-setup.md#2-set-up-the-card).

| Requirement | Why |
|---|---|
| Android 15+ (API 35), NFC HCE | The card half. |
| NFC controller that honours `READER_TECH_A_POLLING_LOOP_ANNOTATION` | Without ECP emission, iOS reads the phone as a plain tag. **Tested: Pixel 9** (ST54L, Android 16 and 17). Other phones are untested. |
| No root | The app toggles between emitting and being a card. Only doing both at once needs privilege. |

`./scripts/check-hardware.sh` checks the adapter and toolchain, PASS/FAIL per item.
