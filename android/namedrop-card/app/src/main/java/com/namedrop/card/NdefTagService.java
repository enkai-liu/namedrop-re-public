package com.namedrop.card;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;

/**
 * The same card as NameDropHceService, registered for the NDEF Type 4 Tag AIDs only
 * (res/xml/apduservice_ndef.xml), and only while answer_ndef is true: the tag-flow control arm.
 *
 * Why its own component (2026-12-06, always-on): an AID claimed by two services with no preferred
 * service makes the framework open an app chooser ("AID conflict, launch resolver"). GMS claims NDEF
 * whenever Quick Share is up, and in the background we are never the preferred service. With this
 * component disabled the framework refuses NDEF itself ("Can't route NDEF AID" = 6A82), the bytes our
 * answer_ndef=false refusal sent, so the home-screen bump still reaches the peer flow.
 * the project notes
 */
public class NdefTagService extends NameDropHceService {
    private static volatile Boolean applied;

    static void setRegistered(Context c, boolean on) {
        if (c == null) return;
        if (applied != null && applied == on) return;
        try {
            c.getPackageManager().setComponentEnabledSetting(new ComponentName(c, NdefTagService.class),
                    on ? PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                       : PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    PackageManager.DONT_KILL_APP);
            applied = on;
            Probe.line("NDEF AIDs " + (on ? "REGISTERED (NdefTagService on)"
                    : "UNREGISTERED (the framework refuses NDEF with 6A82; no chooser in the background)"));
        } catch (Exception e) {
            Probe.line("NDEF component toggle FAILED: " + e);
        }
    }
}
