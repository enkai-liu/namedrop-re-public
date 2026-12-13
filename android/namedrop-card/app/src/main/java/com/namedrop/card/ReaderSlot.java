package com.namedrop.card;

import android.app.Activity;
import android.content.Context;
import android.nfc.NfcAdapter;
import android.nfc.Tag;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;

/**
 * Where the emitter's reader-mode calls go (one global slot in NfcService).
 *
 * {@link ActivitySlot}: the public NfcAdapter.enableReaderMode(Activity, ...). Needs a resumed
 * Activity, and is dropped when it pauses.
 *
 * {@link BinderSlot}: a raw INfcAdapter.setReaderMode transaction with our own token and callback.
 * NfcService accepts it from the background because we hold WRITE_SECURE_SETTINGS (granted over
 * adb, no root), and never resets it when the app leaves the foreground. Unlike the uid-0
 * RootEmitter, it keeps everything the app's emitter does.
 *
 * Codes from framework-nfc.jar (NFC APEX 372038780): INfcAdapter.setReaderMode = 15,
 * IAppCallback.onTagDiscovered = 1. Both fields are hidden API, so they're constants here;
 * re-check after an NFC module update.
 */
abstract class ReaderSlot {
    abstract void enable(int flags, Bundle extras) throws Exception;

    abstract void disable() throws Exception;

    /** For NfcAdapter.ignore() after a reader-role redirect. */
    abstract NfcAdapter adapter();

    abstract String name();

    static final class ActivitySlot extends ReaderSlot {
        final Activity activity;
        final NfcAdapter nfc;

        ActivitySlot(Activity a, NfcAdapter n) {
            activity = a;
            nfc = n;
        }

        @Override void enable(int flags, Bundle extras) {
            nfc.enableReaderMode(activity, EcpEmitter.TAG_CALLBACK, flags, extras);
        }

        @Override void disable() {
            nfc.disableReaderMode(activity);
        }

        @Override NfcAdapter adapter() {
            return nfc;
        }

        @Override String name() {
            return "activity";
        }
    }

    static final class BinderSlot extends ReaderSlot {
        static final String DESC = "android.nfc.INfcAdapter";
        static final int TX_SET_READER_MODE = 15;
        static final String CB_DESC = "android.nfc.IAppCallback";
        static final int CB_ON_TAG_DISCOVERED = 1;

        private final String pkg;
        private final NfcAdapter nfc;
        private final IBinder service;
        private final IBinder token = new Binder();
        /** Stands in for IAppCallback.Stub (hidden): a discovered tag goes to EcpEmitter's callback. */
        private final Binder callback = new Binder() {
            @Override
            protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
                if (code == CB_ON_TAG_DISCOVERED) {
                    try {
                        data.enforceInterface(CB_DESC);
                        Tag t = data.readTypedObject(Tag.CREATOR);
                        if (t != null) EcpEmitter.TAG_CALLBACK.onTagDiscovered(t);
                    } catch (Exception e) {
                        Probe.line("EMIT bg tag callback THREW: " + e);
                    }
                    return true;
                }
                if (code >= FIRST_CALL_TRANSACTION && code <= LAST_CALL_TRANSACTION) return true;
                try {
                    return super.onTransact(code, data, reply, flags);
                } catch (Exception e) {
                    return false;
                }
            }
        };

        BinderSlot(Context ctx) throws Exception {
            pkg = ctx.getPackageName();
            nfc = NfcAdapter.getDefaultAdapter(ctx);
            if (nfc == null) throw new IllegalStateException("no NfcAdapter");
            // ServiceManager.getService is greylisted (unsupported, still allowed at targetSdk 35).
            IBinder b = (IBinder) Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class).invoke(null, "nfc");
            if (b == null) throw new IllegalStateException("no 'nfc' service");
            if (!DESC.equals(b.getInterfaceDescriptor()))
                throw new IllegalStateException("nfc service is " + b.getInterfaceDescriptor());
            service = b;
            if (ctx.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                throw new IllegalStateException("WRITE_SECURE_SETTINGS not granted: adb shell pm grant "
                        + pkg + " android.permission.WRITE_SECURE_SETTINGS");
            }
        }

        private void transact(int flags, Bundle extras) throws Exception {
            Parcel d = Parcel.obtain(), r = Parcel.obtain();
            try {
                d.writeInterfaceToken(DESC);
                d.writeStrongBinder(token);
                d.writeStrongBinder(flags == 0 ? null : callback);   // disableReaderMode passes null
                d.writeInt(flags);
                d.writeTypedObject(extras, 0);
                d.writeString(pkg);
                service.transact(TX_SET_READER_MODE, d, r, 0);
                r.readException();
            } finally {
                d.recycle();
                r.recycle();
            }
        }

        @Override void enable(int flags, Bundle extras) throws Exception {
            transact(flags, extras);
        }

        @Override void disable() throws Exception {
            transact(0, null);
        }

        @Override NfcAdapter adapter() {
            return nfc;
        }

        @Override String name() {
            return "background";
        }
    }
}
