# Kwik 0.12.1, patched: advertise max_udp_payload_size 1350, accept short Initials, cap the PTO backoff

**Patch 3 (2026-12-06): the probe-timeout backoff is capped at 2^1.** `RecoveryManager` is rebuilt from
Kwik's own sources jar (`kwik-0.12.1-sources.jar`, SHA-1 checked) with `Math.pow(2, ptoCount)` →
`Math.pow(2, Math.min(ptoCount, 1))` (both uses), then swapped into the jar. Stock Kwik doubles the probe
timeout on every probe with no ceiling. On `mosey0` our packets can stop reaching the iPhone for seconds
while its packets still reach us; the gaps grew to 5–10 s, so a path that had come back sat idle until the
next probe (one `/Ask` took 19 s). Capped, probes level off at about 0.6–2 s. Test: `scripts/test-sender.sh`
(outage arm: +65 ms capped vs +1640 ms stock). Evidence: `evidence take pixel-mosey0-oneway-stalls-20261206`.
`PTO_EXP=…` for another cap.

**Patch 2 (2026-11-28): `InitialPacketMinimumSizeFilter`'s `sipush 1200` becomes `0`**, so the server
accepts an Initial in a datagram under 1200 B. An iPhone sent its ClientHello as a 1042 B + 1200 B
pair. Stock Kwik discarded the 1042 B one on every retransmit, never answered, and the bump stalled
with no QUIC peer. Test: `scripts/test-short-initial.sh` (replays the captured datagrams; stock 0/1,
patched 1/1). Evidence: `evidence take pixel-short-initial-stall-20261128`.

## Patch 1: max_udp_payload_size 1350 (not 1500)


`kwik-0.12.1-namedrop.jar` = the Maven Central `tech.kwik:kwik:0.12.1` jar with ONE class byte-patched:
`tech/kwik/core/impl/TransportParameters.class`, whose two constructors initialise
`maxUdpPayloadSize` with `sipush 1500`. Both become `sipush 1350`. That is the
`max_udp_payload_size` transport parameter our server **advertises**, i.e. the largest UDP payload
the iPhone may send us. Kwik exposes no setting for it.

**Why (measured 2026-11-20, a second iPhone, `evidence take pixel-mtu-stall-20261120-225406`):**
NFC handshake ✅, QUIC handshake ✅, `/Hello` ✅, then **no `/Ask`, ever**. pcap on `mosey0`: every
2 s keepalive (29 B) from the iPhone arrived, and each of our ACKs grew by 2 B, one new gap per
round. The iPhone's data packets were being lost while its small packets got through. One 1367 B
packet arrived (the tail of the 4166 B `/Ask`); the full-size ones never did, nor their resends.
`mosey0` has MTU 1450 (≤ 1402 B UDP payload), Apple's `awdl0` 1484 (≤ 1436 B), and the kernel counts
0 drops, so the loss is upstream of the tap. Advertising 1350 (below the 1367 that demonstrably
arrives) keeps every iPhone packet inside what `mosey0` carries. **Verified the same night:** full
exchange with that iPhone, its largest packet exactly 1350 B, 126/126 delivered.

The first iPhone never hit this: its `/Ask` arrived in every session. Why it sends smaller packets
is unknown (iOS version? cached path MTU?).

Rebuild: `./build.sh` (`MAX=…` / `MIN_INITIAL=…` for other values). The script checks the upstream
SHA-1, asserts exactly two `sipush 1500` before patching, and verifies with `javap` after. A
`files()` jar has no POM, so `app/build.gradle` lists Kwik's runtime deps (hkdf, siphash) by hand.
Licence: LGPL-3.0 (Kwik). Private research use.
