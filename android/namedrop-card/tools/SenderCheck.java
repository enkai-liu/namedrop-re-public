package com.namedrop.card.h3;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.DatagramSocket;
import java.nio.file.Files;
import java.security.KeyStore;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Desktop check for the Pixel's sender side (2026-11-29), no hardware:
 *  1. MdnsPeerWatch.parse on the iPhone's real `_asquic` announcement captured on mosey0;
 *  2. NameDropSender -> NameDropReceiver over a SCOPED link-local (fe80::1%lo0, like %mosey0), with the
 *     same SNAP keystore the APK ships: /Hello, /Ask, /Exchange, both cards crossing.
 * Not covered (Kwik's server cannot ask for one): that our client certificate is presented. Only the
 * iPhone shows that (/Hello 200 vs silence). Driven by scripts/test-sender.sh.
 */
public final class SenderCheck {
    static int pass = 0, fail = 0;

    static void check(boolean ok, String what) {
        if (ok) pass++; else fail++;
        System.out.println((ok ? "  ok   " : "  FAIL ") + what);
    }

    public static void main(String[] a) throws Exception {
        File res = new File(a[0]);       // app/src/main/resources/namedrop
        File fixture = new File(a[1]);   // tools/fixtures/iphone-asquic-announce-20261129.bin
        String host = a.length > 2 ? a[2] : "fe80::1%lo0";

        System.out.println("mDNS: the iPhone's own announcement (run 6, mosey0 ring capture):");
        byte[] pkt = Files.readAllBytes(fixture.toPath());
        check(MdnsPeerWatch.parse(pkt, pkt.length, "7e671536-d5a0-45d2-82f5-18cf822af8de") == 59169,
                "SRV port of 7e671536-…._asquic._udp = 59169 (sharingd's listener)");
        check(MdnsPeerWatch.parse(pkt, pkt.length, "7E671536-D5A0-45D2-82F5-18CF822AF8DE") == 59169, "case-insensitive");
        check(MdnsPeerWatch.parse(pkt, pkt.length, "5d1c2a7e-93b0-4c6e-8f21-3a9e4b70c6d2") == -1, "another UUID -> -1");
        check(MdnsPeerWatch.parse(pkt, 40, "7e671536-d5a0-45d2-82f5-18cf822af8de") == -1, "truncated -> -1, no throw");

        System.out.println("Sender -> our receiver over " + host + ":");
        char[] pw = "snap".toCharArray();
        KeyStore ks;
        try (InputStream c = new FileInputStream(new File(res, "snapkey-cert.pem"));
             InputStream k = new FileInputStream(new File(res, "snapkey-key.pem"))) {
            ks = NameDropReceiver.keyStore(c, k, pw);
        }
        byte[] rxCard = "BEGIN:VCARD\r\nVERSION:3.0\r\nFN:Receiver Side\r\nEND:VCARD\r\n".getBytes();
        byte[] txCard = "BEGIN:VCARD\r\nVERSION:3.0\r\nFN:Sender Side\r\nEND:VCARD\r\n".getBytes();
        NameDropReceiver.setCard(rxCard, "Receiver Side", "rx@example.com", "Receiver");
        AtomicReference<byte[]> got = new AtomicReference<>();
        NameDropReceiver.onCardReceived = (n, v) -> got.set(v);
        int port;
        try (DatagramSocket s = new DatagramSocket(0)) { port = s.getLocalPort(); }
        File out = Files.createTempDirectory("sendercheck").toFile();
        var srv = NameDropReceiver.serve(port, ks, pw, "7e671536-d5a0-45d2-82f5-18cf822af8de", out);

        NameDropSender.Outcome o = NameDropSender.run(InetAddress.getByName(host), port,
                "7e671536-d5a0-45d2-82f5-18cf822af8de", ks, pw, txCard, "Sender Side", "tx@example.com",
                "Pixel", s -> System.out.println("      " + s));
        System.out.println("      outcome: " + o);
        check(o.hello == 200, "/Hello 200");
        check(o.ask == 200, "/Ask 200");
        check(o.exchange == 200, "/Exchange 200");
        check(o.peerVcard != null && Arrays.equals(o.peerVcard, rxCard), "got the receiver's card back");
        check("Receiver Side".equals(o.peerName), "peer name from FullName");
        Thread.sleep(300);
        check(got.get() != null && Arrays.equals(got.get(), txCard), "receiver got the sender's card");
        File[] ask = out.listFiles((d, n) -> n.endsWith("-h3-ask.body.raw"));
        check(ask != null && ask.length == 1, "receiver saved exactly one /Ask body");
        if (ask != null && ask.length == 1) {
            String s = new String(Files.readAllBytes(ask[0].toPath()), "ISO-8859-1");
            check(s.contains("7E671536-D5A0-45D2-82F5-18CF822AF8DE") && s.contains("exchange") && s.contains("vcf"),
                    "/Ask carries SenderID = peer UUID (upper) and TransferType exchange/vcf");
        }
        srv.close();
        System.out.println(pass + "/" + (pass + fail) + " checks passed");
        System.exit(fail == 0 ? 0 : 1);
    }
}
