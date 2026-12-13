#!/usr/bin/env python3
"""Loopback test of scripts/asquic-receiver.py, no hardware. Run with the Linux setup's .venv:

  .venv/bin/python scripts/test-receiver.py

An aioquic client sends iOS-shaped requests (no :authority) through a UDP relay that strips the
zero padding off its Initial datagrams, so they arrive short, as one iPhone sends them. Checks:
  - the handshake completes over short Initials, and doesn't with aioquic's stock handling (control);
  - /Exchange answers 200 with our card and a Handle: the email, else the phone number;
  - the receiver closes the connection once the /Exchange reply is acked.
Needs scratchpad/asquic-keys from scripts/mint-snapkey-cert.sh.
"""
import asyncio
import os
import plistlib
import ssl
import subprocess
import sys
import tempfile

from aioquic.asyncio import connect
from aioquic.asyncio.protocol import QuicConnectionProtocol
from aioquic.h3.connection import H3_ALPN, H3Connection
from aioquic.h3.events import DataReceived, HeadersReceived
from aioquic.quic.configuration import QuicConfiguration
from aioquic.quic.events import ConnectionTerminated

REPO = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
RECEIVER = os.path.join(REPO, "scripts", "asquic-receiver.py")
CERT = os.path.join(REPO, "scratchpad", "asquic-keys", "snapkey-cert.pem")
KEY = os.path.join(REPO, "scratchpad", "asquic-keys", "snapkey-key.pem")
TMP = tempfile.mkdtemp(prefix="test-receiver-")


def start_receiver(port, vcard, stock_initials=False):
    """Run the receiver in a child process; stock_initials undoes its short-Initial padding."""
    code = (
        "import asyncio, importlib.util, logging, sys\n"
        "logging.basicConfig(level=logging.INFO, format='%(asctime)s %(message)s')\n"
        f"spec = importlib.util.spec_from_file_location('rx', {RECEIVER!r})\n"
        "rx = importlib.util.module_from_spec(spec); spec.loader.exec_module(rx)\n"
        + ("rx.QuicServer.datagram_received = rx._datagram_received\n" if stock_initials else "")
        + f"sys.argv = ['rx', '--host', '127.0.0.1', '--port', '{port}', '--cert', {CERT!r},"
        f" '--key', {KEY!r}, '--vcard', {vcard!r}]\n"
        "asyncio.run(rx.main())\n"
    )
    return subprocess.Popen([sys.executable, "-u", "-c", code],
                            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)


class Relay(asyncio.DatagramProtocol):
    """Forwards client <-> receiver, stripping the zero padding after the client's Initial packets."""

    def __init__(self, target):
        self.target, self.client, self.shortest = target, None, None

    def connection_made(self, transport):
        self.transport = transport

    def datagram_received(self, data, addr):
        if addr == self.target:
            if self.client:
                self.transport.sendto(data, self.client)
            return
        self.client = addr
        if data and data[0] & 0xF0 == 0xC0:   # QUIC v1 Initial
            data = data.rstrip(b"\x00")
            self.shortest = len(data) if self.shortest is None else min(self.shortest, len(data))
        self.transport.sendto(data, self.target)


class Client(QuicConnectionProtocol):
    def __init__(self, *a, **k):
        super().__init__(*a, **k)
        self.h3 = H3Connection(self._quic)
        self.waiters, self.bodies, self.status = {}, {}, {}
        self.closed = asyncio.Event()

    def quic_event_received(self, ev):
        if isinstance(ev, ConnectionTerminated):
            self.closed.set()
        for e in self.h3.handle_event(ev):
            if isinstance(e, HeadersReceived):
                self.status[e.stream_id] = dict(e.headers).get(b":status")
            if isinstance(e, DataReceived):
                self.bodies[e.stream_id] = self.bodies.get(e.stream_id, b"") + e.data
            if getattr(e, "stream_ended", False) and e.stream_id in self.waiters:
                self.waiters.pop(e.stream_id).set_result(None)

    async def post(self, path, obj):
        sid = self._quic.get_next_available_stream_id()
        # Like iOS: :scheme https and no :authority.
        self.h3.send_headers(sid, [(b":method", b"POST"), (b":scheme", b"https"), (b":path", path.encode())])
        self.h3.send_data(sid, plistlib.dumps(obj, fmt=plistlib.FMT_BINARY), end_stream=True)
        fut = asyncio.get_running_loop().create_future()
        self.waiters[sid] = fut
        self.transmit()
        await asyncio.wait_for(fut, 5)
        body = self.bodies.get(sid)
        return self.status[sid], plistlib.loads(body) if body else None


async def exchange(rx_port, vcard, stock_initials=False):
    proc = start_receiver(rx_port, vcard, stock_initials)
    await asyncio.sleep(2.0)
    loop = asyncio.get_running_loop()
    relay_t, relay = await loop.create_datagram_endpoint(lambda: Relay(("127.0.0.1", rx_port)),
                                                        local_addr=("127.0.0.1", rx_port + 1))
    cfg = QuicConfiguration(is_client=True, alpn_protocols=H3_ALPN, verify_mode=ssl.CERT_NONE)
    r = {"handshake": False, "closed": False}

    async def session():
        async with connect("127.0.0.1", rx_port + 1, configuration=cfg, create_protocol=Client,
                           wait_connected=True) as c:
            r["handshake"] = True
            await c.post("/Hello", {"id": {"id": "T"}, "featureFlags": 3, "contextType": {"unknown": {}}})
            r["exchange"] = await c.post("/Exchange", {"TransferID": {"id": "T"}, "FullName": "Test",
                                                       "VCardData": b"BEGIN:VCARD\r\nEND:VCARD\r\n"})
            await asyncio.wait_for(c.closed.wait(), 7)
            r["closed"] = True

    try:
        await asyncio.wait_for(session(), 15)
    except Exception as e:
        r["error"] = repr(e)
    finally:
        relay_t.close()
        proc.terminate()
        log = proc.communicate(timeout=5)[0]
    r["shortest"] = relay.shortest
    r["close_line"] = next((l.split("*** ", 1)[-1].rstrip(" *") for l in log.splitlines() if "closing the QUIC" in l), "")
    return r


def card(name, lines):
    path = os.path.join(TMP, name)
    with open(path, "w") as fh:
        fh.write("BEGIN:VCARD\nVERSION:3.0\n" + "".join(l + "\n" for l in lines) + "END:VCARD\n")
    return path


async def main():
    # aioquic reports the control arm's abandoned connection attempt on exit; that's expected.
    asyncio.get_running_loop().set_exception_handler(lambda loop, ctx: None)
    passed = []

    def check(ok, what):
        passed.append(bool(ok))
        print(("  ok   " if ok else "  FAIL ") + what)

    both = card("both.vcf", ["FN:Email And Phone", "EMAIL:a@example.com", "TEL:+15550000000"])
    r = await exchange(47201, both)
    check(r["shortest"] is not None and r["shortest"] < 1200,
          f"the client's Initials arrive short ({r['shortest']} B)")
    check(r["handshake"], "the handshake completes over short Initials")
    status, body = r.get("exchange", (None, None))
    check(status == b"200" and body and body.get("VCardData"), "/Exchange -> 200 with our card")
    check(body and body.get("Handle") == {"email": {"_0": "a@example.com"}}, "the Handle is our email")
    check(r["closed"] and "reply acked" in r["close_line"], f"closed once the reply was acked ({r['close_line']})")

    r = await exchange(47203, both, stock_initials=True)
    check(not r["handshake"], "control, stock aioquic: no handshake over short Initials")

    r = await exchange(47205, card("phone.vcf", ["FN:Phone Only", "TEL:+15551234567"]))
    status, body = r.get("exchange", (None, None))
    check(body and body.get("Handle") == {"phone": {"_0": "+15551234567"}}, "a phone-only card sends a phone Handle")

    # The receiver saved the test client's card; don't leave it in received/.
    saved = os.path.join(REPO, "received", "RECEIVED-Test.vcf")
    if os.path.exists(saved):
        os.remove(saved)

    print(f"{sum(passed)}/{len(passed)} checks passed")
    sys.exit(0 if all(passed) else 1)


asyncio.run(main())
