# Flupke 0.9.4, patched for iOS AirDrop's HTTP/3

`flupke-0.9.4-namedrop.jar` = the Maven Central `tech.kwik:flupke:0.9.4` jar with ONE class rebuilt from
the v0.9.4 tag of github.com/ptrd/flupke: `server/impl/Http3ServerConnectionImpl.java` (copy in `src/`).

**The change (search `NAMEDROP PATCH`):** a non-CONNECT request needs only `:method` + `:path`.
Upstream also requires `:scheme` and, for http/https, `:authority` or `Host` (RFC 9114 §4.3.1).
iOS's AirDrop client sends no `:authority` and no `Host`, so upstream aborts every request stream
with H3_MESSAGE_ERROR before the handler runs — the iPhone completes TLS, gets no answer to
`/Hello`, and shows "Waiting…" then "Error Sharing" (measured 2026-11-15 22:06). The Python
receiver relaxes the same check in aioquic (scratchpad/asquic-h3-server.py, `_lenient_validate…`).

Licence: the POM says LGPL-3.0, the GitHub repo LICENSE says GPL-3.0. Private research use.
Rebuild: `./build.sh` (needs the upstream jar + kwik/qpack jars on the classpath; see the script).
