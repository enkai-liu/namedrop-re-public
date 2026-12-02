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
        check(MdnsPeerWatch.parse(pkt, pkt.length, "00000000-0000-4000-8000-000000000001") == -1, "another UUID -> -1");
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

        System.out.println("File send (NFC-initiated AirDrop, Pixel -> iPhone) -> our receiver:");
        java.util.Random rnd = new java.util.Random(7);
        File src = Files.createTempDirectory("sendsrc").toFile();
        File note = new File(src, "hello.txt");
        Files.write(note.toPath(), "Hello from the Pixel\n".getBytes("UTF-8"));
        File noise = new File(src, "noise.bin");          // incompressible: STORED dvzip blocks
        byte[] nb = new byte[400_000];
        rnd.nextBytes(nb);
        Files.write(noise.toPath(), nb);
        File text = new File(src, "lorem.txt");           // compressible, spans several 128 KiB blocks
        StringBuilder sb = new StringBuilder();
        while (sb.length() < 300_000) sb.append("NameDrop the other way round. ").append(sb.length()).append('\n');
        Files.write(text.toPath(), sb.toString().getBytes("UTF-8"));
        java.util.List<AirDropSend.Item> items = java.util.List.of(
                new AirDropSend.Item(note.getPath(), "hello.txt", null),
                new AirDropSend.Item(noise.getPath(), "noise.bin", null),
                new AirDropSend.Item(text.getPath(), "lorem.txt", "public.plain-text"));
        check(items.get(0).uti.equals("public.plain-text") && items.get(1).uti.equals("public.data"), "UTIs from names");

        java.io.ByteArrayOutputStream dv = new java.io.ByteArrayOutputStream();
        AirDropSend.writeDvzip(items, dv);
        byte[] dvb = dv.toByteArray();
        int stored = 0, zlib = 0;
        for (int p = 0; p + 4 <= dvb.length; ) {
            long len = ((dvb[p] & 0xFFL) << 24) | ((dvb[p + 1] & 0xFFL) << 16) | ((dvb[p + 2] & 0xFFL) << 8) | (dvb[p + 3] & 0xFFL);
            if ((len & 0x80000000L) != 0) { stored++; len &= 0x7fffffffL; } else zlib++;
            p += 4 + (int) len;
        }
        check(stored >= 2 && zlib >= 2, "dvzip mixes STORED (" + stored + ") and zlib (" + zlib + ") blocks");
        byte[] cpio = AirDropFiles.dvzipToCpio(dvb);
        check(cpio.length % 512 == 0, "cpio padded to 512 B (" + cpio.length + ")");
        check(new String(cpio, 0, 76, "US-ASCII").startsWith("070707000000000000040700"), "first entry is '.' 040700, as the iPhone's");

        AtomicReference<java.util.List<AirDropFiles.Entry>> gotFiles = new AtomicReference<>();
        AtomicReference<File> gotDir = new AtomicReference<>();
        NameDropReceiver.onFilesReceived = (d, l) -> { gotDir.set(d); gotFiles.set(l); };
        File tmp = Files.createTempDirectory("sendtmp").toFile();
        NameDropSender.Outcome fo = NameDropSender.runFiles(InetAddress.getByName(host), port,
                "7e671536-d5a0-45d2-82f5-18cf822af8de", ks, pw, items, "Pixel", tmp, s -> System.out.println("      " + s));
        System.out.println("      outcome: " + fo);
        check(fo.hello == 200 && fo.ask == 200 && fo.upload == 200 && fo.ok(), "/Hello /Ask /Upload all 200");
        Thread.sleep(300);
        check(gotFiles.get() != null && gotFiles.get().size() == 3, "receiver decoded 3 files (sidecars dropped)");
        if (gotDir.get() != null) {
            check(Arrays.equals(Files.readAllBytes(new File(gotDir.get(), "hello.txt").toPath()), Files.readAllBytes(note.toPath()))
                    && Arrays.equals(Files.readAllBytes(new File(gotDir.get(), "noise.bin").toPath()), nb)
                    && Arrays.equals(Files.readAllBytes(new File(gotDir.get(), "lorem.txt").toPath()), Files.readAllBytes(text.toPath())),
                    "all three byte-identical after the round trip");
        }
        File[] fasks = out.listFiles((d, n) -> n.endsWith("-h3-ask.body.raw"));
        check(fasks != null && fasks.length >= 1, "receiver saved the file /Ask");
        if (fasks != null && fasks.length >= 1) {
            Arrays.sort(fasks);
            com.dd.plist.NSDictionary fa = null;
            for (File f : fasks) {
                com.dd.plist.NSDictionary d = (com.dd.plist.NSDictionary) com.dd.plist.BinaryPropertyListParser.parse(Files.readAllBytes(f.toPath()));
                if (d.containsKey("Files") && ((com.dd.plist.NSArray) d.get("Files")).count() == 3) fa = d;
            }
            check(fa != null && ((com.dd.plist.NSDictionary) fa.get("TransferType")).containsKey("files"), "/Ask TransferType = files");
            if (fa != null) {
                com.dd.plist.NSDictionary f1 = (com.dd.plist.NSDictionary) ((com.dd.plist.NSArray) fa.get("Files")).objectAtIndex(1);
                check("noise.bin".equals(f1.get("FileName").toJavaObject()) && "./noise.bin".equals(f1.get("FileBomPath").toJavaObject())
                        && ((Number) f1.get("FileSize").toJavaObject()).longValue() == 400_000L
                        && Boolean.FALSE.equals(f1.get("ShouldConvertMediaFormats").toJavaObject()),
                        "Files[] entries shaped like the iPhone's (name, ./bom path, size, no conversion)");
            }
        }
        check(tmp.listFiles().length == 0, "the encoded body is deleted afterwards");
        srv.close();
        System.out.println(pass + "/" + (pass + fail) + " checks passed");
        System.exit(fail == 0 ? 0 : 1);
    }
}
