package com.namedrop.ui;

import android.graphics.Bitmap;

/** What one contact poster shows. Plain data, so the host can build it from a vCard however it likes. */
public final class ContactCard {
    public final String name;
    /** Small line under the name, normally the phone number. May be null. */
    public final String detail;
    /** May be null: the card then draws the initials. */
    public final Bitmap photo;

    public ContactCard(String name, String detail, Bitmap photo) {
        this.name = name == null ? "" : name;
        this.detail = detail;
        this.photo = photo;
    }
}
