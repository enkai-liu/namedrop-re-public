# ui — the NameDrop animation, sound and haptics

A Gradle module of the app with no dependencies (Java, plain `android.*`). Nothing here touches NFC,
AWDL or the network.

## Using it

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

Main thread only, never from inside `processCommandApdu()`. `backdrop` is a still of the current
screen; the view never captures the screen itself. Taps come back through `NameDropUi.Listener`.

Sound follows the notification volume; `overlay.feedback().soundEnabled / hapticsEnabled` turn
sound and haptics off.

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

## Known differences from iOS

The received card fades in (iOS cuts to black and zooms a full poster), button changes are instant
(iOS morphs two pills into one), and the card's growth curve is tuned by eye. If AGSL fails to compile
on a device, it logs `AGSL shader did not compile` (tag `NameDropUi`) and draws the still without the
effect.
