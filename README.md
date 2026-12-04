# Dual Speaker

Play your Android phone's sound on a second phone's speaker (Android or iPhone), anywhere, with a room code.

- **Main phone (Android 10+):** install the Dual Speaker app, tap **START**. It shows a 6-digit room code.
- **Second phone (iPhone or Android):** open <https://raw.githack.com/Parth-avenyx/dual-speaker/main/index.html>
  (or <https://parth-avenyx.github.io/dual-speaker/> if GitHub Pages is enabled), enter the code, tap **Join**.

The main phone keeps playing on its own Bluetooth speaker; the second phone plays the same sound on whatever
speaker it is connected to. Audio goes phone-to-phone over WebRTC (encrypted), using free public PeerJS servers
only to find each other (and to relay when mobile networks block a direct connection).

Notification sounds, ringtones and calls are never sent: Android does not let apps capture them.

## Layout

- `index.html`, `peerjs.min.js` – the join page served by GitHub Pages (works in Safari and Chrome).
- `android/` – source of the Android app (built without Gradle; see `android/build.sh`).

PeerJS is MIT licensed, see `PEERJS-LICENSE`.
