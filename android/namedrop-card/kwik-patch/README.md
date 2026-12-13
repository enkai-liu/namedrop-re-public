# Kwik 0.12.1, patched

`kwik-0.12.1-namedrop.jar` is the Maven Central `tech.kwik:kwik:0.12.1` jar with three changes.
Rebuild with `./build.sh`, which checks the upstream SHA-1s and verifies each patch with `javap`.

1. **Advertise `max_udp_payload_size` 1350, not 1500** (`TransportParameters`, both
   `sipush 1500` → `sipush 1350`; `MAX=…` for another value). `mosey0` silently loses full-size
   iPhone packets, so with 1500 the `/Ask` never arrived. 1350 keeps every iPhone packet within what
   the link carries.
2. **Accept an Initial in a datagram under 1200 B** (`InitialPacketMinimumSizeFilter`,
   `sipush 1200` → `0`; `MIN_INITIAL=…`). An iPhone can split its ClientHello into a 1042 B and a
   1200 B datagram; stock Kwik drops the first and never answers. (The Linux receiver pads such datagrams
   for aioquic instead: `scripts/test-receiver.py`.)
3. **Cap the probe-timeout backoff at 2^1** (`RecoveryManager` rebuilt from Kwik's sources jar,
   `Math.pow(2, ptoCount)` → `Math.pow(2, Math.min(ptoCount, 1))`; `PTO_EXP=…`). On `mosey0` our
   packets can stop getting through for seconds, and uncapped probe gaps grew to 5–10 s after the
   path recovered. Test: `scripts/test-sender.sh`.

A `files()` jar has no POM, so `app/build.gradle.kts` lists Kwik's runtime deps (hkdf, siphash).
License: LGPL-3.0 (Kwik).
