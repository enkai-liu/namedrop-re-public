package com.namedrop.card.h3;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.DataFormatException;
import java.util.zip.GZIPInputStream;
import java.util.zip.Inflater;

/**
 * Decodes an AirDrop /Upload body into files. Pure Java (no android.*), so the Mac harness runs it.
 *
 *   application/x-dvzip  [4-byte BE length][zlib stream] blocks, each inflated and concatenated
 *                        into an ODC ('070707') cpio. This is what a modern Apple sender emits.
 *   application/x-cpio   legacy: a cpio, usually gzip-compressed (stock OpenDrop's sender).
 *
 * The cpio holds `.`, `./<file>`, `./._<file>` (the AppleDouble sidecar, magic 00051607) and
 * TRAILER!!!. We keep the files and drop the AppleDouble sidecars (Finder metadata, quarantine).
 * the project notes; the fixture tools/fixtures/macos-upload-test-txt.dvzip is a
 * real macOS /Upload.
 */
public final class AirDropFiles {
    private AirDropFiles() { }

    /** The cpio inside a dvzip body, or null if the body is not dvzip-framed. */
    public static byte[] dvzipToCpio(byte[] raw) {
        if (raw.length < 6 || (raw[4] & 0xff) != 0x78) return null;   // 4-byte length, then a zlib header
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int off = 0;
        try {
            while (off < raw.length) {
                if (off + 4 > raw.length) return null;
                int len = ((raw[off] & 0xff) << 24) | ((raw[off + 1] & 0xff) << 16) | ((raw[off + 2] & 0xff) << 8) | (raw[off + 3] & 0xff);
                off += 4;
                // High bit set = a STORED block: the next len & 0x7fffffff bytes are raw, not zlib.
                // iOS uses it for data that does not compress (a real iPhone's HEIC, 2026-11-29: 15 zlib
                // + 16 stored 128 KiB blocks). Missing this rejected every photo with a 400.
                if (len < 0) {
                    len &= 0x7fffffff;
                    if (off + len > raw.length) return null;
                    out.write(raw, off, len);
                    off += len;
                    continue;
                }
                if (off + len > raw.length) return null;
                Inflater inf = new Inflater();
                inf.setInput(raw, off, len);
                byte[] buf = new byte[8192];
                while (!inf.finished()) {
                    int n = inf.inflate(buf);
                    if (n == 0 && (inf.needsInput() || inf.needsDictionary())) return null;
                    out.write(buf, 0, n);
                }
                inf.end();
                off += len;
            }
        } catch (DataFormatException e) {
            return null;
        }
        return out.toByteArray();
    }

    /** Body (dvzip, gzip-cpio or plain cpio) to a cpio archive; throws if it is none of those. */
    public static byte[] toCpio(byte[] body) throws IOException {
        if (body.length >= 6 && new String(body, 0, 6, StandardCharsets.US_ASCII).equals("070707")) return body;
        byte[] c = dvzipToCpio(body);
        if (c != null) return c;
        if (body.length >= 2 && (body[0] & 0xff) == 0x1f && (body[1] & 0xff) == 0x8b) {
            try (GZIPInputStream g = new GZIPInputStream(new ByteArrayInputStream(body))) {
                return g.readAllBytes();
            }
        }
        throw new IOException("upload body is not dvzip, gzip-cpio or cpio (" + body.length + " B)");
    }

    /** One extracted entry. */
    public static final class Entry {
        public final String name;
        public final File file;
        public final long size;
        Entry(String name, File file, long size) { this.name = name; this.file = file; this.size = size; }
        @Override public String toString() { return name + " (" + size + " B)"; }
    }

    /**
     * Extract the files of an ODC cpio into dir. Directories are created; AppleDouble `._` sidecars
     * are skipped. Every name is confined to dir: an absolute path or a `..` element is refused.
     */
    public static List<Entry> extract(byte[] cpio, File dir) throws IOException {
        List<Entry> got = new ArrayList<>();
        String root = dir.getCanonicalPath() + File.separator;
        int p = 0;
        while (p + 76 <= cpio.length) {
            String h = new String(cpio, p, 76, StandardCharsets.US_ASCII);
            if (!h.startsWith("070707")) throw new IOException("bad cpio magic at " + p);
            int mode = (int) oct(h, 18, 6);
            int nameSize = (int) oct(h, 59, 6);
            long fileSize = oct(h, 65, 11);
            int nameAt = p + 76, dataAt = nameAt + nameSize;
            if (nameSize < 1 || dataAt + fileSize > cpio.length) throw new IOException("truncated cpio at " + p);
            String name = new String(cpio, nameAt, nameSize - 1, StandardCharsets.UTF_8);
            p = (int) (dataAt + fileSize);
            if (name.equals("TRAILER!!!")) return got;
            String rel = name.startsWith("./") ? name.substring(2) : name;
            if (rel.isEmpty() || rel.equals(".")) continue;
            if (rel.startsWith("/") || ("/" + rel + "/").contains("/../")) throw new IOException("unsafe cpio name " + name);
            String base = rel.substring(rel.lastIndexOf('/') + 1);
            File f = new File(dir, rel);
            if (!f.getCanonicalPath().startsWith(root)) throw new IOException("cpio name escapes " + dir + ": " + name);
            int type = mode & 0170000;
            if (type == 0040000) { f.mkdirs(); continue; }
            if (type != 0100000) continue;                     // links, devices: not something AirDrop sends
            if (base.startsWith("._")) continue;                // AppleDouble sidecar
            File parent = f.getParentFile();
            if (parent != null) parent.mkdirs();
            try (FileOutputStream o = new FileOutputStream(f)) {
                o.write(cpio, dataAt, (int) fileSize);
            }
            got.add(new Entry(rel, f, fileSize));
        }
        throw new IOException("cpio has no TRAILER!!!");
    }

    private static long oct(String h, int at, int len) throws IOException {
        try {
            return Long.parseLong(h.substring(at, at + len), 8);
        } catch (NumberFormatException e) {
            throw new IOException("bad cpio octal field at " + at);
        }
    }
}
