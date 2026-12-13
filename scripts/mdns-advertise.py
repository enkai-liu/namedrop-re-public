#!/usr/bin/env python3
"""Advertise us on awdl0 so a bump can find us: publishes `<bonjourListenerUUID>._asquic._udp` from
snap-identity.json, matching the UUID the card hands over. Run it alongside
scripts/asquic-receiver.py.

Run (needs owl up on awdl0):
  sudo ./scripts/awdl-up.sh
  .venv/bin/python scripts/mdns-advertise.py -i awdl0
"""
import argparse
import ipaddress
import json
import logging
import os
import sys
import time

import ifaddr
from zeroconf import IPVersion, ServiceInfo, Zeroconf

REPO = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))

# Must match asquic-receiver.py's --port. 60192 is the port a real iPhone advertised.
ASQUIC_PORT = 60192

# Seconds between mDNS re-announcements; see the main loop.
ANNOUNCE_INTERVAL = 2.0


def link_local_ipv6(interface):
    """The interface's IPv6 address. awdl0 has nothing else -- no IPv4, no global prefix."""
    for adapter in ifaddr.get_adapters():
        if adapter.name == interface:
            for ip in adapter.ips:
                if ip.is_IPv6:
                    # ip.ip is (addr, flowinfo, scope_id); the record carries the bare address
                    return ipaddress.IPv6Address(ip.ip[0])
    return None


def listener_uuid():
    """The SNAP bonjourListenerUUID the card hands the phone over NFC."""
    ident = os.path.join(REPO, "scratchpad", "snap-identity.json")
    try:
        with open(ident) as fh:
            return json.load(fh)["bonjour_listener_uuid"]
    except (OSError, KeyError, ValueError) as exc:
        sys.exit("no SNAP identity at %s (%s) -- run scripts/build-snap-serverinfo.py" % (ident, exc))


def asquic_record(uuid, addr):
    """`<listenerUUID>._asquic._udp`, as a real device publishes it: uppercase instance name, empty
    TXT, SRV target = our hostname, priority/weight 0.
    """
    return ServiceInfo(
        "_asquic._udp.local.",
        "%s._asquic._udp.local." % uuid.upper(),
        addresses=[addr.packed],
        port=ASQUIC_PORT,
        properties={},  # the real one carries a single zero-length TXT string
        server="%s.local." % uuid,
    )


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("-i", "--interface", default="awdl0")
    ap.add_argument("-v", "--verbose", action="store_true", help="DEBUG-level logging")
    args = ap.parse_args()
    logging.basicConfig(
        level=logging.DEBUG if args.verbose else logging.INFO,
        format="%(asctime)s %(levelname)-7s %(name)s: %(message)s",
    )

    addr = link_local_ipv6(args.interface)
    if addr is None:
        sys.exit("%s has no IPv6 address -- is owl running?" % args.interface)
    uuid = listener_uuid()

    zc = Zeroconf(interfaces=[str(addr)], ip_version=IPVersion.V6Only)
    info = asquic_record(uuid, addr)
    zc.register_service(info)
    logging.info("ADVERTISING %s", info.name)
    logging.info("  server %s  port %d  address %s  TXT empty", info.server, info.port, addr)

    # Re-announce on a timer instead of answering each query once. We inject through a passive
    # monitor vif, so there are no ACKs or retransmits, and a single answer sent while the iPhone is
    # in an AWDL power-save window is lost. Repeating is our only retransmit.
    logging.info("re-announcing every %.1fs. Ctrl+C to stop.", ANNOUNCE_INTERVAL)
    try:
        while True:
            time.sleep(ANNOUNCE_INTERVAL)
            try:
                zc.update_service(info)
            except Exception as exc:  # a re-announce failing must never kill the advertiser
                logging.debug("re-announce failed: %s", exc)
    except KeyboardInterrupt:
        pass
    finally:
        zc.unregister_all_services()
        zc.close()


if __name__ == "__main__":
    main()
