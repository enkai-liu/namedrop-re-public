package com.namedrop.card;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;

/**
 * The same card as NameDropHceService, registered only for the NDEF Type 4 AIDs
 * (res/xml/apduservice_ndef.xml), and enabled only while answer_ndef is true.
 *
 * A separate component because an AID claimed by two services with no preferred service opens an
 * app chooser, and GMS claims NDEF whenever Quick Share is up. With this component disabled the
 * framework refuses NDEF itself (6A82), so a home-screen bump still reaches NameDrop.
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
