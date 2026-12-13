# Proxmark3 standalone mode

A custom [Iceman-fork](https://github.com/RfidResearchGroup/proxmark3) standalone mode. It runs
entirely on the PM3's ARM, because the bump's timing (a 38.66 ms frame-waiting time) is too tight
for a USB round trip.

| File | Mode | Role |
|---|---|---|
| `hf_namedrop.c` | `HF_NAMEDROP` | Hear the iPhone's NameDrop ECP poll, emit NameDrop-TCI and AirDrop-TCI ECP frames back, then act as an ISO-DEP card and run the `com.apple.boop.SNAP` handshake. |
| `hf_namedrop_snap.h` | — | Generated into your Proxmark3 checkout (not in this repo): the pre-computed SNAP blobs `hf_namedrop.c` answers with. |

Part of the [Linux setup](../docs/linux-setup.md). Create your identity first (its step 1), which
writes `hf_namedrop_snap.h` into your Proxmark3 checkout.

## 1. Build into a Proxmark3 checkout

```bash
git clone https://github.com/RfidResearchGroup/proxmark3 ~/proxmark3
cd ~/proxmark3
git apply /path/to/namedrop-re/patches/proxmark3-standalone-namedrop.patch
cp /path/to/namedrop-re/firmware/hf_namedrop.c armsrc/Standalone/

echo "STANDALONE=HF_NAMEDROP" >> Makefile.platform
make clean && make -j
./pm3-flash-all
```

The patch registers `HF_NAMEDROP` in `armsrc/Standalone/Makefile.hal` and `Makefile.inc`.
Only one standalone mode fits on the device at a time.

If the iPhone ever ends up waiting for the PM3 to read it ("Hold closer to share"), try
`ND_PAYLOAD_OWN 1` at the top of `hf_namedrop.c`: instead of echoing the iPhone's ECP payload, the PM3
sends a higher one, which makes the iPhone take the reader role. Untested on hardware.

## 2. Run it

```bash
cd ~/proxmark3 && ./pm3
pm3 --> hw standalone
```

The mode then runs on the ARM and streams `[#]` debug lines. Bump the iPhone against the
PM3 antenna. Afterwards, in the same session:

```
pm3 --> trace list -t 14a
```

Reading the trace:

- **Positive:** iOS selects `A0 00 00 08 58 04 4F 53 45 2E 43 48 2E 01` (`com.apple.boop`), i.e.
  treats us as a peer, then runs the two-activation SNAP handshake. On the iPhone the animation
  completes with a pop and no "Hold Close to Share".
- **Negative:** iOS selects `D2 76 00 00 85 01 01` (NDEF): it reads us as a plain tag.
- **No result:** we never heard the iPhone's ECP frame, or it never polled us. Reposition and retry.

## Licensing

Derived from the Proxmark3 project: **GPL-3.0-or-later**, per the file header, not the repo's MIT license.
