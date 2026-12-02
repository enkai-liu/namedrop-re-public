package com.namedrop.card.h3;

import com.dd.plist.NSArray;
import com.dd.plist.NSDictionary;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.zip.Deflater;

/**
 * The file half of AirDrop as the SENDER (2026-11-29): the /Ask body and the /Upload body.
 *
 * Both mirror what a real iPhone sent our receiver in the NFC-initiated file flow
 * (evidence take airdrop-send-bodies-ios, 1796001677-h3-ask):
 * <pre>
 * /Ask  {TransferID:{id:T}, TransferType:{files:{}}, SenderID, BundleID, SenderComputerName,
 *        SenderModelName, Items:[], Files:[{FileName, FileType (UTI), FileSize, FileBomPath "./name",
 *        FileIsDirectory false, ShouldConvertMediaFormats false}], ConvertMediaFormats false}
 * /Upload  headers content-type application/x-dvzip, transferid T, totalbytes (sum of file sizes);
 *          body dvzip
 * </pre>
 * Left out, as in every NameDrop we completed: SenderRecordData + SenderIdentityAuthTag (an
 * Apple-signed identity, Milestone A; an Everyone-mode receiver does not need it) and FileIcon
 * (a JPEG 2000 thumbnail, cosmetic).
 *
 * dvzip = [4-byte BE length][zlib stream] blocks whose inflated bodies concatenate into an ODC
 * ('070707') cpio. A length with the HIGH BIT set is a STORED block of `len & 0x7fffffff` raw bytes;
 * iOS uses it for data that does not compress (a HEIC: 15 zlib + 16 stored 128 KiB blocks), so iOS
 * reads it. Archive layout as a real macOS sender (patches/opendrop-py312-zeroconf-compat.patch, the
 * encoder that landed files on a live iPhone from Linux): '.' dir, then per file './name' + data and
 * its './._name' AppleDouble sidecar, then TRAILER!!! padded to 512 B.
 *
 * Kept free of android.* so tools/ can run it on the desktop (scripts/test-file-send.sh).
 */
public final class AirDropSend {

    /** One file to send. `path` must be readable by the engine (root). */
    public static final class Item {
        public final String path, name, uti;
        public final long size;

        public Item(String path, String name, String uti) {
            this.path = path;
            this.name = safeName(name);
            this.uti = uti == null || uti.isEmpty() ? utiFor(this.name) : uti;
            this.size = new File(path).length();
        }

        @Override
        public String toString() {
            return name + " (" + size + " B, " + uti + ")";
        }
    }

    /** The block size iOS uses (16 stored 128 KiB blocks in its HEIC upload). */
    static final int BLOCK = 128 * 1024;

    private AirDropSend() {
    }

    public static long totalBytes(List<Item> items) {
        long n = 0;
        for (Item i : items) n += i.size;
        return n;
    }

    public static NSDictionary ask(String transferId, String senderId, String computerName, List<Item> items) {
        NSDictionary tid = new NSDictionary();
        tid.put("id", transferId);
        NSDictionary type = new NSDictionary();
        type.put("files", new NSDictionary());
        NSDictionary a = new NSDictionary();
        a.put("TransferID", tid);
        a.put("TransferType", type);
        a.put("SenderID", senderId);
        // Linux's sender used Finder's id and landed on a live iPhone; iOS sends its Photos app id.
        a.put("BundleID", "com.apple.finder");
        a.put("SenderComputerName", computerName);
        a.put("SenderModelName", "iPhone");
        a.put("Items", new NSArray(0));
        NSArray files = new NSArray(items.size());
        for (int k = 0; k < items.size(); k++) {
            Item i = items.get(k);
            NSDictionary f = new NSDictionary();
            f.put("FileName", i.name);
            f.put("FileType", i.uti);
            f.put("FileSize", i.size);
            f.put("FileBomPath", "./" + i.name);
            f.put("FileIsDirectory", false);
            f.put("ShouldConvertMediaFormats", false);
            files.setValue(k, f);
        }
        a.put("Files", files);
        a.put("ConvertMediaFormats", false);
        return a;
    }

    /** Write the /Upload body for `items` to `out` (a file, so a large send never sits in memory). */
    public static void writeDvzip(List<Item> items, File out) throws IOException {
        try (OutputStream o = new BufferedOutputStream(new FileOutputStream(out), 1 << 16)) {
            writeDvzip(items, o);
        }
    }

    public static void writeDvzip(List<Item> items, OutputStream out) throws IOException {
        Blocks b = new Blocks(out);
        long mtime = System.currentTimeMillis() / 1000;
        int ino = 0;
        b.write(cpioHeader(".", 040700, 0, ino++, 2, mtime));   // the iPhone's own: 040700
        byte[] ad = appleDouble();
        for (Item i : items) {
            File f = new File(i.path);
            long size = f.length();
            b.write(cpioHeader("./" + i.name, 0100644, size, ino++, 1, mtime));
            long copied = 0;
            try (InputStream in = new FileInputStream(f)) {
                byte[] buf = new byte[1 << 16];
                int k;
                while ((k = in.read(buf)) > 0) {
                    b.write(buf, 0, k);
                    copied += k;
                }
            }
            if (copied != size) throw new IOException(i.name + " changed while sending (" + copied + " of " + size + " B)");
            b.write(cpioHeader("./._" + i.name, 0100644, ad.length, ino++, 1, mtime));
            b.write(ad);
        }
        byte[] trailer = cpioHeader("TRAILER!!!", 0, 0, ino, 1, 0);
        b.write(trailer);
        long total = b.cpioBytes;
        b.write(new byte[(int) ((512 - total % 512) % 512)]);
        b.finish();
    }

    /** Buffers the cpio stream into BLOCK-sized dvzip blocks: zlib, or STORED when zlib does not help. */
    private static final class Blocks {
        private final OutputStream out;
        private final byte[] buf = new byte[BLOCK];
        private int n;
        long cpioBytes;
        private final Deflater def = new Deflater(6);
        private final byte[] zbuf = new byte[BLOCK + BLOCK / 8 + 64];

        Blocks(OutputStream out) {
            this.out = out;
        }

        void write(byte[] b) throws IOException {
            write(b, 0, b.length);
        }

        void write(byte[] b, int off, int len) throws IOException {
            cpioBytes += len;
            while (len > 0) {
                int k = Math.min(len, BLOCK - n);
                System.arraycopy(b, off, buf, n, k);
                n += k;
                off += k;
                len -= k;
                if (n == BLOCK) flush();
            }
        }

        private void flush() throws IOException {
            if (n == 0) return;
            def.reset();
            def.setInput(buf, 0, n);
            def.finish();
            int z = 0;
            while (!def.finished() && z < zbuf.length) z += def.deflate(zbuf, z, zbuf.length - z);
            if (def.finished() && z < n) {
                be32(z);
                out.write(zbuf, 0, z);
            } else {
                be32(0x80000000L | n);   // STORED: raw bytes, as iOS does for incompressible data
                out.write(buf, 0, n);
            }
            n = 0;
        }

        private void be32(long v) throws IOException {
            out.write((int) (v >>> 24));
            out.write((int) (v >>> 16));
            out.write((int) (v >>> 8));
            out.write((int) v);
        }

        void finish() throws IOException {
            flush();
            def.end();
            out.flush();
        }
    }

    /** ODC cpio header + NUL-terminated name. uid 501 / gid 20, as a real macOS sender. */
    static byte[] cpioHeader(String name, int mode, long size, int ino, int nlink, long mtime) {
        byte[] nb = (name + "\0").getBytes(StandardCharsets.UTF_8);
        boolean trailer = name.equals("TRAILER!!!");
        String h = "070707" + oct(0, 6) + oct(ino, 6) + oct(mode, 6) + oct(trailer ? 0 : 501, 6)
                + oct(trailer ? 0 : 20, 6) + oct(nlink, 6) + oct(0, 6) + oct(mtime, 11) + oct(nb.length, 6)
                + oct(size, 11);
        byte[] hb = h.getBytes(StandardCharsets.US_ASCII);
        byte[] out = new byte[hb.length + nb.length];
        System.arraycopy(hb, 0, out, 0, hb.length);
        System.arraycopy(nb, 0, out, hb.length, nb.length);
        return out;
    }

    private static String oct(long v, int width) {
        String s = Long.toOctalString(v);
        if (s.length() > width) throw new IllegalArgumentException("cpio field overflow: " + v);
        StringBuilder sb = new StringBuilder(width);
        for (int i = s.length(); i < width; i++) sb.append('0');
        return sb.append(s).toString();
    }

    /** Minimal AppleDouble ('._name') sidecar: Finder Info (32 zero bytes) + an empty resource fork. */
    static byte[] appleDouble() {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        int hdr = 4 + 4 + 16 + 2 + 12 + 12;   // 50
        put32(o, 0x00051607);
        put32(o, 0x00020000);
        o.write("Mac OS X        ".getBytes(StandardCharsets.US_ASCII), 0, 16);
        o.write(0);
        o.write(2);
        put32(o, 9);
        put32(o, hdr);
        put32(o, 32);
        put32(o, 2);
        put32(o, hdr + 32);
        put32(o, 0);
        o.write(new byte[32], 0, 32);
        return o.toByteArray();
    }

    private static void put32(ByteArrayOutputStream o, long v) {
        o.write((int) (v >>> 24));
        o.write((int) (v >>> 16));
        o.write((int) (v >>> 8));
        o.write((int) v);
    }

    /** A file name iOS can store: no path, no control characters, never hidden or empty. */
    public static String safeName(String n) {
        String s = n == null ? "" : new File(n).getName().replaceAll("[\\x00-\\x1f/\\\\:]", "_").trim();
        if (s.isEmpty() || s.startsWith(".")) s = "file" + s;
        return s;
    }

    /** The UTI for a file name; public.data when unknown (iOS then offers it to Files). */
    public static String utiFor(String name) {
        int dot = name.lastIndexOf('.');
        String ext = dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
        switch (ext) {
            case "jpg": case "jpeg": return "public.jpeg";
            case "png": return "public.png";
            case "heic": return "public.heic";
            case "heif": return "public.heif";
            case "gif": return "com.compuserve.gif";
            case "webp": return "org.webmproject.webp";
            case "mp4": return "public.mpeg-4";
            case "mov": return "com.apple.quicktime-movie";
            case "m4a": return "com.apple.m4a-audio";
            case "mp3": return "public.mp3";
            case "pdf": return "com.adobe.pdf";
            case "txt": return "public.plain-text";
            case "vcf": return "public.vcard";
            case "zip": return "public.zip-archive";
            case "html": case "htm": return "public.html";
            case "json": return "public.json";
            case "csv": return "public.comma-separated-values-text";
            default: return "public.data";
        }
    }
}
