# Flupke 0.9.4, patched for iOS AirDrop's HTTP/3

`flupke-0.9.4-namedrop.jar` is the Maven Central `tech.kwik:flupke:0.9.4` jar with one class rebuilt
from the v0.9.4 tag: `server/impl/Http3ServerConnectionImpl.java` (copy in `src/`).

**The change (search `NAMEDROP PATCH`):** a non-CONNECT request needs only `:method` and `:path`.
Upstream also requires `:scheme` and `:authority` or `Host` (RFC 9114 §4.3.1). iOS sends neither,
so upstream rejects every request and the iPhone shows "Waiting…" then "Error Sharing". The Linux
receiver relaxes the same check in aioquic.

Rebuild: `./build.sh` (needs the upstream jar and the kwik/qpack jars; see the script).
License: LGPL-3.0, like Flupke.
