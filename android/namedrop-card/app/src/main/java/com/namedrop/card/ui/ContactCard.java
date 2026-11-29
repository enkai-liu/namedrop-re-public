package com.namedrop.card.ui;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;

/**
 * A contact card: the user's own (persisted, written out as the vCard the root engine answers
 * /Exchange with) or one received from an iPhone (parsed from its vCard).
 *
 * The root engine reads {@link #vcfFile} by path, so {@link #parse} must stay free of anything
 * that needs a Context: it runs under app_process as uid 0 too.
 */
public final class ContactCard {
    public String first = "", last = "", phone = "", email = "", org = "", title = "";
    /** JPEG, already square and small (the editor writes 320x320). May be null. */
    public byte[] photoJpeg;

    private static final String PREFS = "my_card";

    public String fullName() {
        return (first.trim() + " " + last.trim()).trim();
    }

    public boolean isEmpty() {
        return fullName().isEmpty();
    }

    public String initials() {
        StringBuilder sb = new StringBuilder();
        if (!first.trim().isEmpty()) sb.appendCodePoint(first.trim().codePointAt(0));
        if (!last.trim().isEmpty()) sb.appendCodePoint(last.trim().codePointAt(0));
        if (sb.length() == 0 && !org.trim().isEmpty()) sb.appendCodePoint(org.trim().codePointAt(0));
        return sb.toString().toUpperCase(Locale.ROOT);
    }

    /** "Title · Company", whichever halves exist. */
    public String subtitle() {
        String t = title.trim(), o = org.trim();
        if (!t.isEmpty() && !o.isEmpty()) return t + " · " + o;
        return t.isEmpty() ? o : t;
    }

    public Bitmap photo() {
        if (photoJpeg == null || photoJpeg.length == 0) return null;
        return BitmapFactory.decodeByteArray(photoJpeg, 0, photoJpeg.length);
    }

    public ContactCard copy() {
        ContactCard c = new ContactCard();
        c.first = first; c.last = last; c.phone = phone; c.email = email; c.org = org; c.title = title;
        c.photoJpeg = photoJpeg;
        return c;
    }

    // ---- persistence (the user's own card) -------------------------------------------------

    public static File vcfFile(Context ctx) {
        return new File(ctx.getFilesDir(), "my-card.vcf");
    }

    private static File photoFile(Context ctx) {
        return new File(ctx.getFilesDir(), "my-photo.jpg");
    }

    public static ContactCard load(Context ctx) {
        SharedPreferences p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        ContactCard c = new ContactCard();
        c.first = p.getString("first", "");
        c.last = p.getString("last", "");
        c.phone = p.getString("phone", "");
        c.email = p.getString("email", "");
        c.org = p.getString("org", "");
        c.title = p.getString("title", "");
        try {
            File f = photoFile(ctx);
            if (f.exists()) c.photoJpeg = Files.readAllBytes(f.toPath());
        } catch (Exception ignored) {
        }
        return c;
    }

    /** Persist, and rewrite the vCard file the engine sends. */
    public void save(Context ctx) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString("first", first.trim())
                .putString("last", last.trim())
                .putString("phone", phone.trim())
                .putString("email", email.trim())
                .putString("org", org.trim())
                .putString("title", title.trim())
                .apply();
        try {
            File pf = photoFile(ctx);
            if (photoJpeg == null) {
                pf.delete();
            } else {
                try (FileOutputStream o = new FileOutputStream(pf)) { o.write(photoJpeg); }
            }
            File vf = vcfFile(ctx);
            if (isEmpty()) {
                vf.delete();
            } else {
                try (FileOutputStream o = new FileOutputStream(vf)) { o.write(toVcard()); }
                // The root engine reads it by path; make sure it is not blocked by mode bits.
                vf.setReadable(true, false);
            }
        } catch (Exception ignored) {
        }
    }

    // ---- vCard 3.0 ---------------------------------------------------------------------------

    public byte[] toVcard() {
        StringBuilder sb = new StringBuilder();
        sb.append("BEGIN:VCARD\r\nVERSION:3.0\r\n");
        sb.append("N:").append(esc(last.trim())).append(';').append(esc(first.trim())).append(";;;\r\n");
        sb.append("FN:").append(esc(fullName())).append("\r\n");
        if (!org.trim().isEmpty()) sb.append("ORG:").append(esc(org.trim())).append(";\r\n");
        if (!title.trim().isEmpty()) sb.append("TITLE:").append(esc(title.trim())).append("\r\n");
        if (!phone.trim().isEmpty()) {
            sb.append("TEL;type=CELL;type=VOICE;type=pref:").append(esc(phone.trim())).append("\r\n");
        }
        if (!email.trim().isEmpty()) {
            sb.append("EMAIL;type=INTERNET;type=pref:").append(esc(email.trim())).append("\r\n");
        }
        if (photoJpeg != null && photoJpeg.length > 0) {
            fold(sb, "PHOTO;ENCODING=b;TYPE=JPEG:" + Base64.getEncoder().encodeToString(photoJpeg));
        }
        sb.append("END:VCARD\r\n");
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static void fold(StringBuilder sb, String line) {
        int i = 0;
        boolean firstChunk = true;
        while (i < line.length()) {
            int n = Math.min(line.length() - i, firstChunk ? 75 : 74);
            if (!firstChunk) sb.append(' ');
            sb.append(line, i, i + n).append("\r\n");
            i += n;
            firstChunk = false;
        }
    }

    private static String esc(String v) {
        return v.replace("\\", "\\\\").replace(",", "\\,").replace(";", "\\;").replace("\n", "\\n");
    }

    private static String unesc(String v) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            if (c == '\\' && i + 1 < v.length()) {
                char n = v.charAt(++i);
                sb.append(n == 'n' || n == 'N' ? '\n' : n);
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /** Split on semicolons that are not backslash-escaped; components are left escaped. */
    private static List<String> components(String v) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            if (c == '\\' && i + 1 < v.length()) {
                cur.append(c).append(v.charAt(++i));
            } else if (c == ';') {
                out.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        out.add(cur.toString());
        return out;
    }

    /** Tolerant parser for what an iPhone sends: grouped properties (item1.EMAIL), folded lines. */
    public static ContactCard parse(byte[] vcf) {
        ContactCard c = new ContactCard();
        String s = new String(vcf, StandardCharsets.UTF_8).replace("\r\n", "\n").replace('\r', '\n');
        s = s.replaceAll("\n[ \t]", "");
        String fn = "";
        boolean phonePref = false, emailPref = false;
        for (String line : s.split("\n")) {
            int colon = line.indexOf(':');
            if (colon <= 0) continue;
            String head = line.substring(0, colon);
            String val = line.substring(colon + 1);
            String[] params = head.split(";");
            String name = params[0];
            int dot = name.lastIndexOf('.');
            if (dot >= 0) name = name.substring(dot + 1);
            name = name.toUpperCase(Locale.ROOT);
            boolean pref = head.toLowerCase(Locale.ROOT).contains("pref");
            switch (name) {
                case "FN":
                    fn = unesc(val).trim();
                    break;
                case "N": {
                    List<String> p = components(val);
                    c.last = p.size() > 0 ? unesc(p.get(0)).trim() : "";
                    c.first = p.size() > 1 ? unesc(p.get(1)).trim() : "";
                    break;
                }
                case "ORG":
                    c.org = unesc(components(val).get(0)).trim();
                    break;
                case "TITLE":
                    c.title = unesc(val).trim();
                    break;
                case "TEL":
                    if (c.phone.isEmpty() || (pref && !phonePref)) {
                        c.phone = unesc(val).trim();
                        phonePref = pref;
                    }
                    break;
                case "EMAIL":
                    if (c.email.isEmpty() || (pref && !emailPref)) {
                        c.email = unesc(val).trim();
                        emailPref = pref;
                    }
                    break;
                case "PHOTO":
                    try {
                        String b64 = val;
                        int comma = val.indexOf("base64,");
                        if (val.startsWith("data:") && comma >= 0) b64 = val.substring(comma + 7);
                        c.photoJpeg = Base64.getMimeDecoder().decode(b64);
                    } catch (Exception ignored) {
                    }
                    break;
                default:
                    break;
            }
        }
        if (c.first.isEmpty() && c.last.isEmpty() && !fn.isEmpty()) {
            int sp = fn.lastIndexOf(' ');
            if (sp > 0) {
                c.first = fn.substring(0, sp);
                c.last = fn.substring(sp + 1);
            } else {
                c.first = fn;
            }
        }
        return c;
    }
}
