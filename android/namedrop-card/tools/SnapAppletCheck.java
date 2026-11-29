package com.namedrop.card;

import java.io.BufferedReader;
import java.io.InputStreamReader;

/**
 * Desktop driver for {@link SnapApplet} — reads hex APDUs on stdin, one per line, and
 * prints the hex response for each.
 *
 * Deliberately NOT under app/src/main/java: Gradle's default source set is
 * app/src/main/java, so keeping this in tools/ means the test harness never ships inside
 * the APK. It compiles with plain javac against SnapApplet + SnapBlobs, which is possible
 * only because SnapApplet imports nothing from android.*.
 *
 * Driven by scripts/test-snap-applet.py, which feeds the same reader APDUs to this and to
 * its Python mirror of the firmware and demands byte-identical answers. That is what makes
 * the Pixel port inherit the Proxmark3 applet's 13/13 rather than start from zero.
 *
 *   BLANK  = this APDU is not ours (caller falls through to NDEF)
 *   RESET  = clear per-activation state, as onDeactivated() does
 */
public final class SnapAppletCheck {

    public static void main(String[] args) throws Exception {
        SnapApplet applet = new SnapApplet();
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in));
        String line;
        while ((line = in.readLine()) != null) {
            line = line.trim();
            if (line.isEmpty()) {
                continue;
            }
            if (line.equals("RESET")) {
                applet.reset();
                System.out.println("RESET");
                continue;
            }
            byte[] apdu = new byte[line.length() / 2];
            for (int i = 0; i < apdu.length; i++) {
                apdu[i] = (byte) Integer.parseInt(line.substring(i * 2, i * 2 + 2), 16);
            }
            SnapApplet.Result r = applet.dispatch(apdu);
            if (r == null) {
                System.out.println("BLANK");
            } else {
                StringBuilder sb = new StringBuilder();
                for (byte b : r.response) {
                    sb.append(String.format("%02x", b));
                }
                System.out.println(sb);
            }
            System.out.flush();
        }
    }
}
