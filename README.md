# Dual Speaker

Play your Android phone's sound on a second phone's speaker (Android or iPhone), anywhere, with a room code.

- **Main phone (Android 10+):** install the Dual Speaker app, tap **START**. It shows a 6-digit room code.
- **Second phone:** on an iPhone (or any browser), open <https://parth-avenyx.github.io/dual-speaker/>, enter the code, tap **Join**.
  On Android you can also use the app: **Join a room**, enter the code, tap **JOIN** (keeps playing with the screen off).

The main phone keeps playing on its own Bluetooth speaker; the second phone plays the same sound on whatever
speaker it is connected to. Audio goes phone-to-phone over WebRTC (encrypted). To find each other, the phones send small
messages, encrypted with the room code, through four free public MQTT brokers and the PeerJS
server at the same time; any one of them working is enough. Free public relay servers carry the
sound when mobile networks block a direct connection. The main phone delays its own speaker to
match the listeners, so the speakers stay in sync.

Notification sounds, ringtones and calls are never sent: Android does not let apps capture them.

## Layout

- `index.html`, `room.js`, `player.js`, `opus-decoder.min.js` – the join page served by GitHub Pages (works in Safari and Chrome).
- `android/` – source of the Android app (built without Gradle; see `android/build.sh`).

`room.js`, `player.js` and `opus-decoder.min.js` are shared: the Android build copies them into the app.
