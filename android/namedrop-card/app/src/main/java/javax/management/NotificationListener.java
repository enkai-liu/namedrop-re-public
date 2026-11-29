package javax.management;
/* Android-compat shim: ART lacks this JDK API; Kwik/Flupke (the native NameDrop receiver) reference it.
 * Minimal, server-path-only. See com/namedrop/card/h3/README.md. */
public interface NotificationListener { void handleNotification(Notification notification, Object handback); }
