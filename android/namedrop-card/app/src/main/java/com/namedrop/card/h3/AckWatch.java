package com.namedrop.card.h3;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

import tech.kwik.core.QuicConnection;
import tech.kwik.core.common.EncryptionLevel;
import tech.kwik.core.common.PnSpace;

/**
 * Answers "has the peer acknowledged everything we sent in the 1-RTT space?" for a Kwik 0.12.1
 * server connection. Kwik has no public API for it, so this reads three private fields:
 *
 *   ServerConnectionImpl.sender            (SenderImpl)
 *   SenderImpl.sendRequestQueue[App]       -> hasRequests() / hasProbe()   (queued, not yet sent)
 *   SenderImpl.recoveryManager
 *     .lossDetectors[PnSpace.App]          -> ackElicitingInFlight()       (sent, not yet acked)
 *
 * Why it matters: QuicConnection.close() is an immediate close. Kwik sends CONNECTION_CLOSE and
 * drops every unacked STREAM frame, so a lost /Exchange reply is never resent. On mosey0
 * (srtt ~258 ms, rttvar ~220 ms ⇒ PTO ~1.2 s) a fixed 1 s close fires before the first resend.
 *
 * Pinned to the Kwik jar in kwik-patch/. If a Kwik upgrade renames these fields, {@link #bind} throws and
 * the receiver falls back to the old fixed delay (and logs it). tools/AckCloseHarness tests this.
 */
final class AckWatch {
    private final Object appQueue;
    private final Method hasRequests, hasProbe;
    private final Object appDetector;
    private final Method ackElicitingInFlight;

    private AckWatch(Object appQueue, Method hasRequests, Method hasProbe, Object appDetector, Method inFlight) {
        this.appQueue = appQueue;
        this.hasRequests = hasRequests;
        this.hasProbe = hasProbe;
        this.appDetector = appDetector;
        this.ackElicitingInFlight = inFlight;
    }

    static AckWatch bind(QuicConnection c) throws ReflectiveOperationException {
        Object sender = field(c, "sender");
        Object queues = field(sender, "sendRequestQueue");
        Object appQueue = Array.get(queues, EncryptionLevel.App.ordinal());
        Object recovery = field(sender, "recoveryManager");
        Object detectors = field(recovery, "lossDetectors");
        Object appDetector = Array.get(detectors, PnSpace.App.ordinal());
        Method inFlight = appDetector.getClass().getDeclaredMethod("ackElicitingInFlight");
        inFlight.setAccessible(true);
        return new AckWatch(appQueue,
                appQueue.getClass().getMethod("hasRequests"),
                appQueue.getClass().getMethod("hasProbe"),
                appDetector, inFlight);
    }

    /** True while anything in the 1-RTT space is queued to send or sent and unacknowledged. */
    boolean pending() throws ReflectiveOperationException {
        return (boolean) hasRequests.invoke(appQueue)
                || (boolean) hasProbe.invoke(appQueue)
                || (boolean) ackElicitingInFlight.invoke(appDetector);
    }

    private static Object field(Object o, String name) throws ReflectiveOperationException {
        for (Class<?> k = o.getClass(); k != null; k = k.getSuperclass()) {
            try {
                Field f = k.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(o);
            } catch (NoSuchFieldException ignored) {
                // keep walking up
            }
        }
        throw new NoSuchFieldException(o.getClass().getName() + "." + name);
    }
}
