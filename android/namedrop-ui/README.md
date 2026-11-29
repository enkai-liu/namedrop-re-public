# namedrop-ui — the NameDrop animation, sound and haptics, on their own

Separate from `android/namedrop-card` on purpose. Nothing here touches NFC, AWDL or the network.

- `ui/` — the library. Java, plain `android.*`, **no dependencies**. This is what `namedrop-card` takes.
- `demo/` — a throwaway app that hosts the library and fires fake events. Never ships.
- `tools/preview_shader.py` — numpy copy of the shader + timeline; renders a contact sheet from any
  screenshot so the look can be tuned without an emulator. Keep its numbers in step with the Java.

## Run on the emulator

Needs **SDK Platform 35** installed (SDK Manager; the emulator image itself can be API 37) and a
**JDK between 17 and 23** for Gradle 8.10.2. Current Android Studio bundles JDK 25, which this Gradle
refuses: in Studio pick "Use JVM 21" when asked; from a terminal point `JAVA_HOME` at a JDK 21, e.g.

```bash
export JAVA_HOME="$HOME/Library/Java/JavaVirtualMachines/jbr-21.0.11/Contents/Home"   # where Studio put it
./gradlew :demo:installDebug
~/Library/Android/sdk/platform-tools/adb shell am start -n com.namedrop.ui.demo/.DemoActivity
```

Or open this folder in Android Studio and press Run with the `demo` configuration.
Gradle and AGP versions are kept identical to `android/namedrop-card` on purpose; do not upgrade one alone.

## Fake events

Buttons along the bottom of the demo, or from a terminal:

```bash
adb shell am broadcast -p com.namedrop.ui.demo -a com.namedrop.ui.demo.EVENT --es e auto
```

`e` = `auto` (bump, then handshake 0.6 s later) · `bump` · `handshake` · `waiting` · `received` ·
`failed` · `dismiss` · `grid` (checkerboard backdrop: shows the warp exactly).
The `-p` is required; without it the broadcast is implicit and silently dropped.

## Integrating (namedrop-card side)

The whole surface is `com.namedrop.ui.NameDropUi`. Create a `NameDropView`, add it full-size to an
Activity or an overlay window, and call:

| Call | When |
|---|---|
| `onBumpStarted(Bitmap backdrop, ContactCard mine)` | first boop SELECT |
| `onHandshakeComplete()` | SNAP handshake done |
| `onWaiting()` | after the user taps Share / Receive Only |
| `onCardReceived(ContactCard theirs)` | `/Exchange` delivered a vCard |
| `onFailed(String message)` | timeout, link loss, cancel |
| `dismiss()` | done; wait for `Listener.onDismissed()` before removing the view |

Main thread only. `backdrop` is a still of the current screen; the view never captures the screen itself.
Taps come back through `NameDropUi.Listener`; the UI changes nothing on a tap by itself.

Gradle: add `include(":ui")` with `project(":ui").projectDir = file("../namedrop-ui/ui")` to
namedrop-card's `settings.gradle.kts`, add `id("com.android.library") version "8.6.1" apply false` to its
root `build.gradle.kts`, and `implementation(project(":ui"))` to `app/build.gradle.kts`.

Minimal wiring (this is all `DemoActivity` does, minus the fake events):

```java
NameDropView overlay = new NameDropView(context);
rootLayout.addView(overlay, new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)); // topmost child
NameDropUi ui = overlay;
ui.setListener(new NameDropUi.Listener() { /* onShare, onReceiveOnly, onCancel, onDone, onDismissed */ });

ui.onBumpStarted(screenshotBitmap, new ContactCard("My Name", "+1 ...", myPhotoOrNull));
ui.onHandshakeComplete();
ui.onCardReceived(new ContactCard(fullName, phone, photoOrNull));
ui.dismiss();
```

What the host has to supply, because the library deliberately does none of it:

- **The screenshot.** `onBumpStarted` wants a `Bitmap` of the current screen. The view never captures.
- **The main thread.** Post from the HCE service; do not call the UI inside `processCommandApdu()`
  (project notes).
- **A bridge from the receiver.** `NameDropReceiver` runs as a separate root process and only logs;
  `onCardReceived` needs its `FullName` / `VCardData` delivered to the app process.
- **Where the view lives.** An Activity works today. Showing it over other apps needs an overlay
  window; the view itself does not care which.
- **Sound follows the ring/notification volume** (`USAGE_ASSISTANCE_SONIFICATION`) and haptics use a
  notification-class usage so they still play when the host is not the foreground app.
  `overlay.feedback().soundEnabled / hapticsEnabled` turn them off.

The demo's card names and numbers are placeholders. Nothing in `ui/` depends on `demo/`.

## Tuning

Every animated value is computed in one method, `NameDropView.frame()`, from seconds-since-bump and
seconds-since-pop. Timing constants are at the top of that class. Sound is synthesised in
`NameDropFeedback` (`synthSwell`, `synthHit`); haptics are in `charge()` and `pop()`.

Reference timeline, measured from the iPhone recordings (60 fps):

| t from start | what |
|---|---|
| 0 – 1.3 s | screen blurs and dims slightly, soft glow at the top edge; quiet rising sound |
| ~1.3 s | pop: loud short hit; white dome grows from the top centre and shoves content down |
| +0.10 – 0.40 s | ring with a colour fringe travels down to about half height and fades; screen briefly sharper |
| +0.30 – 0.75 s | card grows out of the top edge (about 0.3x to full), blurred to sharp; backdrop goes to heavy blur |

## Status (2026-11-24)

- Builds and runs on the Android Studio emulator (Pixel 9 profile, API 37 image): charge, pop, ring,
  card, button states. Look confirmed by eye against the iPhone recordings.
- **Not yet checked on a real Pixel:** haptic feel, frame rate, how the glow reads on the OLED panel.
- **Known differences from iOS:** the received card fades in (iOS cuts to black and zooms a full
  poster); button changes are instant (iOS morphs two pills into one); the card's growth curve is
  tuned by eye.
- If AGSL ever fails to compile on a device the app does not crash: it logs
  `AGSL shader did not compile` under tag `NameDropUi` and draws the still without the effect.
